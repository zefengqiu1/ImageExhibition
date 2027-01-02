package com.worker1.ranking.worker;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.worker1.ranking.shared.ViewEvent;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 批量消费 video-view-events。有效明细写入 ClickHouse，需要隔离的消息发送到死信主题，
 * 两边都确认成功后才提交本批 Kafka 位点。任何一边失败都可能导致整批重放。
 *
 * <p>这里负责识别同一个 event_id 是否被用于不同的事件。合法的重复投递允许再次写入明细表，
 * 最终由 {@link RankRepository#aggregate} 在每个视频和分类内按事件 ID 精确计数。</p>
 *
 * @see CollectorConfiguration#collectorErrorHandler()
 * @see KafkaProgress#awaitCommitted()
 */
@Component
@RequiredArgsConstructor
@Slf4j
class ViewCollector {
    private final ClickHouse db;
    private final ObjectMapper mapper;
    private final KafkaTemplate<String, String> kafka;
    private final MeterRegistry metrics;
    private final Clock clock;

    @PostConstruct
    void registerCounters() {
        // 启动时先注册零值，Prometheus 才能观察到某类事件从 0 到 1 的第一次增长。
        for (String outcome : List.of("stored", "batch_failure", "legacy", "malformed", "invalid_fields",
                "invalid_contract", "conflicting_id", "duplicate", "unknown_category")) {
            metrics.counter("video.collector.records", "outcome", outcome);
        }
    }

    private record Candidate(ConsumerRecord<String, String> source, ViewEvent event, UUID id) {}
    // 同一次播放重试时，接收时间、Kafka 分区或位点可能改变。决定归属哪个榜、哪个窗口的三个字段必须稳定。
    private record Identity(String videoId, String category, long eventTime) {}
    private record Invalid(ConsumerRecord<String, String> source, String reason, ViewEvent event) {}

    @KafkaListener(id = "video-collector", topics = ViewEvent.TOPIC, groupId = ViewEvent.GROUP)
    void consume(List<ConsumerRecord<String, String>> batch, Acknowledgment acknowledgment) {
        try {
            List<Candidate> candidates = new ArrayList<>();
            List<Invalid> invalid = new ArrayList<>();
            for (var source : batch) decode(source, candidates, invalid);
            // 先查已入库的事件身份。库中没有的 ID，在本批中优先采用服务端最早收到的那一条。
            candidates.sort(Comparator.comparingLong(c -> c.event().receivedTime()));
            Map<UUID, Identity> identities = existingIdentities(candidates);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Candidate candidate : candidates) {
                ViewEvent event = candidate.event();
                Identity identity = new Identity(event.videoId(), event.category(), event.eventTime());
                Identity first = identities.putIfAbsent(candidate.id(), identity);
                if (first != null && !first.equals(identity)) {
                    // 同一 ID 从电影改成电视剧，可能让同一次播放在两个分类分别计分。隔离冲突行，保留原身份。
                    invalid.add(new Invalid(candidate.source(), "conflicting_id", event));
                    continue;
                }
                // 身份完全相同表示重投。这里只增加重复指标，仍会执行 rows.add，明细行数可能大于播放量。
                if (first != null) count("duplicate");
                if ("unknown".equals(event.category())) count("unknown_category");
                var src = candidate.source();
                rows.add(Map.of("event_id", candidate.id(), "event_version", event.eventVersion(),
                        "video_id", event.videoId(), "category", event.category(),
                        "event_time", ClickHouse.time(event.eventTime()), "received_time", ClickHouse.time(event.receivedTime()),
                        "kafka_topic", src.topic(), "kafka_partition", src.partition(), "kafka_offset", src.offset()));
            }
            // application-worker.properties 关闭了自动提交，批量监听使用 manual_immediate。
            // 此处的确认顺序与 KafkaProgress.awaitCommitted 配套。写库后、提交前若宕机，同一批可再次投递。
            // 保留原 event_id 才能让 uniqExact 把重放的行合并计为一次。
            if (!rows.isEmpty()) db.insert("dw_ods.ods_video_view_event", rows);
            confirmDeadLetters(invalid);
            acknowledgment.acknowledge();
            // stored 统计本批写入并完成确认的明细行数，包含合法的重复行，不能直接拿它当榜单 PV。
            metrics.counter("video.collector.records", "outcome", "stored").increment(rows.size());
        } catch (RuntimeException e) {
            count("batch_failure");
            throw e;
        }
    }

    private void decode(ConsumerRecord<String, String> source, List<Candidate> valid, List<Invalid> invalid) {
        try {
            JsonNode node = source.value() == null ? null : mapper.readTree(source.value());
            if (node == null || !node.isObject()) {
                invalid.add(new Invalid(source, "malformed", null));
                return;
            }
            String type = node.path("eventType").asText();
            // 兼容原主题的历史格式。旧消息只记监控并跳过，格式损坏或不满足新契约的消息进入死信流程。
            if ("VIEW".equals(type) || "BATCH_VIEW".equals(type) ||
                    (node.has("userInfo") && node.path("event").isObject())) {
                count("legacy");
                log.warn("忽略旧格式浏览事件 partition={} offset={}", source.partition(), source.offset());
                return;
            }
            if (!node.path("eventVersion").isIntegralNumber() || !node.path("eventTime").isIntegralNumber()
                    || !node.path("receivedTime").isIntegralNumber() || !node.path("videoId").isTextual()) {
                invalid.add(new Invalid(source, "invalid_fields", null));
                return;
            }
            ViewEvent event = mapper.treeToValue(node, ViewEvent.class);
            if (!event.valid(clock.millis())) {
                invalid.add(new Invalid(source, "invalid_contract", event));
                return;
            }
            valid.add(new Candidate(source, event, UUID.fromString(event.eventId())));
        } catch (JsonProcessingException e) {
            invalid.add(new Invalid(source, "malformed", null));
        }
    }

    /**
     * 把本批 UUID 去重后一次查回历史身份。故意不按当前榜单时间过滤，以便识别改了时间的跨窗口重试。
     * 表中的 by_event_id 投影为这类查询提供按 ID 排序的访问路径。
     * 先查后写依赖单个采集写入者。若有多个实例并发写同一个 ID，查询与插入之间仍有竞争窗口，
     * 不能把这一步当作数据库唯一约束。
     */
    private Map<UUID, Identity> existingIdentities(List<Candidate> batch) {
        Map<UUID, Identity> result = new HashMap<>();
        if (batch.isEmpty()) return result;
        String ids = batch.stream().map(Candidate::id).distinct().map(id -> "'" + id + "'")
                .collect(Collectors.joining(","));
        String sql = """
                SELECT DISTINCT event_id, video_id, category, toUnixTimestamp64Milli(event_time) AS millis
                FROM dw_ods.ods_video_view_event WHERE event_id IN (%s)
                """.formatted(ids);
        for (JsonNode row : db.query(sql, 10, "identities")) {
            result.put(UUID.fromString(row.required("event_id").asText()),
                    new Identity(row.required("video_id").asText(), row.required("category").asText(),
                            row.required("millis").asLong()));
        }
        return result;
    }

    private void confirmDeadLetters(List<Invalid> invalid) {
        List<CompletableFuture<?>> sends = new ArrayList<>();
        for (Invalid bad : invalid) {
            var source = bad.source();
            // 原主题、分区和位点可以定位一条源记录。重放可能再次发送死信，排查时可按此键关联。
            String key = source.topic() + "-" + source.partition() + "-" + source.offset();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("topic", source.topic());
            payload.put("partition", source.partition());
            payload.put("offset", source.offset());
            payload.put("reason", bad.reason());
            if (bad.event() != null) payload.put("event", bad.event());
            try {
                var sent = kafka.send(ViewEvent.DLQ, key, mapper.writeValueAsString(payload));
                if (sent.isCompletedExceptionally()) sent.join();
                sends.add(sent);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Cannot encode dead letter", e);
            }
        }
        // 等待所有死信发送结果。只要其中一条失败或整体等待超时，就抛异常阻止本批确认。
        CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new)).orTimeout(15, TimeUnit.SECONDS).join();
        invalid.forEach(bad -> count(bad.reason()));
    }

    private void count(String outcome) {
        metrics.counter("video.collector.records", "outcome", outcome).increment();
    }
}
