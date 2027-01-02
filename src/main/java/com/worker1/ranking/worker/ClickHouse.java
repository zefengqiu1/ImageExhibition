package com.worker1.ranking.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.worker1.ranking.shared.RankPeriod;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.List;
import java.util.stream.StreamSupport;

@Component
class ClickHouse {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")
            .withZone(RankPeriod.ZONE);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1).build();
    private final URI endpoint;
    private final String user;
    private final String password;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;

    ClickHouse(@Value("${analytics.clickhouse.url}") String url,
               @Value("${analytics.clickhouse.user}") String user,
               @Value("${analytics.clickhouse.password}") String password,
               @Value("${analytics.clickhouse.initialize}") boolean initialize,
               ObjectMapper mapper, MeterRegistry metrics) throws IOException {
        // 等待查询结束并使用同步插入，ViewCollector 收到成功响应后才能继续确认 Kafka 位点。
        // 如果服务端已写入但客户端没收到响应，下一次重试仍可能插入相同事件，算榜需要按事件 ID 去重。
        this.endpoint = URI.create(url + "?wait_end_of_query=1&async_insert=0");
        this.user = user;
        this.password = password;
        this.mapper = mapper;
        this.metrics = metrics;
        if (initialize) {
            String ddl = new ClassPathResource("dw_schema.sql").getContentAsString(StandardCharsets.UTF_8);
            for (String statement : ddl.split(";")) {
                if (!statement.isBlank()) execute(statement, 15);
            }
        }
    }

    static String time(long millis) {
        return TIME.format(Instant.ofEpochMilli(millis));
    }

    void insert(String table, Collection<?> rows) {
        if (rows.isEmpty()) return;
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(table).append(" FORMAT JSONEachRow\n");
        try {
            for (Object row : rows) sql.append(mapper.writeValueAsString(row)).append('\n');
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot serialize " + table, e);
        }
        execute(sql.toString(), 20);
    }

    private void execute(String sql, int timeout) {
        if (!post(sql, timeout).isBlank()) throw new IllegalStateException("Unexpected ClickHouse write response");
    }

    List<JsonNode> query(String sql, int timeoutSeconds, String operation) {
        // 聚合超时或触达读取、分组、排序等限制时要求查询报错，防止残缺的候选列表被当成完整排行榜。
        String response = post(sql + " SETTINGS max_execution_time=" + timeoutSeconds +
                ", timeout_overflow_mode='throw', read_overflow_mode='throw', group_by_overflow_mode='throw'," +
                " result_overflow_mode='throw', sort_overflow_mode='throw', max_threads=2 FORMAT JSON", timeoutSeconds + 2);
        try {
            // 同时检查响应结构、异常字段与实际行数。若解析失败，调用方不会得到可供发布的榜单。
            JsonNode root = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response);
            if (root == null || !root.path("data").isArray() || root.has("exception")
                    || root.path("rows").asInt(-1) != root.path("data").size()) {
                throw new IllegalStateException("Incomplete ClickHouse result");
            }
            JsonNode stats = root.path("statistics");
            metrics.counter("video.clickhouse.read.rows", "operation", operation).increment(stats.path("rows_read").asLong());
            metrics.counter("video.clickhouse.read.bytes", "operation", operation).increment(stats.path("bytes_read").asLong());
            return StreamSupport.stream(root.path("data").spliterator(), false).toList();
        } catch (IOException e) {
            throw new IllegalStateException("Invalid ClickHouse response", e);
        }
    }

    private String post(String sql, int seconds) {
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .header("X-ClickHouse-User", user).header("X-ClickHouse-Key", password)
                .timeout(Duration.ofSeconds(seconds)).POST(HttpRequest.BodyPublishers.ofString(sql)).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 || response.headers().firstValue("X-ClickHouse-Exception-Code").isPresent()) {
                // 服务端错误正文可能包含输入明细，日志只保留 HTTP 状态和 ClickHouse 错误码。
                String code = response.headers().firstValue("X-ClickHouse-Exception-Code").orElse("unknown");
                throw new IllegalStateException("ClickHouse HTTP " + response.statusCode() + ", code " + code);
            }
            return response.body();
        } catch (IOException e) {
            throw new IllegalStateException("ClickHouse request failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ClickHouse request interrupted", e);
        }
    }
}
