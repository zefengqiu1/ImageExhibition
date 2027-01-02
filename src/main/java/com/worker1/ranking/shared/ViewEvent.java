package com.worker1.ranking.shared;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Kafka 中一条 video_view 消息的 v1 格式。eventId 标识一次浏览，videoId 标识被浏览的视频。
 * 同一视频的两次独立浏览使用不同的 eventId，同一次浏览的网络重试则沿用原 ID 和 eventTime。
 * 两个时间字段都是 Unix 毫秒。eventTime 决定落入哪个统计窗口，receivedTime 由服务端接收时填写。
 */
public record ViewEvent(String eventId, String eventType, int eventVersion, String videoId,
                        String category, long eventTime, long receivedTime) {
    public static final String TOPIC = "video-view-events";
    public static final String GROUP = "video-collector-group";
    public static final String DLQ = "video-event-dlq";
    public static final String TYPE = "video_view";
    private static final Set<String> CATEGORIES = Set.of("movie", "drama", "variety");

    public static String categoryOf(String raw) {
        // 无法识别的分类统一为 unknown。聚合时仍计入总榜，不会额外生成一个未知分类榜。
        String value = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        return CATEGORIES.contains(value) ? value : "unknown";
    }

    public static boolean validId(String id) {
        if (id == null || id.length() != 36) return false;
        try {
            UUID uuid = UUID.fromString(id);
            return uuid.toString().equalsIgnoreCase(id) && !uuid.equals(new UUID(0, 0));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean validVideo(String id) {
        return id != null && !id.isBlank() && id.length() <= 256 && id.equals(id.strip())
                && id.chars().noneMatch(Character::isISOControl);
    }

    public static boolean validTime(long event, long received) {
        // 以服务端接收时间为基准，接受最多晚到 24 小时的事件，允许客户端时钟最多快 30 秒。
        return received > 0 && event >= received - 86_400_000L && event <= received + 30_000L;
    }

    public boolean valid(long now) {
        return TYPE.equals(eventType) && eventVersion == 1 && validId(eventId) && validVideo(videoId)
                && categoryOf(category).equals(category) && validTime(eventTime, receivedTime)
                && receivedTime <= now + 30_000L && eventTime > 0;
    }
}
