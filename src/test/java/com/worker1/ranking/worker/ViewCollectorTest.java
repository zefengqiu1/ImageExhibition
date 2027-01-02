package com.worker1.ranking.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.worker1.ranking.shared.ViewEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class ViewCollectorTest {
    private final ClickHouse db = mock(ClickHouse.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private final Clock clock = Clock.fixed(Instant.parse("2027-01-01T00:00:08Z"), ZoneOffset.UTC);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final ViewCollector collector = new ViewCollector(db, mapper, kafka, metrics, clock);
    private final Acknowledgment ack = mock(Acknowledgment.class);
    private final String uuid = UUID.randomUUID().toString();

    private ConsumerRecord<String, String> record(long offset, String value) {
        return new ConsumerRecord<>(ViewEvent.TOPIC, 2, offset, "v1", value);
    }

    private String view(String category) throws Exception {
        return mapper.writeValueAsString(new ViewEvent(uuid, "video_view", 1, "v1", category,
                clock.millis() - 12_000, clock.millis()));
    }

    @Test
    void oldMessagesAreSkippedAndBothSinksMustSucceedBeforeAck() throws Exception {
        // 40 是有效明细，41 是损坏的消息，42 到 44 是旧格式，45 与 40 共用 ID 却改变了分类。
        // 用 inOrder 检查先写入 40，再发送 41 和 45 的死信，最后才确认整批 Kafka 消息。
        when(kafka.send(eq(ViewEvent.DLQ), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        collector.consume(List.of(record(40, view("movie")), record(41, "corrupt"),
                record(42, "{\"eventType\":\"VIEW\"}"), record(43, "{\"eventType\":\"BATCH_VIEW\"}"),
                record(44, "{\"userInfo\":{},\"event\":{}}"), record(45, view("drama"))), ack);
        var ordered = inOrder(db, kafka, ack);
        ArgumentCaptor<List<Map<String, Object>>> inserted = ArgumentCaptor.forClass(List.class);
        ordered.verify(db).insert(eq("dw_ods.ods_video_view_event"), inserted.capture());
        assertEquals(1, inserted.getValue().size());
        assertEquals(40L, inserted.getValue().get(0).get("kafka_offset"));
        assertEquals(2, inserted.getValue().get(0).get("kafka_partition"));
        ordered.verify(kafka).send(eq(ViewEvent.DLQ), endsWith("-41"), contains("malformed"));
        ordered.verify(kafka).send(eq(ViewEvent.DLQ), endsWith("-45"), contains("conflicting_id"));
        ordered.verify(ack).acknowledge();
        assertEquals(3, metrics.get("video.collector.records").tag("outcome", "legacy").counter().count());
    }

    @Test
    void priorIdentityRejectsOnlyConflictingRetriesAcrossBatches() throws Exception {
        // 已有 movie 身份。相同 ID 改成 drama 要隔离，原样重投的 movie 仍会写入并增加 duplicate 指标。
        JsonNode first = mapper.valueToTree(Map.of("event_id", uuid, "video_id", "v1",
                "category", "movie", "millis", clock.millis() - 12_000));
        when(db.query(anyString(), anyInt(), eq("identities"))).thenReturn(List.of(first));
        when(kafka.send(eq(ViewEvent.DLQ), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        collector.consume(List.of(record(1, view("drama")), record(2, view("movie"))), ack);
        verify(kafka).send(eq(ViewEvent.DLQ), endsWith("-1"), contains("conflicting_id"));
        verify(db).insert(anyString(), argThat(rows -> rows.size() == 1));
        assertEquals(1, metrics.get("video.collector.records").tag("outcome", "duplicate").counter().count());
        verify(ack).acknowledge();
    }

    @Test
    void databaseFailureRetriesWholePollWithoutDeadLetterOrCommit() throws Exception {
        doThrow(new IllegalStateException("unavailable")).when(db).insert(anyString(), any());
        assertThrows(IllegalStateException.class,
                () -> collector.consume(List.of(record(40, view("movie")), record(41, "bad")), ack));
        verifyNoInteractions(ack, kafka);
    }

    @Test
    void failedDeadLetterBlocksOffsetEvenAfterInsert() throws Exception {
        // 最容易出现重放的时序。数据库已经写入，但死信发送失败，本批仍不能提交。重放后的明细由算榜 SQL 去重。
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.failedFuture(new RuntimeException()));
        assertThrows(RuntimeException.class,
                () -> collector.consume(List.of(record(40, view("movie")), record(41, "bad")), ack));
        verify(db).insert(eq("dw_ods.ods_video_view_event"), any());
        verifyNoInteractions(ack);
    }
}
