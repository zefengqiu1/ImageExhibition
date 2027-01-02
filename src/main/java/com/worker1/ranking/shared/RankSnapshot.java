package com.worker1.ranking.shared;

import java.util.List;
import java.util.Map;

/**
 * 一次发布的榜单元数据，对应 Redis 的 head。四个榜单共享版本和统计区间，分数单独存入各自的 ZSet。
 * counts 记录每个榜单入选的视频数，例如一部影片有 100 次播放，在电影榜中仍只占一个成员。
 */
public record RankSnapshot(long version, long windowStart, long asOf, long generatedAt,
                           long coverageStart, Map<String, Integer> counts) {
    // 顺序与 publish.lua 中四个数据键、四个预期条数及 head 的字段一一对应，修改时须同步调整脚本。
    public static final List<String> BOARDS = List.of("all", "movie", "drama", "variety");
    // 每个榜单独立保留候选。接口过滤下架视频后，还能从后续候选补足用户请求的数量。
    public static final int LIMIT = 1000;
    public record Score(String videoId, long viewCount) {
        public Score {
            // Redis ZSet 的分数是双精度浮点数。限制在 1 到 2^53 - 1，避免相邻整数播放量丢失精度。
            if (!ViewEvent.validVideo(videoId) || viewCount < 1 || viewCount > 9_007_199_254_740_991L) {
                throw new IllegalStateException("Invalid candidate");
            }
        }
    }

    public RankSnapshot {
        // 防止发布后调用方继续改动条数。合法空榜也必须明确提供 0，缺字段的快照无法校验。
        counts = Map.copyOf(counts);
        if (version <= 0 || windowStart >= asOf || generatedAt < asOf || !counts.keySet().containsAll(BOARDS)
                || counts.values().stream().anyMatch(size -> size < 0 || size > LIMIT)) {
            throw new IllegalStateException("Invalid rank metadata");
        }
    }

    public boolean partial() {
        // 例如月榜从 1 日开始，但采集从 15 日才上线。即使此刻消费完全追平，该月仍只覆盖后半段。
        return coverageStart > windowStart;
    }
}
