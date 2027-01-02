package com.worker1.ranking.worker;

import com.worker1.ranking.shared.RankPeriod;
import com.worker1.ranking.shared.RankPeriod.Window;
import com.worker1.ranking.shared.RankSnapshot;
import com.worker1.ranking.shared.RankSnapshot.Score;
import com.worker1.ranking.shared.RankStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.worker1.ranking.shared.RankPeriod.*;

/**
 * 排行榜的调度入口。阅读实时榜时可以从 {@link #realtime()} 跟到 {@link #current(RankPeriod)}，
 * 再看 {@link #execute(Window, boolean)} 中的五个步骤。
 * 一轮任务固定一个统计窗口，等采集进度追上后，按整个窗口重算分数并发布新版本。
 * 相邻两轮的五分钟窗口有大量重叠，旧榜分数不参与新一轮计算。
 *
 * <p>三个时间各有用途。asOf 决定哪些事件入榜，generatedAt 记录结果生成时间，
 * coverageStart 表示从何时起有可用数据。月中才开始采集时，本月榜只能覆盖部分月份。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "analytics.ranking.enabled", havingValue = "true", matchIfMissing = true)
class RankJobs {
    private final RankStore store;
    private final RankRepository repository;
    private final KafkaProgress progress;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final long started;
    private volatile Long coverageStart;
    private final Map<RankPeriod, AtomicLong> published = new EnumMap<>(RankPeriod.class);

    RankJobs(RankStore store, RankRepository repository, KafkaProgress progress, MeterRegistry metrics,
             Clock clock, @Value("${analytics.ranking.coverage-start:}") String configuredStart) {
        this.store = store;
        this.repository = repository;
        this.progress = progress;
        this.metrics = metrics;
        this.clock = clock;
        this.started = clock.millis();
        if (!configuredStart.isBlank()) coverageStart = Instant.parse(configuredStart).toEpochMilli();
        for (var period : RankPeriod.values()) {
            published.put(period, metrics.gauge("video.rank.asof.seconds", Tags.of("period", period.type()), new AtomicLong()));
        }
    }

    // 优先使用配置的采集起点。没有配置时从成功记录恢复，查不到成功记录才用本进程的启动时间。
    // 多个周期可能同时首次触发，串行初始化可避免各自查询一次 ClickHouse。
    private synchronized long coverage() {
        if (coverageStart == null) coverageStart = repository.firstCoverage(started);
        return coverageStart;
    }

    // cron 决定多久检查一次，RankPeriod.interval 决定统计截止时间多久前进一次。
    // 例如月榜每分钟检查，截止时间每 10 分钟才变化。已有同一截止时间的 head 时，
    // acquire.lua 会跳过本轮。若 head 丢失，下一次检查就有机会重建，无需等待完整周期。
    @Scheduled(cron = "5/10 * * * * *", zone = "Asia/Shanghai")
    void realtime() { current(REALTIME); }

    @Scheduled(cron = "8,38 * * * * *", zone = "Asia/Shanghai")
    void daily() { current(DAILY); }

    @Scheduled(cron = "12 * * * * *", zone = "Asia/Shanghai")
    void weekly() { current(WEEKLY); }

    @Scheduled(cron = "18 * * * * *", zone = "Asia/Shanghai")
    void monthly() { current(MONTHLY); }

    void current(RankPeriod period) {
        Window window = period.scheduled(clock.instant());
        // 刚好对齐到零点时，新日榜的区间是 [零点, 零点)，还没有可统计的时间跨度。
        if (window.start() == window.asOf()) return;
        try {
            if (window.asOf() > coverage() && !execute(window, false)) {
                // 重启后或其他实例持有租约时，本进程可能没执行算榜。监控仍应显示实际发布的截止时间。
                store.head(window).ifPresent(head -> published.get(period).set(head.asOf() / 1000));
            }
        } catch (Exception e) {
            failure(window, e);
        }
    }

    // 封榜后仍可能收到属于旧周期的迟到事件。按封榜时刻、10 分钟、1 小时、24 小时四个节点修订。
    // 昨日榜满 24 小时时已经变成前日榜，因此日榜回看两天，周榜和月榜只回看上一期。
    @Scheduled(cron = "25 */5 * * * *", zone = "Asia/Shanghai")
    void checkClosedPeriods() {
        long now = clock.millis();
        for (RankPeriod period : List.of(DAILY, WEEKLY, MONTHLY)) {
            Window current = period.at(Instant.ofEpochMilli(now));
            for (int i = 0; i < (period == DAILY ? 2 : 1); i++) {
                // 从本期起点往前 1 毫秒一定落在上一期，再用 complete() 把截止时间设到该期末尾。
                Window closed = period.at(Instant.ofEpochMilli(current.start() - 1)).complete();
                current = closed;
                try {
                    if (closed.end() <= coverage()) continue;
                    // 若停机错过多个节点，只补最近已到期的一次。一次完整重算已经覆盖更早节点。
                    long due = closed.end();
                    for (long delay : List.of(600_000L, 3_600_000L, 86_400_000L)) {
                        if (now >= closed.end() + delay) due = closed.end() + delay;
                    }
                    if (repository.latest(closed).map(RankRepository.Archive::generatedAt).orElse(0L) < due) {
                        store.requestRevision(closed, now);
                    }
                } catch (RuntimeException e) {
                    failure(closed, e);
                }
            }
        }
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void history() {
        for (String request : store.pendingHistory(clock.millis())) {
            // 普通请求来自历史榜缓存未命中，优先读归档。repair 请求要纳入迟到事件，必须重扫明细。
            boolean repair = request.startsWith("repair:");
            String[] parts = request.substring(repair ? 7 : 0).split(":", 2);
            Window window;
            try {
                if (parts.length != 2) throw new IllegalArgumentException("Invalid history request");
                window = RankPeriod.valueOf(parts[0]).history(parts[1]);
                if (window.end() > clock.millis()) throw new IllegalArgumentException("Open period");
            } catch (IllegalArgumentException e) {
                store.finishHistory(request);
                log.warn("忽略无效的历史修订请求");
                continue;
            }
            try {
                // 没拿到租约时保留请求，避免另一实例执行失败后无人接手。执行异常则延后一分钟重试。
                if (execute(window, !repair)) store.finishHistory(request);
            } catch (Exception e) {
                failure(window, e);
                store.deferHistory(request, clock.millis() + 60_000);
            }
        }
    }

    /**
     * 当前榜、历史修订和归档恢复共用这条发布路径。
     * 返回 false 表示本轮未取得执行权，返回 true 表示请求已处理完，也包括确认该周期没有数据覆盖。
     * 查询、写入或发布出错会向上抛出异常，由调用方决定等待下轮调度还是延后历史请求。
     *
     * @param restore 为 true 时优先读成功归档，找不到才重算。当前榜和主动修订直接走重算路径。
     * @see RankStore#acquire(Window)
     * @see KafkaProgress#awaitCommitted()
     * @see RankRepository#aggregate(Window)
     * @see RankStore#publish(RankStore.Lease, RankSnapshot, Map)
     */
    private boolean execute(Window window, boolean restore) throws Exception {
        long start = clock.millis();
        long covered = coverage();
        // 1. 先争取该榜单的执行权。租约占用或当前榜已发布相同截止时间时，省去后面的进度检查和聚合。
        var lease = store.acquire(window).orElse(null);
        if (lease == null) return false;
        String status = "failed";
        Exception failure = null;
        Map<String, Long> offsets = Map.of();
        Map<String, Integer> counts = Map.of();
        try {
            Map<String, List<Score>> boards;
            var previous = restore ? repository.latest(window).orElse(null) : null;
            if (previous != null) {
                // 缓存恢复沿用同一次成功归档的分数和覆盖起点。新租约只负责为 Redis 分配新的发布版本。
                covered = previous.coverageStart();
                boards = repository.restore(window, previous);
            } else {
                if (window.end() <= covered) {
                    // 整个周期都早于采集起点，无法判断当时的播放量。短暂缓存这一结论，避免误发布零播放榜。
                    status = "no_coverage";
                    store.noCoverage(window);
                    return true;
                }
                // 2. 确认采集器已处理本轮采样位置之前的消息。等待超时会抛异常，后面的查询和发布都不会执行。
                offsets = progress.awaitCommitted();
                // 3. 按事件时间重算各榜的绝对播放量。Kafka 位点用于检查进度，SQL 用 event_id 去重。
                boards = repository.aggregate(window);
                // 历史结果先按本轮 run_id 保存。只有后续留下 success 记录的归档才会被 latest() 选中。
                if (window.closed()) repository.archive(lease, boards);
            }
            // 4. 四个分类各自记录预期视频数。某分类有 0 条也要写进元数据，便于区分空榜与缓存丢失。
            counts = RankRepository.counts(boards);
            long generated = previous == null ? clock.millis() : previous.generatedAt();
            RankSnapshot snapshot = new RankSnapshot(lease.version(), window.start(), window.asOf(), generated,
                    covered, counts);
            // 5. 先把候选数据写到独立版本，再由 publish.lua 校验并切换 head。读者只通过 head 找榜单。
            store.publish(lease, snapshot, boards);
            status = previous == null ? "success" : "restored";
            if (!window.closed()) published.get(window.period()).set(window.asOf() / 1000);
            return true;
        } catch (Exception e) {
            failure = e;
            throw e;
        } finally {
            long finished = clock.millis();
            long duration = Math.max(0, finished - start);
            String type = window.closed() ? "history" : window.period().type();
            metrics.timer("video.rank.run", "period", type, "status", status).record(duration, TimeUnit.MILLISECONDS);
            try {
                // 运行记录和 Redis 发布分属两个系统。此处记录失败不会撤销已经切换的 head。
                repository.record(lease, covered, offsets, counts, finished, duration, status);
            } catch (RuntimeException auditFailure) {
                if (failure == null) throw auditFailure;
                failure.addSuppressed(auditFailure);
            } finally {
                // 正常发布由 publish.lua 同时释放租约。其余路径用 owner 校验，防止误删后来任务的锁。
                if ("failed".equals(status) || "no_coverage".equals(status)) store.release(lease);
            }
        }
    }

    private void failure(Window window, Exception e) {
        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        String type = window.closed() ? "history" : window.period().type();
        metrics.counter("video.rank.failures", "period", type).increment();
        log.warn("排行榜任务异常 period={} id={} asOf={}", type, window.id(), window.asOf(), e);
    }
}
