package com.worker1.worker1.service;

import com.worker1.ranking.shared.*;
import com.worker1.ranking.shared.RankPeriod.Window;
import com.worker1.ranking.shared.RankSnapshot.Score;
import com.worker1.worker1.store.model.VideoData;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static com.worker1.ranking.shared.RankPeriod.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VideoHotRankServiceTest {
    private final RankStore store = mock(RankStore.class);
    private final VideoDataService videos = mock(VideoDataService.class);
    private final Clock clock = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC);
    private final VideoHotRankService service = new VideoHotRankService(store, videos, clock);
    private final Window window = REALTIME.at(clock.instant());

    private RankSnapshot snapshot(long age, int count) {
        long asOf = clock.millis() - age;
        return new RankSnapshot(7, asOf - 300_000, asOf, asOf + 1000, 0,
                Map.of("all", count, "movie", 0, "drama", 0, "variety", 0));
    }

    @Test
    void skipsHiddenVideosAndFillsFromSameVersionInOrder() {
        // 第一页的 20 个视频都已不可见。第二页仍要使用同一个 head，过滤后从第 1 名开始展示。
        RankSnapshot head = snapshot(10_000, 22);
        List<Score> first = IntStream.range(0, 20).mapToObj(i -> new Score("hidden" + i, 8)).toList();
        when(store.head(window)).thenReturn(Optional.of(head));
        when(store.page(window, head, "all", 0, 20)).thenReturn(Optional.of(first));
        when(store.page(window, head, "all", 20, 100))
                .thenReturn(Optional.of(List.of(new Score("v2", 2), new Score("v1", 2))));
        when(videos.getPublicByIds(List.of("v2", "v1"))).thenReturn(Map.of(
                "v1", VideoData.builder().id("v1").build(), "v2", VideoData.builder().id("v2").build()));
        var result = service.read(REALTIME, null, 2, "all");
        assertEquals(2, result.total());
        assertEquals(List.of("v2", "v1"), result.data().stream().map(VideoHotRankService.RankItem::videoId).toList());
        assertEquals(1, result.data().get(0).rank());
        verify(videos, times(2)).getPublicByIds(anyList());
        verify(videos, never()).getPublicById(anyString());
    }

    @Test
    void zeroIsValidButMissingExpiredOrEvictedAreUnavailable() {
        // 区分四种情况。缺少 head 时不可用，31 秒的空榜可返回但标记过期，超过 60 秒停止展示，
        // 而已声明两条数据却读不到 ZSet 时，要重新读取一次快照再判定不可用。
        assertThrows(VideoHotRankService.Unavailable.class, () -> service.read(REALTIME, null, 10, "all"));
        when(store.head(window)).thenReturn(Optional.of(snapshot(31_000, 0)));
        var empty = service.read(REALTIME, null, 10, "movie");
        assertTrue(empty.stale());
        assertEquals(0, empty.total());
        when(store.head(window)).thenReturn(Optional.of(snapshot(60_001, 0)));
        assertThrows(VideoHotRankService.Unavailable.class, () -> service.read(REALTIME, null, 10, "all"));
        when(store.head(window)).thenReturn(Optional.of(snapshot(6000, 2)));
        assertThrows(VideoHotRankService.Unavailable.class, () -> service.read(REALTIME, null, 10, "all"));
        verify(store, times(2)).page(any(), any(), eq("all"), eq(0), eq(20));
        verifyNoInteractions(videos);
    }

    @Test
    void incompletePeriodIsLabeledAndHistoryMissQueuesOneRequest() {
        var month = MONTHLY.at(clock.instant());
        RankSnapshot partial = new RankSnapshot(4, month.start(), clock.millis() - 10_000, clock.millis(),
                month.start() + 60_000, Map.of("all", 0, "movie", 0, "drama", 0, "variety", 0));
        when(store.head(month)).thenReturn(Optional.of(partial));
        assertTrue(service.read(MONTHLY, null, 10, "all").partial());
        var previous = MONTHLY.history("202612");
        when(store.requestHistory(previous, clock.millis())).thenReturn(true);
        var status = assertThrows(VideoHotRankService.Unavailable.class,
                () -> service.read(MONTHLY, "202612", 10, "all"));
        assertTrue(status.pending);
        verify(store).requestHistory(previous, clock.millis());
        assertThrows(IllegalArgumentException.class, () -> service.read(MONTHLY, "202701", 10, "all"));
    }

    @Test
    void invalidQueriesAreRejectedBeforeRedis() {
        assertThrows(IllegalArgumentException.class, () -> service.read(DAILY, null, 0, "all"));
        assertThrows(IllegalArgumentException.class, () -> service.read(WEEKLY, null, 101, "movie"));
        assertThrows(IllegalArgumentException.class, () -> service.read(MONTHLY, null, 10, "unknown"));
        verifyNoInteractions(store);
    }
}
