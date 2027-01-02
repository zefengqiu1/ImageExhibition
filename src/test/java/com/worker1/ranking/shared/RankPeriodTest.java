package com.worker1.ranking.shared;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static com.worker1.ranking.shared.RankPeriod.*;
import static org.junit.jupiter.api.Assertions.*;

class RankPeriodTest {
    private final Instant newYear = Instant.parse("2026-12-31T16:01:25Z");

    @Test
    void fixesOneCutoffAndCrossesMidnightWithoutRoundingToMinutes() {
        // 上海时间 00:01:25 扣除 5 秒后刚好对齐到 00:01:20。早 1 毫秒触发就属于前一个 10 秒档。
        var window = REALTIME.scheduled(newYear);
        assertEquals(Instant.parse("2026-12-31T16:01:20Z").toEpochMilli(), window.asOf());
        assertEquals(Instant.parse("2026-12-31T15:56:20Z").toEpochMilli(), window.start());
        assertEquals(window.asOf() - 10_000, REALTIME.scheduled(newYear.minusMillis(1)).asOf());
        assertEquals("rank:a:{rt}:", window.key());
    }

    @Test
    void calendarAndIsoWeekUseShanghaiRegardlessOfServerZone() {
        // 元旦已经进入新的日榜、月榜，但这一天所在的周仍是上一年的第 53 周，直到下周一零点才换榜。
        assertEquals("20270101", DAILY.at(newYear).id());
        assertEquals("202701", MONTHLY.at(newYear).id());
        assertEquals("2026-W53", WEEKLY.at(newYear).id());
        assertEquals(Instant.parse("2026-12-27T16:00:00Z").toEpochMilli(), WEEKLY.at(newYear).start());
        assertEquals(Instant.parse("2027-01-03T16:00:00Z").toEpochMilli(), WEEKLY.history("2026-W53").end());
        assertEquals(MONTHLY.history("202612").end(), DAILY.at(newYear).start());
        assertTrue(MONTHLY.history("202612").closed());
        assertFalse(MONTHLY.at(newYear).closed());
        assertEquals("rank:a:{week-2026-W53}:", WEEKLY.at(newYear).key());
    }

    @Test
    void malformedPeriodIdsAreNeverUsedInKeysOrQueries() {
        assertThrows(IllegalArgumentException.class, () -> WEEKLY.history("2025-W53"));
        assertThrows(IllegalArgumentException.class, () -> MONTHLY.history("202713"));
        assertThrows(IllegalArgumentException.class, () -> MONTHLY.history("202601' OR 1"));
        assertThrows(IllegalArgumentException.class, () -> DAILY.history("20270229"));
    }
}
