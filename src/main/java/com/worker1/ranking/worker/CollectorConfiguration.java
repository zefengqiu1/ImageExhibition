package com.worker1.ranking.worker;

import com.worker1.ranking.shared.ViewEvent;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
class CollectorConfiguration {
    @Bean
    HealthIndicator videoCollector(KafkaListenerEndpointRegistry listeners, ClickHouse db) {
        return () -> {
            var consumer = listeners.getListenerContainer("video-collector");
            if (consumer == null || !consumer.isRunning() || consumer.getAssignedPartitions() == null
                    || consumer.getAssignedPartitions().isEmpty()) {
                return Health.down().build();
            }
            try {
                db.query("SELECT event_id FROM dw_ods.ods_video_view_event LIMIT 0", 2, "health");
                return Health.up().build();
            } catch (RuntimeException e) {
                return Health.down().build();
            }
        };
    }

    @Bean
    KafkaAdmin.NewTopics viewTopics() {
        // 新主题沿用 Kafka 服务端的默认分区设置，已有的浏览主题继续沿用原有分区。
        return new KafkaAdmin.NewTopics(TopicBuilder.name(ViewEvent.TOPIC).build(),
                TopicBuilder.name(ViewEvent.DLQ).build());
    }

    @Bean
    DefaultErrorHandler collectorErrorHandler() {
        // ViewCollector 已经单独处理了格式错误和身份冲突。写库或发送死信失败时，间隔 2 秒持续重试，
        // 不让错误处理器替失败批次确认位点。持续故障时消费进度会停住，算榜也会在进度检查处超时。
        DefaultErrorHandler handler = new DefaultErrorHandler(new FixedBackOff(2000, FixedBackOff.UNLIMITED_ATTEMPTS));
        handler.setClassifications(java.util.Map.of(Exception.class, true), true);
        handler.setAckAfterHandle(false);
        return handler;
    }
}
