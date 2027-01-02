package com.worker1.worker1.controller;

import com.worker1.ranking.shared.ViewEvent;
import com.worker1.worker1.service.VideoDataService;
import com.worker1.worker1.service.VideoViewEventProducer;
import com.worker1.worker1.store.model.VideoData;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/analytics")
@CrossOrigin("*")
@RequiredArgsConstructor
@Slf4j
public class AnalyticsController {
    private final VideoViewEventProducer producer;
    private final VideoDataService videos;
    private final MeterRegistry metrics;
    private final Clock clock;

    @PostConstruct
    void registerCounters() {
        for (String status : List.of("accepted", "retryable", "rejected")) {
            metrics.counter("analytics.events", "status", status, "type", ViewEvent.TYPE);
        }
    }

    // 客户端用批内序号和事件 ID 对齐回执。accepted 表示 Kafka 发送已成功，随后才由 Worker 异步入库和算榜。
    public record Receipt(int index, String eventId, String status, String reason) {}

    @PostMapping("/track")
    public ResponseEntity<Map<String, Object>> trackEvents(@RequestBody TrackRequest request) {
        List<EventData> events = request.getEvents();
        if (events == null || events.isEmpty() || events.size() > 100) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "每批应包含 1 到 100 条事件"));
        }
        long received = clock.millis();
        List<String> ids = events.stream().filter(e -> validView(e, received))
                .map(EventData::getVideoId).distinct().toList();
        Map<String, VideoData> catalog;
        try {
            catalog = ids.isEmpty() ? Map.of() : videos.getPublicByIds(ids);
        } catch (RuntimeException e) {
            log.warn("无法核验浏览事件的视频状态", e);
            catalog = null;
        }

        // 整批发送共享 3 秒等待预算，包含同步等待 Kafka 元数据的时间，避免逐条等待放大请求耗时。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        List<CompletableFuture<Receipt>> pending = new ArrayList<>();
        Map<String, ViewEvent> identities = new HashMap<>();
        for (int i = 0; i < events.size(); i++) {
            EventData event = events.get(i);
            String id = event == null ? null : event.getEventId();
            CompletableFuture<?> sent;
            if (event == null || (!"search".equals(event.getEventType()) && !validView(event, received))) {
                pending.add(completed(i, id, "rejected", "invalid_event"));
                continue;
            }
            if (System.nanoTime() >= deadline) {
                pending.add(completed(i, id, "retryable", "timeout"));
                continue;
            }
            if ("search".equals(event.getEventType())) {
                UserInfo user = request.getUserInfo();
                if (user == null) {
                    pending.add(completed(i, id, "rejected", "missing_user_info"));
                    continue;
                }
                sent = producer.sendSearch(user.getSessionId(), Map.of("userInfo", user, "event", event));
            } else {
                if (catalog == null) {
                    pending.add(completed(i, id, "retryable", "catalog_unavailable"));
                    continue;
                }
                VideoData video = catalog.get(event.getVideoId());
                if (video == null) {
                    pending.add(completed(i, id, "rejected", "video_unavailable"));
                    continue;
                }
                // 沿用客户端为本次浏览生成的 ID 和发生时间。分类以服务端核验的公开视频为准，客户端无法指定分值。
                ViewEvent view = new ViewEvent(id.toLowerCase(Locale.ROOT), ViewEvent.TYPE, 1,
                        video.getId(), ViewEvent.categoryOf(video.getCategory()), event.getTimestamp(), received);
                // 此 Map 仅在本次请求内检查同一 ID 的内容冲突。相同内容仍可发送，跨批检查由 ViewCollector 承担。
                ViewEvent first = identities.putIfAbsent(view.eventId(), view);
                if (first != null && !first.equals(view)) {
                    pending.add(completed(i, id, "rejected", "conflicting_id"));
                    metrics.counter("video.view.conflicts").increment();
                    continue;
                }
                if (received - view.eventTime() > 5000) metrics.counter("video.view.late").increment();
                sent = producer.send(view);
            }
            int index = i;
            pending.add(sent.handle((result, error) -> error == null
                    ? new Receipt(index, id, "accepted", null)
                    : new Receipt(index, id, "retryable", "kafka_unavailable")));
        }
        CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new))
                .completeOnTimeout(null, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS).join();

        List<Receipt> results = new ArrayList<>();
        int accepted = 0;
        for (int i = 0; i < pending.size(); i++) {
            EventData event = events.get(i);
            // 未拿到发送回执时无法确定消息是否已到达 Kafka。返回 retryable，让客户端携带原事件 ID 重试。
            Receipt receipt = pending.get(i).getNow(new Receipt(i, event == null ? null : event.getEventId(),
                    "retryable", "timeout"));
            results.add(receipt);
            if ("accepted".equals(receipt.status())) accepted++;
            metrics.counter("analytics.events", "status", receipt.status(),
                    "type", event != null && ViewEvent.TYPE.equals(event.getEventType()) ? "video_view" : "other")
                    .increment();
        }
        return ResponseEntity.ok(Map.of("success", accepted == events.size(), "successCount", accepted,
                "failCount", events.size() - accepted, "results", results));
    }

    private static CompletableFuture<Receipt> completed(int index, String id, String status, String reason) {
        return CompletableFuture.completedFuture(new Receipt(index, id, status, reason));
    }

    private static boolean validView(EventData event, long received) {
        return event != null && ViewEvent.TYPE.equals(event.getEventType()) && ViewEvent.validId(event.getEventId())
                && ViewEvent.validVideo(event.getVideoId()) && event.getTimestamp() != null
                && ViewEvent.validTime(event.getTimestamp(), received);
    }

    @Data
    public static class TrackRequest {
        private UserInfo userInfo;
        private List<EventData> events;
    }

    @Data
    public static class UserInfo {
        private String userId;
        private String sessionId;
        private String deviceType;
        private String browser;
        private String os;
        private String screenResolution;
    }

    @Data
    public static class EventData {
        private String eventId;
        private String eventType;
        private Long timestamp;

        // page_view 字段
        private String pageType;
        private String pageUrl;
        private String referrer;

        // video_view 字段
        private String videoId;
        private String videoTitle;
        private String category;
        private Integer viewDuration;
        private Double scrollDepth;

        // search 字段
        private String keyword;
        private Integer resultCount;
        private List<String> clickedResults;
        private List<Integer> clickPositions;
        private String sortType;
        private Map<String, Object> filters;
    }
}
