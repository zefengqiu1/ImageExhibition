package com.worker1.ranking.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.worker1.ranking.shared.RankPeriod;
import com.worker1.ranking.shared.RankPeriod.Window;
import com.worker1.ranking.shared.RankSnapshot;
import com.worker1.ranking.shared.RankSnapshot.Score;
import com.worker1.ranking.shared.RankStore.Lease;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.util.*;

import static com.worker1.ranking.shared.RankSnapshot.BOARDS;

/**
 * 排行榜与 ClickHouse 的交互集中在这里。当前榜从浏览明细算分，封榜后按运行批次保存候选，
 * 历史榜缓存缺失时可以直接恢复同一次成功运行的结果。
 */
@Repository
@RequiredArgsConstructor
class RankRepository {
    private final ClickHouse db;

    long firstCoverage(long initialStart) {
        JsonNode value = db.query("""
                SELECT minOrNull(toUnixTimestamp64Milli(coverage_start)) AS first_start
                FROM dw_ads.rank_run WHERE status = 'success'
                """, 5, "coverage").get(0).required("first_start");
        return value.isNull() ? initialStart : value.asLong();
    }

    /**
     * 从内向外读下面的 SQL。四个榜只扫描一次明细，每次查询返回本窗口的完整分数。
     * <ol>
     *   <li>按 event_time 筛选左闭右开的窗口。Kafka 重放可能产生多行明细，
     *       同一视频和分类中的 E1、E2、E2 经 uniqExact(event_id) 得到 2 次播放。
     *       这要求重试沿用事件 ID，且视频、分类和事件时间一致。冲突由 ViewCollector 隔离。</li>
     *   <li>先去重再用 arrayJoin 展开分类。例如 movie 的 2 次播放分别进入 all 和 movie，
     *       每张榜各计 2 次。unknown 只进 all，不会丢掉总榜播放量。</li>
     *   <li>按榜单和视频汇总，播放量相同时按视频 ID 降序，与 Redis 倒序读取一致。
     *       LIMIT BY 对每张榜分别截取候选，避免总榜占满所有名额。</li>
     * </ol>
     * 同一个事件可以出现在相邻的五分钟窗口中。它每轮只贡献一次，离开窗口后自然不再计分。
     * 精确去重的内存开销随不同事件 ID 数量增长，末尾的 LIMIT 只限制返回量。
     */
    Map<String, List<Score>> aggregate(Window window) {
        // 三个占位符依次为起点毫秒、截止毫秒、每榜上限，全部由服务端计算。
        String sql = """
                SELECT board, video_id, sum(n) AS pv
                FROM (
                    SELECT video_id, arrayJoin(if(category IN ('movie', 'drama', 'variety'),
                        ['all', toString(category)], ['all'])) AS board, n
                    FROM (
                        SELECT video_id, category, uniqExact(event_id) AS n
                        FROM dw_ods.ods_video_view_event
                        WHERE event_time >= fromUnixTimestamp64Milli(%d, 'Asia/Shanghai')
                          AND event_time <  fromUnixTimestamp64Milli(%d, 'Asia/Shanghai')
                        GROUP BY video_id, category
                    )
                )
                GROUP BY board, video_id
                ORDER BY board ASC, pv DESC, video_id DESC
                LIMIT %d BY board
                """.formatted(window.start(), window.asOf(), RankSnapshot.LIMIT);
        // 实时榜下一轮来得快，查询预算更短。ClickHouse 超限时抛错，本轮不会把截断结果发布成完整榜。
        int timeout = window.period() == RankPeriod.REALTIME ? 4 : 30;
        return boards(db.query(sql, timeout, window.period().type()));
    }

    private Map<String, List<Score>> boards(List<JsonNode> rows) {
        // 先建齐四个分类，确保未返回任何视频的分类也会带着 0 条的预期值进入发布校验。
        Map<String, List<Score>> result = new LinkedHashMap<>();
        for (String board : BOARDS) result.put(board, new ArrayList<>());
        for (JsonNode row : rows) {
            List<Score> scores = result.get(row.required("board").asText());
            if (scores == null || scores.size() >= RankSnapshot.LIMIT) throw new IllegalStateException("Invalid board");
            scores.add(new Score(row.required("video_id").asText(), row.required("pv").asLong()));
        }
        return result;
    }

