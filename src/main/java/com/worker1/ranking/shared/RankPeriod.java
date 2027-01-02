package com.worker1.ranking.shared;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.time.temporal.WeekFields;
import java.util.Locale;

/**
 * 四种榜单共用上海时区。每行最后三个数字依次表示截止时间的对齐间隔（秒）、
 * 当前榜被标记为过期的阈值（秒）和自然周期结束后计划保留的天数。
 * 例如实时榜每 10 秒推进一次，统计范围始终是此前 5 分钟。
 */
public enum RankPeriod {
    REALTIME("rt", "实时热榜（5分钟）", 10, 30, 0),
    DAILY("day", "今日热榜", 60, 180, 7),
    WEEKLY("week", "本周热榜", 300, 900, 90),
    MONTHLY("month", "本月热榜", 600, 1800, 180);

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT);
    private final String prefix;
    public final String title;
    public final int interval;
    public final int staleAfter;
    private final int retentionDays;

    RankPeriod(String prefix, String title, int interval, int staleAfter, int retentionDays) {
        this.prefix = prefix;
        this.title = title;
        this.interval = interval;
        this.staleAfter = staleAfter;
        this.retentionDays = retentionDays;
    }

    public String type() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * 时间字段均为 Unix 毫秒。SQL 统计 [start, asOf)，左端包含、右端排除。
     * 例如今日 11 点的日榜从今日零点算到 11 点，end 仍然是明日零点。
     * 到封榜时才把 asOf 推进到 end，这样跨零点的事件只会归入一个自然日。
     */
    public record Window(RankPeriod period, String id, long start, long asOf, long end) {
        public String key() {
            // 花括号中的哈希标签把同一榜的租约、版本、head 和 ZSet 放到同一个 Redis Cluster 槽。
            // 实时榜持续复用 {rt}，自然周期按日期隔离，例如 {day-20270101} 和 {week-2026-W53}。
            String tag = period == REALTIME ? "rt" : period.prefix + "-" + id;
            return "rank:a:{" + tag + "}:";
        }

        public boolean closed() {
            // 实时榜的 end 也等于 asOf，但窗口一直滑动，没有需要封存的固定周期。
            return period != REALTIME && end == asOf;
        }

        public long ttlSeconds(long now) {
            // 这里计算 head 的存活秒数。publish.lua 会让数据键多保留 120 秒，供已开始的读取完成。
            if (period == REALTIME) return 120;
            return Math.max(3600, (end - now) / 1000 + Duration.ofDays(period.retentionDays).toSeconds());
        }

        public Window complete() {
            if (period == REALTIME) throw new IllegalArgumentException("实时榜没有封榜周期");
            return new Window(period, id, start, end, end);
        }
    }

    /**
     * 调度时先预留 5 秒给上报和采集，再向下对齐。多个实例即使触发时间相差几毫秒，
     * 只要落在同一档，就会得到相同的 asOf，便于 Redis 识别重复调度。
     * 例如实时榜在 11:00:15 触发，统计 [10:55:10, 11:00:10)。
     * 这 5 秒只减少迟到影响，消费进度还要由 KafkaProgress 检查。
     */
    public Window scheduled(Instant now) {
        long seconds = Math.floorDiv(now.getEpochSecond() - 5, interval) * interval;
        return at(Instant.ofEpochSecond(seconds));
    }

    public Window at(Instant cutoff) {
        long asOf = cutoff.toEpochMilli();
        // 300_000 毫秒即 5 分钟。每次从截止时间往前推，不在零点截断实时榜。
        if (this == REALTIME) return new Window(this, type(), asOf - 300_000, asOf, asOf);
        // 日、周、月按自然日历确定边界。接口传入当前时刻定位所属周期，调度任务传入已对齐的截止时间。
        LocalDate date = cutoff.atZone(ZONE).toLocalDate();
        LocalDate first = switch (this) {
            case WEEKLY -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case MONTHLY -> date.withDayOfMonth(1);
            default -> date;
        };
        LocalDate next = switch (this) {
            case WEEKLY -> first.plusWeeks(1);
            case MONTHLY -> first.plusMonths(1);
            default -> first.plusDays(1);
        };
        // ISO 周从周一开始，跨年时周所属年份可能不同于公历年份。例如 2027-01-01 属于 2026-W53。
        String id = switch (this) {
            case WEEKLY -> String.format(Locale.ROOT, "%04d-W%02d",
                    first.get(WeekFields.ISO.weekBasedYear()), first.get(WeekFields.ISO.weekOfWeekBasedYear()));
            case MONTHLY -> first.format(MONTH);
            default -> first.format(DateTimeFormatter.BASIC_ISO_DATE);
        };
        return new Window(this, id, millis(first), asOf, millis(next));
    }

    public Window history(String id) {
        try {
            // 解析后再用 at() 生成标准周期 ID 并核对，保证历史请求、Redis 键和归档查询使用同一种格式。
            LocalDate date = switch (this) {
                case WEEKLY -> LocalDate.parse(id + "-1", DateTimeFormatter.ISO_WEEK_DATE);
                case MONTHLY -> YearMonth.parse(id, MONTH).atDay(1);
                case DAILY -> LocalDate.parse(id, DateTimeFormatter.BASIC_ISO_DATE);
                default -> throw new IllegalArgumentException("实时榜不支持历史查询");
            };
            Window window = at(date.atStartOfDay(ZONE).toInstant()).complete();
            if (!window.id().equals(id) || date.getYear() < 1970) throw new IllegalArgumentException("周期无效");
            return window;
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("周期无效", e);
        }
    }

    private static long millis(LocalDate date) {
        return date.atStartOfDay(ZONE).toInstant().toEpochMilli();
    }
}
