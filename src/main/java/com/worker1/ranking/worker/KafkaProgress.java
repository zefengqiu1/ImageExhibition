package com.worker1.ranking.worker;

import com.worker1.ranking.shared.ViewEvent;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicCollection;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 算榜前检查 video-collector-group 的消费进度。{@link ViewCollector#consume} 完成明细写入和死信发送后才确认整批消息，
 * 因此可以用消费组已提交的位置判断本轮采样前的消息是否都已处理。
 *
 * <p>这个检查不负责去重，也没有锁定 ClickHouse 的查询范围。采样后入库的事件只要落在统计窗口内，
 * 查询时已经可见就可能被计入。查询结束后才入库的事件，只有后续重算仍覆盖其发生时间时才有机会计入。</p>
 */
@Component
class KafkaProgress {
    private final Admin admin;
    private final AtomicLong lag;
    private volatile Uuid topicId = Uuid.ZERO_UUID;

    KafkaProgress(KafkaAdmin kafka, MeterRegistry metrics) {
        this.admin = Admin.create(kafka.getConfigurationProperties());
        lag = metrics.gauge("video.collector.lag", new AtomicLong(-1));
    }

    @PreDestroy
    void close() {
        admin.close(Duration.ofSeconds(2));
    }

    // 只缓存主题 ID，每轮重新获取分区列表，避免扩分区后漏检新分区。
    // 后续按 ID 查询可避免 Kafka 3.6 每轮都报 DescribeTopicPartitions 兼容性警告。
    private TopicDescription describe() throws Exception {
        Uuid id = topicId;
        if (Uuid.ZERO_UUID.equals(id)) {
            var topic = admin.describeTopics(List.of(ViewEvent.TOPIC)).allTopicNames()
                    .get(2, TimeUnit.SECONDS).get(ViewEvent.TOPIC);
            topicId = topic.topicId();
            return topic;
        }
        try {
            return admin.describeTopics(TopicCollection.ofTopicIds(List.of(id))).allTopicIds()
                    .get(2, TimeUnit.SECONDS).get(id);
        } catch (Exception e) {
            // 主题删除后同名重建会分配新 ID。本轮失败退出，下轮再按名称解析 ID。
            topicId = Uuid.ZERO_UUID;
            throw e;
        }
    }

    /**
     * 每个分区只采样一次末端位点，然后反复读取消费组提交的位点。
     * 例如分区 1 的目标是 2000，已提交 1980，说明下一条待消费的位置是 1980。
     * 提交到 2000 即达标，即使此时生产者已把末端推到 2010，也无需在本轮追到 2010。
     */
    Map<String, Long> awaitCommitted() throws Exception {
        var partitions = describe().partitions();
        if (partitions.isEmpty()) throw new IllegalStateException("No input partitions");
        Map<TopicPartition, OffsetSpec> request = new HashMap<>();
        for (var partition : partitions) {
            request.put(new TopicPartition(ViewEvent.TOPIC, partition.partition()), OffsetSpec.latest());
        }
        Map<TopicPartition, Long> target = new LinkedHashMap<>();
        admin.listOffsets(request).all().get(2, TimeUnit.SECONDS).forEach((tp, info) -> target.put(tp, info.offset()));
        // 少一个分区就无法确认整体进度，不能把缺失的目标当作零积压。
        if (!target.keySet().equals(request.keySet())) throw new IllegalStateException("Missing partition offsets");
        // 采样后给轮询约 3 秒，每次未追平休眠 200 毫秒。单次 Kafka 请求另有超时，整个方法可能更久。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            var progress = admin.listConsumerGroupOffsets(ViewEvent.GROUP).partitionsToOffsetAndMetadata()
                    .get(2, TimeUnit.SECONDS);
            long remaining = remaining(target, progress);
            lag.set(remaining);
            if (remaining == 0) {
                // 审计记录保存最初要求达到的目标，避免将轮询时超前的位点误作本次 SQL 的过滤边界。
                Map<String, Long> result = new TreeMap<>();
                target.forEach((tp, offset) -> result.put(String.valueOf(tp.partition()), offset));
                return result;
            }
            Thread.sleep(200);
        } while (System.nanoTime() < deadline);
        // 抛出异常会让 RankJobs 跳过本轮聚合与发布，旧 head 按原有效期继续存在。
        throw new IllegalStateException("Collector behind sampled offsets, lag=" + lag.get());
    }

    static long remaining(Map<TopicPartition, Long> target, Map<TopicPartition, OffsetAndMetadata> committed) {
        long total = 0;
        for (var item : target.entrySet()) {
            OffsetAndMetadata next = committed.get(item.getKey());
            // 未提交过的分区按 0 处理。先对各分区的差值取非负数，再求和。
            // 分区 0 超前 30、分区 1 落后 20 时仍需等待 20 个位点。位点差不一定等于有效播放条数。
            long offset = next == null ? 0 : next.offset();
            total += Math.max(0, item.getValue() - offset);
        }
        return total;
    }
}