    void archive(Lease lease, Map<String, List<Score>> boards) {
        // 每次修订都有独立的 run_id，同一周期的多个版本可以共存。每张榜从第 1 名重新编号。
        List<Map<String, Object>> rows = new ArrayList<>();
        boards.forEach((board, scores) -> {
            int position = 0;
            for (Score score : scores) {
                rows.add(Map.of("run_id", lease.owner(), "rank_type", lease.window().period().type(),
                        "period_id", lease.window().id(), "category", board, "video_id", score.videoId(),
                        "view_count", score.viewCount(), "rank_position", ++position));
            }
        });
        db.insert("dw_ads.ads_video_rank", rows);
    }

    record Archive(UUID run, long generatedAt, long coverageStart, Map<String, Integer> counts) {}

    Optional<Archive> latest(Window window) {
        // 只选择统计到周期末尾且发布成功的最新运行，排除当天中途的榜单和只写完部分归档的失败尝试。
        // 周期 ID 由日历生成或经 RankPeriod.history 解析并反向校验后才进入 SQL。
        String sql = """
                SELECT run_id, toUnixTimestamp64Milli(finished_at) AS finished,
                       toUnixTimestamp64Milli(coverage_start) AS coverage, row_counts
                FROM dw_ads.rank_run
                WHERE rank_type = '%s' AND period_id = '%s' AND status = 'success'
                  AND as_of = fromUnixTimestamp64Milli(%d, 'Asia/Shanghai')
                ORDER BY version DESC LIMIT 1
                """.formatted(window.period().type(), window.id(), window.end());
        return db.query(sql, 5, "latest").stream().findFirst().map(row -> {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (String board : BOARDS) counts.put(board, row.required("row_counts").required(board).asInt());
            return new Archive(UUID.fromString(row.required("run_id").asText()), row.required("finished").asLong(),
                    row.required("coverage").asLong(), counts);
        });
    }

    Map<String, List<Score>> restore(Window window, Archive archive) {
        // 固定同一 run_id 恢复四张榜，防止把多次修订的行混在一起。条数与当时记录不符就放弃本次发布。
        String sql = """
                SELECT category AS board, video_id, view_count AS pv
                FROM dw_ads.ads_video_rank
                WHERE rank_type = '%s' AND period_id = '%s' AND run_id = '%s'
                ORDER BY category, rank_position
                """.formatted(window.period().type(), window.id(), archive.run());
        Map<String, List<Score>> result = boards(db.query(sql, 10, "restore"));
        if (!counts(result).equals(archive.counts())) throw new IllegalStateException("Incomplete archived rank");
        return result;
    }

    static Map<String, Integer> counts(Map<String, List<Score>> scores) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        scores.forEach((category, rows) -> counts.put(category, rows.size()));
        return counts;
    }

    void record(Lease lease, long coverageStart, Map<String, Long> offsets, Map<String, Integer> counts,
                long finished, long elapsed, String status) {
        // run_id 关联归档记录，version 对应 Redis 版本。恢复历史榜没有重新采样 Kafka，input_offsets 为空。
        Window window = lease.window();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("run_id", lease.owner());
        row.put("rank_type", window.period().type());
        row.put("period_id", window.id());
        row.put("window_start", ClickHouse.time(window.start()));
        row.put("as_of", ClickHouse.time(window.asOf()));
        row.put("coverage_start", ClickHouse.time(coverageStart));
        row.put("input_offsets", offsets);
        row.put("version", lease.version());
        row.put("row_counts", counts);
        row.put("duration_ms", elapsed);
        row.put("finished_at", ClickHouse.time(finished));
        row.put("status", status);
        db.insert("dw_ads.rank_run", List.of(row));
    }
}
