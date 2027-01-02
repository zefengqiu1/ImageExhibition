package com.worker1.worker1.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.worker1.ranking.shared.ViewEvent;
import com.worker1.worker1.controller.AnalyticsController.*;
import com.worker1.worker1.service.VideoDataService;
import com.worker1.worker1.service.VideoViewEventProducer;
import com.worker1.worker1.store.model.VideoData;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalyticsControllerTest {
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-31T16:00:05Z"), ZoneOffset.UTC);
    private final VideoDataService videos = mock(VideoDataService.class);
    private final VideoViewEventProducer producer = mock(VideoViewEventProducer.class);
    private final AnalyticsController api = new AnalyticsController(producer, videos, new SimpleMeterRegistry(), clock);

    private EventData view(String videoId) {
        EventData event = new EventData();
        event.setEventId(UUID.randomUUID().toString());
        event.setEventType("video_view");
        event.setVideoId(videoId);
        event.setCategory("variety");
        event.setTimestamp(clock.millis() - 10_000);
        return event;
    }

    private TrackRequest request(EventData... events) {
        TrackRequest request = new TrackRequest();
        request.setEvents(List.of(events));
        return request;
    }

    @Test
    void waitsForAckAndUsesOnlyTrustedCategoryAndOneCanonicalEvent() {
        // 只有前两条通过事件校验并尝试发往 Kafka。第一条确认成功，第二条发送失败，客户端应只重试第二条。
        // 后三条分别是同 ID 改了视频、事件时间超前过多、视频不可见，均直接拒绝。
        var first = view("v1");
        var second = view("v2");
        var conflict = view("v2");
        conflict.setEventId(first.getEventId());
        var future = view("v3");
        future.setTimestamp(clock.millis() + 60_000);
        when(videos.getPublicByIds(List.of("v1", "v2", "hidden"))).thenReturn(Map.of(
                "v1", VideoData.builder().id("v1").category(" MOVIE ").build(),
                "v2", VideoData.builder().id("v2").category("all").build()));
        doReturn(CompletableFuture.completedFuture(null), CompletableFuture.failedFuture(new RuntimeException()))
                .when(producer).send(any());
        var body = api.trackEvents(request(first, second, conflict, future, view("hidden"))).getBody();
        assertNotNull(body);
        assertEquals(1, body.get("successCount"));
        assertEquals(4, body.get("failCount"));
        assertEquals(false, body.get("success"));
        var receipts = ((List<?>) body.get("results")).stream().map(Receipt.class::cast).toList();
        assertEquals(List.of("accepted", "retryable", "rejected", "rejected", "rejected"),
                receipts.stream().map(Receipt::status).toList());
        assertEquals("conflicting_id", receipts.get(2).reason());
        ArgumentCaptor<ViewEvent> sent = ArgumentCaptor.forClass(ViewEvent.class);
        verify(producer, times(2)).send(sent.capture());
        var events = sent.getAllValues();
        assertEquals(new ViewEvent(first.getEventId(), "video_view", 1, "v1", "movie",
                first.getTimestamp(), clock.millis()), events.get(0));
        assertEquals("unknown", events.get(1).category());
    }

    @Test
    void missingIdAndEmptyOrHugeBatchDoNotSendAnything() {
        var event = view("v");
        event.setEventId(null);
        assertEquals(0, api.trackEvents(request(event)).getBody().get("successCount"));
        assertEquals(400, api.trackEvents(request()).getStatusCode().value());
        TrackRequest huge = new TrackRequest();
        huge.setEvents(Collections.nCopies(101, event));
        assertEquals(400, api.trackEvents(huge).getStatusCode().value());
        verifyNoInteractions(videos, producer);
    }

    @Test
    @SuppressWarnings("unchecked")
    void disabledKafkaNeverAcknowledgesAndEnabledKafkaUsesVideoIdAsKey() throws Exception {
        ObjectProvider<KafkaTemplate<String, String>> provider = mock(ObjectProvider.class);
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(provider.getIfAvailable()).thenReturn(kafka);
        ObjectMapper mapper = new ObjectMapper();
        ViewEvent event = new ViewEvent(UUID.randomUUID().toString(), "video_view", 1, "v", "movie", 10L, 12L);
        assertTrue(new VideoViewEventProducer(provider, mapper, false).send(event).isCompletedExceptionally());
        verifyNoInteractions(kafka);
        new VideoViewEventProducer(provider, mapper, true).send(event);
        verify(kafka).send("video-view-events", "v", mapper.writeValueAsString(event));
    }

    @Test
    void searchesStillUseTheirSessionAndOriginalEnvelope() {
        var event = new EventData();
        event.setEventType("search");
        event.setKeyword("test");
        var request = request(event);
        var user = new UserInfo();
        user.setSessionId("session");
        request.setUserInfo(user);
        doReturn(CompletableFuture.completedFuture(null)).when(producer).sendSearch(any(), any());
        assertEquals(1, api.trackEvents(request).getBody().get("successCount"));
        verify(producer).sendSearch("session", Map.of("userInfo", user, "event", event));
        verifyNoInteractions(videos);
    }
}
