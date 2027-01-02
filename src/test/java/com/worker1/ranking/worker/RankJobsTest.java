package com.worker1.ranking.worker;

import com.worker1.ranking.shared.RankPeriod;
import com.worker1.ranking.shared.RankSnapshot;
import com.worker1.ranking.shared.RankStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class RankJobsTest {
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-31T16:01:25Z"), ZoneOffset.UTC);
    private final RankStore store = mock(RankStore.class);
    private final RankRepository repository = mock(RankRepository.class);
    private final KafkaProgress progress = mock(KafkaProgress.class);
    private final RankJobs jobs = new RankJobs(store, repository, progress, new SimpleMeterRegistry(), clock,
            "2026-12-01T00:00:00Z");
    private final RankPeriod.Window window = RankPeriod.REALTIME.scheduled(clock.instant());
    private final RankStore.Lease lease = new RankStore.Lease(window, UUID.randomUUID().toString(), 23);

    @Test
    void missingPartitionProgressBlocksAdvanceEvenIfOtherPartitionsAreAhead() {
        // 分区 0 提交到 99，远超目标 8，也不能替分区 1 消费。后者没有提交记录，目标为 2 时还差 2。
        // 若该分区目标就是 0，则没有需要等的消息，第二个断言应为 0。
        TopicPartition first = new TopicPartition("t", 0);
        TopicPartition second = new TopicPartition("t", 1);
        assertEquals(2, KafkaProgress.remaining(Map.of(first, 8L, second, 2L),
                Map.of(first, new OffsetAndMetadata(99))));
        assertEquals(0, KafkaProgress.remaining(Map.of(first, 8L, second, 0L),
                Map.of(first, new OffsetAndMetadata(8))));
    }

    @Test
    void lagPreservesHeadAndReleasesLease() throws Exception {
        // 模拟已获得租约但采集进度超时。既不能聚合也不能切换 head，还要记下失败并释放自己的租约。
        when(store.acquire(window)).thenReturn(Optional.of(lease));
        when(progress.awaitCommitted()).thenThrow(new IllegalStateException("lag"));
        jobs.realtime();
        verify(repository, never()).aggregate(any());
        verify(store, never()).publish(any(), any(), any());
        verify(store).release(lease);
        verify(repository).record(eq(lease), anyLong(), anyMap(), anyMap(), anyLong(), anyLong(), eq("failed"));
    }

    @Test
    void noTrafficStillPublishesVerifiedEmptyBoards() throws Exception {
        // 与上一个用例对照。进度已追平且 SQL 确认本轮零播放时，应发布空榜，否则旧榜的分数会继续展示。
        when(store.acquire(window)).thenReturn(Optional.of(lease));
        when(progress.awaitCommitted()).thenReturn(Map.of("0", 53L));
        Map<String, List<RankSnapshot.Score>> empty = Map.of("all", List.of(), "movie", List.of(),
                "drama", List.of(), "variety", List.of());
        when(repository.aggregate(window)).thenReturn(empty);
        jobs.realtime();
        var order = inOrder(progress, repository, store);
        order.verify(progress).awaitCommitted();
        order.verify(repository).aggregate(window);
        order.verify(store).publish(eq(lease), argThat(head -> head.version() == 23 &&
                head.asOf() == window.asOf() && head.counts().get("all") == 0), eq(empty));
        order.verify(repository).record(eq(lease), anyLong(), eq(Map.of("0", 53L)), anyMap(),
                anyLong(), anyLong(), eq("success"));
    }

    @Test
    void busyLeaseAvoidsBothKafkaAndClickHouseQueries() {
        // 已配置采集起点，获取不到租约时可直接退出，连 Kafka 采样和 ClickHouse 算榜都不需要做。
        jobs.realtime();
        verify(store).acquire(window);
        verifyNoInteractions(repository, progress);
    }

    @Test
    void historicalHitUsesOnlyOneArchiveWithoutRecomputing() {
        // 历史榜只丢失了 Redis 缓存。找到成功归档后直接恢复，避免重新扫描整月的浏览明细。
        RankPeriod.Window month = RankPeriod.MONTHLY.history("202612");
        var historical = new RankStore.Lease(month, UUID.randomUUID().toString(), 24);
        var archive = new RankRepository.Archive(UUID.randomUUID(), clock.millis(), month.start(), Map.of());
        when(store.pendingHistory(clock.millis())).thenReturn(java.util.Set.of("MONTHLY:202612"));
        when(store.acquire(month)).thenReturn(Optional.of(historical));
        when(repository.latest(month)).thenReturn(Optional.of(archive));
        when(repository.restore(month, archive)).thenReturn(Map.of("all", List.of(), "movie", List.of(),
                "drama", List.of(), "variety", List.of()));
        jobs.history();
        verify(store).publish(eq(historical), any(), anyMap());
        verify(store).finishHistory("MONTHLY:202612");
        verify(repository, never()).aggregate(any());
        verifyNoInteractions(progress);
    }
}
