package com.worker1.worker1.service;

import com.worker1.ranking.shared.RankPeriod;
import com.worker1.ranking.shared.RankPeriod.Window;
import com.worker1.ranking.shared.RankSnapshot;
import com.worker1.ranking.shared.RankStore;
import com.worker1.worker1.store.model.VideoData;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.*;

/**
 * 查询端按 Redis 已发布的快照取分数，再批量补充当前可见的视频信息。
 * 读取请求不会直接触发 ClickHouse 明细聚合，历史缓存未命中时由 Worker 异步恢复。
 *
 * @see RankStore#head(Window)
 * @see RankStore#page(Window, RankSnapshot, String, int, int)
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "feature.redis.enabled", havingValue = "true", matchIfMissing = true)
public class VideoHotRankService {
    private final RankStore store;
    private final VideoDataService videos;
    private final Clock clock;

    public record RankItem(int rank, String videoId, long viewCount, String title, String description,
                           String imageUrl, String category, String type, String status) {}

    // stale 表示本期更新已有延迟，partial 表示采集起点晚于窗口起点，两种情况可以独立发生。
    public record RankResponse(boolean success, String type, String title, List<RankItem> data, int total,
                               long asOf, long windowStart, long generatedAt, long version, boolean stale,
                               long coverageStart, boolean partial) {}

    public static class Unavailable extends RuntimeException {
        public final boolean pending;
        Unavailable(boolean pending) {
            this.pending = pending;
        }
    }

    public RankResponse read(RankPeriod period, String history, int top, String category) {
        if (top < 1 || top > 100 || !RankSnapshot.BOARDS.contains(category)) {
            throw new IllegalArgumentException("top 需为 1 到 100，category 需为 all、movie、drama 或 variety");
        }
        Instant now = clock.instant();
        // 当前时间只用于定位哪个周期的 head。实际统计到哪一毫秒，以已发布的 head.asOf 为准。
        Window window = history == null ? period.at(now) : period.history(history);
        if (history != null && window.end() > now.toEpochMilli()) {
            throw new IllegalArgumentException("只支持已经结束的历史周期");
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            RankSnapshot head = store.head(window).orElse(null);
            // 历史请求必须读到覆盖整个周期的封榜版本，不能拿上期最后一次中途更新冒充封榜结果。
            if (head == null || (history != null && head.asOf() != window.end())) break;
            long age = now.toEpochMilli() - head.asOf();
            // 拒绝未来截止时间、长度异常的五分钟窗口，以及起点不属于所请求自然周期的快照。
            if (age < 0 || (period == RankPeriod.REALTIME
                    ? head.asOf() - head.windowStart() != 300_000
                    : head.windowStart() != window.start())) throw new Unavailable(false);
            // 例如实时榜超过 30 秒标记 stale，超过 60 秒停止提供。已封榜的历史数据不受这两个阈值限制。
            boolean stale = history == null && age > period.staleAfter * 1000L;
            if (history == null && age > period.staleAfter * 2000L) throw new Unavailable(false);
            List<RankItem> data = enrich(window, head, category, top);
            // 读取途中版本被淘汰时，整次结果作废，最多从新 head 再读一次。合法空榜会直接返回空列表。
            if (data == null) continue;
            String title = history == null ? period.title : period == RankPeriod.WEEKLY ? "历史周榜" : "历史月榜";
            return new RankResponse(true, period.type() + (history == null ? "" : "-history"), title, data,
                    data.size(), head.asOf(), head.windowStart(), head.generatedAt(), head.version(), stale,
                    head.coverageStart(), head.partial());
        }
        // 历史榜缺失时提交恢复请求。若已有无覆盖标记，直接告知暂不可用，避免提示用户一直等待。
        if (history != null && !store.requestHistory(window, now.toEpochMilli())) throw new Unavailable(false);
        boolean firstRun = period != RankPeriod.REALTIME && now.toEpochMilli() - window.start() <= (period.interval + 15) * 1000L;
        throw new Unavailable(history != null || firstRun);
    }

    private List<RankItem> enrich(Window window, RankSnapshot snapshot, String category, int top) {
        List<RankItem> items = new ArrayList<>();
        // 榜单生成后视频可能已下架。多取候选并批量核验当前可见性，不够 top 就从同一版本继续翻页。
        int pageSize = Math.max(20, top * 2);
        for (int offset = 0; offset < snapshot.counts().get(category);) {
            var page = store.page(window, snapshot, category, offset, pageSize);
            if (page.isEmpty()) return null;
            var scores = page.get();
            Map<String, VideoData> visible = videos.getPublicByIds(scores.stream().map(RankSnapshot.Score::videoId).toList());
            // 按分数页的原顺序遍历，跳过不可见视频，再用已返回的数量生成连续名次。
            for (var score : scores) {
                VideoData video = visible.get(score.videoId());
                if (video == null) continue;
                items.add(new RankItem(items.size() + 1, score.videoId(), score.viewCount(), video.getTitle(),
                        video.getDescription(), video.getImageUrl(), video.getCategory(), video.getType(), video.getStatus()));
                if (items.size() == top) return items;
            }
            offset += pageSize;
            pageSize = Math.max(pageSize, 100);
        }
        return items;
    }
}
