package com.worker1.ranking.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.worker1.ranking.shared.RankPeriod.Window;
import com.worker1.ranking.shared.RankSnapshot;
import com.worker1.ranking.shared.RankSnapshot.Score;
import com.worker1.ranking.shared.RankStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.*;

import static com.worker1.ranking.shared.RankPeriod.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用本机服务显式运行 ./mvnw -Dtest=RankPipelineIT test。两个用例分别由 TEST_CLICKHOUSE_PORT 和
 * TEST_REDIS_PORT 启用。ClickHouse 用内联数据执行实际聚合 SQL，Redis 用随机周期 ID 隔离测试数据。
 */
class RankPipelineIT {
    // 上海时间 2027-01-01 00:01:20。这个时间点能同时验证跨年、跨月、跨日以及跨零点的五分钟窗口。
    private static final Instant CUTOFF = Instant.parse("2026-12-31T16:01:20Z");

    @Test
    @EnabledIfEnvironmentVariable(named = "TEST_CLICKHOUSE_PORT", matches = "[0-9]+")
    void verifiesPlanANineRowsInClickHouse() throws Exception {
        // 故意重复 ID 3 模拟重放。ID 1 恰在首轮左边界，ID 7 恰在右边界，便于检验左闭右开的条件。
        String fixture = """
                (SELECT video_id, category, toUUID(concat('11111111-1111-4111-8111-00000000000', id)) AS event_id,
                        toDateTime64(ts, 3, 'Asia/Shanghai') AS event_time
                 FROM values('id String, video_id String, category String, ts String',
                       ('0', 'v04', 'variety', '2026-12-29 08:00:00'),
                       ('1', 'v01', 'movie',   '2026-12-31 23:56:20'),
                       ('2', 'v02', 'drama',   '2026-12-31 23:58:50'),
                       ('3', 'v01', 'movie',   '2026-12-31 23:59:58'),
                       ('3', 'v01', 'movie',   '2026-12-31 23:59:58'),
                       ('4', 'v02', 'drama',   '2027-01-01 00:00:02'),
                       ('5', 'v01', 'movie',   '2027-01-01 00:00:04'),
                       ('6', 'v03', 'unknown', '2027-01-01 00:00:20'),
                       ('7', 'v02', 'drama',   '2027-01-01 00:01:20')))
                """;
        ClickHouse client = new ClickHouse("http://127.0.0.1:" + System.getenv("TEST_CLICKHOUSE_PORT"),
                System.getenv().getOrDefault("CLICKHOUSE_USER", "default"),
                System.getenv().getOrDefault("CLICKHOUSE_PASSWORD", ""), false,
                new ObjectMapper(), new SimpleMeterRegistry()) {
            @Override
            List<JsonNode> query(String sql, int timeout, String operation) {
                return super.query(sql.replace("dw_ods.ods_video_view_event", fixture), timeout, operation);
            }
        };
        var repository = new RankRepository(client);
        // 首轮 [23:56:20, 00:01:20) 中，v01 的四行明细是 1、3、3、5，去重后总榜和电影榜各得 3。
        // v02 此时只有 2、4，右边界的 7 尚未进入。v03 分类未知，仅出现在总榜。
        var first = repository.aggregate(REALTIME.at(CUTOFF));
        assertEquals(List.of(new Score("v01", 3), new Score("v02", 2), new Score("v03", 1)), first.get("all"));
        assertEquals(List.of(new Score("v01", 3)), first.get("movie"));
        assertEquals(List.of(new Score("v02", 2)), first.get("drama"));
        assertTrue(first.get("variety").isEmpty());
        // 窗口向后滑动 10 秒，ID 1 离开、ID 7 进入。v01 从 3 降为 2，v02 从 2 升为 3。
        assertEquals(List.of(new Score("v02", 3), new Score("v01", 2), new Score("v03", 1)),
                repository.aggregate(REALTIME.at(CUTOFF.plusSeconds(10))).get("all"));
        // 新年当天日榜和月榜均从零点开始。周榜从上一个周一开始，所以 12 月 29 日的 v04 仍在周榜。
        var january = List.of(new Score("v03", 1), new Score("v02", 1), new Score("v01", 1));
        assertEquals(january, repository.aggregate(DAILY.at(CUTOFF)).get("all"));
        assertEquals(january, repository.aggregate(MONTHLY.at(CUTOFF)).get("all"));
        assertEquals(List.of(new Score("v01", 3), new Score("v02", 2), new Score("v04", 1), new Score("v03", 1)),
                repository.aggregate(WEEKLY.at(CUTOFF)).get("all"));
        assertEquals(List.of(new Score("v01", 2), new Score("v04", 1), new Score("v02", 1)),
                repository.aggregate(MONTHLY.history("202612")).get("all"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TEST_REDIS_PORT", matches = "[0-9]+")
    void verifiesFencingEvictionEmptyAndFailedPublicationInRedis() {
        LettuceConnectionFactory connection = new LettuceConnectionFactory("127.0.0.1",
                Integer.parseInt(System.getenv("TEST_REDIS_PORT")));
        connection.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(connection);
        RankStore store = new RankStore(redis);
        var window = new Window(DAILY, "it-" + UUID.randomUUID(), CUTOFF.minusSeconds(300).toEpochMilli(),
                CUTOFF.toEpochMilli(), CUTOFF.toEpochMilli());
        Set<String> keys = new HashSet<>();
        for (String key : List.of("lease", "head", "fence")) keys.add(window.key() + key);
        try {
            // 旧任务持锁时不能重复申请。测试主动释放，模拟它失去执行权后被另一个任务接管，省去等待租约过期。
            var old = reserve(store, window, keys);
            assertTrue(store.acquire(window).isEmpty());
            store.release(old);
            var active = reserve(store, window, keys);
            var scores = Map.of("all", List.of(new Score("v1", 2), new Score("v2", 2)),
                    "movie", List.of(new Score("v1", 2)), "drama", List.<Score>of(), "variety", List.<Score>of());
            var head = snapshot(active, scores);
            store.publish(active, head, scores);
            assertEquals(List.of(new Score("v2", 2), new Score("v1", 2)),
                    store.page(window, head, "all", 0, 20).orElseThrow());
            // 新任务已发布。旧任务即便现在才算完，发布也必须失败，head 仍指向新任务。
            assertThrows(IllegalStateException.class, () -> store.publish(old, snapshot(old, scores), scores));
            assertEquals(head, store.head(window).orElseThrow());
            assertTrue(store.acquire(new Window(DAILY, window.id(), window.start(), window.asOf() - 1, window.end())).isEmpty());

            // 故意在电影榜传入两个相同成员。ZADD 只新增一个，Java 应在切换 head 前拒绝这批候选。
            // 总榜此时已经暂存，后面的过期时间断言验证失败任务不会永久留下临时键。
            var broken = reserve(store, window, keys);
            var duplicates = new HashMap<>(scores);
            duplicates.put("movie", List.of(new Score("v1", 2), new Score("v1", 2)));
            assertThrows(IllegalStateException.class,
                    () -> store.publish(broken, snapshot(broken, duplicates), duplicates));
            assertEquals(head, store.head(window).orElseThrow());
            store.release(broken);
            assertTrue(redis.getExpire(window.key() + "v" + broken.version() + ":all") <= 120);

            // 合法空榜可以替换非空榜。旧版本短暂保留，随后模拟它被淘汰，旧快照分页读取应报告数据缺失。
            var emptyLease = reserve(store, window, keys);
            Map<String, List<Score>> empty = Map.of("all", List.of(), "movie", List.of(),
                    "drama", List.of(), "variety", List.of());
            store.publish(emptyLease, snapshot(emptyLease, empty), empty);
            assertEquals(0, store.head(window).orElseThrow().counts().get("all"));
            String oldKey = window.key() + "v" + active.version() + ":all";
            assertTrue(redis.getExpire(oldKey) > 0 && redis.getExpire(oldKey) <= 120);
            redis.delete(oldKey);
            assertTrue(store.page(window, head, "all", 0, 20).isEmpty());
        } finally {
            redis.delete(keys);
            connection.destroy();
        }
    }

    private static RankStore.Lease reserve(RankStore store, Window window, Set<String> keys) {
        var lease = store.acquire(window).orElseThrow();
        for (String board : RankSnapshot.BOARDS) keys.add(window.key() + "v" + lease.version() + ":" + board);
        return lease;
    }

    private static RankSnapshot snapshot(RankStore.Lease lease, Map<String, List<Score>> boards) {
        return new RankSnapshot(lease.version(), lease.window().start(), lease.window().asOf(),
                lease.window().asOf(), 0, RankRepository.counts(boards));
    }
}
