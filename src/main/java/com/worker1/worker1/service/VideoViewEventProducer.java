package com.worker1.worker1.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.worker1.ranking.shared.ViewEvent;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;

@Service
public class VideoViewEventProducer {
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper;

    public VideoViewEventProducer(ObjectProvider<KafkaTemplate<String, String>> kafka, ObjectMapper mapper,
                                  @Value("${feature.kafka.enabled:true}") boolean enabled) {
        this.kafka = enabled ? kafka.getIfAvailable() : null;
        this.mapper = mapper;
    }

    public CompletableFuture<?> send(ViewEvent event) {
        // videoId 用作 Kafka 分区键，便于同一视频的消息进入同一分区。真正用于统计去重的 eventId 在消息体中。
        // 生产者的幂等配置处理发送器内部重试。若客户端超时后再次调用上报接口，这里仍会发起一次新的发送。
        return send(ViewEvent.TOPIC, event.videoId(), event);
    }

    public CompletableFuture<?> sendSearch(String sessionId, Object payload) {
        return send("search-events", sessionId, payload);
    }

    private CompletableFuture<?> send(String topic, String key, Object payload) {
        if (kafka == null) return CompletableFuture.failedFuture(new IllegalStateException("Kafka unavailable"));
        try {
            return kafka.send(topic, key, mapper.writeValueAsString(payload));
        } catch (JsonProcessingException | RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
