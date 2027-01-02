package com.worker1.ranking.shared;

import com.worker1.ranking.shared.RankPeriod.Window;
import com.worker1.ranking.shared.RankSnapshot.Score;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

import static com.worker1.ranking.shared.RankSnapshot.BOARDS;

/**
 * Worker 和查询接口共用的 Redis 读写约定。以实时榜为例，rank:a:{rt}:head 保存当前已发布版本，
 * 若版本为 101，总榜数据就在 rank:a:{rt}:v101:all。版本号示例做了简化。
 *
 * <p>写入时先用 acquire.lua 取得租约，每个非空分类分别执行 stage.lua，最后由 publish.lua
 * 一次切换四张榜共用的 head。候选写入过程中，读者仍可按旧 head 读取完整的旧版本。</p>
 */
@Component
@RequiredArgsConstructor
public class RankStore {
    private static final DefaultRedisScript<Long> ACQUIRE = script("acquire");
    private static final DefaultRedisScript<Long> STAGE = script("stage");
    private static final DefaultRedisScript<Long> PUBLISH = script("publish");
    private static final DefaultRedisScript<Long> RELEASE = script("release");
    private static final String HISTORY = "rank:a:history:pending";
    private final StringRedisTemplate redis;

    /**
     * owner 是每次申请时新生成的 UUID，用于识别锁的持有者。version 是该榜单的递增序号，
     * 既用于隔离各次计算的结果，也用作防止旧任务写回的版本令牌（Fencing Token）。
     * 例如 A 拿到 101 后暂停，租约过期后 B 拿到 102。即使 A 后来完成计算，也不能再发布 101。
     */
    public record Lease(Window window, String owner, long version) {}

    /** 相同周期共享一把锁。返回空表示已有任务在执行，或本次截止时间已被 acquire.lua 拦截。 */
    public Optional<Lease> acquire(Window window) {
        String prefix = window.key();
        String owner = UUID.randomUUID().toString();
        // lease 管当前执行权，fence 记录最近分配的序号和发布进度，head 记录用户正在读取的版本。
        Long sequence = redis.execute(ACQUIRE, List.of(prefix + "lease", prefix + "fence", prefix + "head"),
                owner, String.valueOf(window.asOf()), window.closed() ? "history" : "current");
        return sequence == null || sequence == 0 ? Optional.empty() : Optional.of(new Lease(window, owner, sequence));
    }

    public void release(Lease lease) {
        // 异常路径可能在租约到期后才执行，由 release.lua 确认 owner 一致再删除。
        redis.execute(RELEASE, List.of(lease.window().key() + "lease"), lease.owner());
    }

    /**
     * 发布一个窗口的完整快照。准备候选时不读取旧分数，也不向旧榜累加。
     * 同一个视频本轮从 100 降到 98 时，新版本直接记录 98。已经滑出窗口的视频无需单独扣分。
     * 若准备阶段中断，已写入的临时键会自行过期，读者仍通过原 head 查榜。
     */
    public void publish(Lease lease, RankSnapshot snapshot, Map<String, List<Score>> boards) {
        Window window = lease.window();
        // 先在 Java 端排除错配的窗口和版本。是否还持有租约必须等到最终发布时由 Redis 再确认。
        if (snapshot.version() != lease.version() || snapshot.windowStart() != window.start()
                || snapshot.asOf() != window.asOf()) throw new IllegalArgumentException("Mismatched rank lease");
        String prefix = window.key();
        Object previous = redis.opsForHash().get(prefix + "head", "version");
        // 下面按 publish.lua 的位置约定组装参数，Lua 下标从 1 开始。
        // KEYS[1..3] 为控制键，ARGV[1..7] 为任务身份、版本、四个毫秒时间字段和以秒为单位的有效期。
        List<String> keys = new ArrayList<>(List.of(prefix + "lease", prefix + "fence", prefix + "head"));
        List<String> args = new ArrayList<>(List.of(lease.owner(), Long.toString(lease.version()),
                Long.toString(window.start()), Long.toString(window.asOf()), Long.toString(snapshot.generatedAt()),
                Long.toString(snapshot.coverageStart()), Long.toString(window.ttlSeconds(snapshot.generatedAt()))));
        for (String category : BOARDS) {
            String key = dataKey(window, lease.version(), category);
            List<Score> scores = boards.get(category);
            if (scores.size() != snapshot.counts().get(category)) throw new IllegalStateException("Incomplete category");
            // KEYS[4..7] 与 ARGV[8..11] 按同一顺序追加。空榜也要占一个位置并声明数量为 0，
            // 只是不用执行 ZADD。这样后续分类的键和条数不会发生错位。
            keys.add(key);
            args.add(Integer.toString(scores.size()));
            if (scores.isEmpty()) continue;
            // 单个分类批量传给 stage.lua。参数形如 [100, V001, 80, V002]，每对依次是绝对播放量和视频 ID。
            List<String> pairs = new ArrayList<>(scores.size() * 2);
            for (Score score : scores) {
                pairs.add(Long.toString(score.viewCount()));
                pairs.add(score.videoId());
            }
            Long added = redis.execute(STAGE, List.of(key), pairs.toArray());
            // 新版本此前应为空。同批出现两个相同视频 ID 时，ZSet 只新增一个成员，数量不符就停止发布。
            if (added == null || added != scores.size()) throw new IllegalStateException("Invalid candidate count");
        }
        // KEYS[8..11] 为旧版的四个键，供脚本缩短旧版有效期。首次发布用不存在的 v0 键占位。
        long oldVersion = previous == null ? 0 : Long.parseLong(previous.toString());
        for (String category : BOARDS) keys.add(dataKey(window, oldVersion, category));
        // 只有脚本返回 1 才确认成功。0 代表发布资格失效，-1 表示至少一个候选榜条数不符。
        if (!Long.valueOf(1).equals(redis.execute(PUBLISH, keys, args.toArray()))) {
            throw new IllegalStateException("Lost lease or incomplete snapshot");
        }
    }

    public Optional<RankSnapshot> head(Window window) {
        // 一次取齐同一个 Hash 的版本、时间和各分类条数，避免分次查询刚好跨过一次版本切换。
        Map<Object, Object> data = redis.opsForHash().entries(window.key() + "head");
        if (data.isEmpty()) return Optional.empty();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String board : BOARDS) counts.put(board, Math.toIntExact(number(data, board)));
        return Optional.of(new RankSnapshot(number(data, "version"), number(data, "windowStart"),
                number(data, "asOf"), number(data, "generatedAt"), number(data, "coverageStart"), counts));
    }

    /**
     * 读取调用方已选定的版本，同一请求翻页时始终传入同一个 snapshot。
     * Optional.of(空列表) 表示正常空榜或翻到末尾。Optional.empty() 表示本版数据缺失或异常，
     * 调用方应丢弃已读页面，重新获取 head，避免把两个版本的名次拼在一起。
     */
    public Optional<List<Score>> page(Window window, RankSnapshot snapshot, String category, int offset, int size) {
        int total = snapshot.counts().get(category);
        if (offset >= total) return Optional.of(List.of());
        String key = dataKey(window, snapshot.version(), category);
        int limit = Math.min(total, offset + size);
        // 先核对整个榜的成员数，再核对本页的实际行数，覆盖两次 Redis 请求之间数据键过期的情况。
        if (!Long.valueOf(total).equals(redis.opsForZSet().zCard(key))) return Optional.empty();
        // Redis 的结束下标包含在结果内。Java 的 [offset, limit) 对应 Redis 的 offset 到 limit - 1。
        var tuples = redis.opsForZSet().reverseRangeWithScores(key, offset, limit - 1L);
        if (tuples == null || tuples.size() != limit - offset) return Optional.empty();
        List<Score> result = new ArrayList<>();
        for (var tuple : tuples) {
            Double score = tuple.getScore();
            if (score == null || score != Math.floor(score)) return Optional.empty();
            result.add(new Score(tuple.getValue(), score.longValue()));
        }
        return Optional.of(result);
    }

    // 历史请求放在单独的 ZSet 中，分数是最早执行时间（毫秒）。同一周期被多人访问时只排队一次，
    // addIfAbsent 也能保留失败后的延迟重试时间，避免每个接口请求都把任务提前。
    public boolean requestHistory(Window window, long now) {
        if (Boolean.TRUE.equals(redis.hasKey(window.key() + "no-coverage"))) return false;
        redis.opsForZSet().addIfAbsent(HISTORY, window.period().name() + ":" + window.id(), now);
        return true;
    }

    public void noCoverage(Window window) {
        // 采集开始前的周期暂时无法恢复，缓存五分钟以减少重复查询。它与确实没有播放的空榜含义不同。
        redis.opsForValue().set(window.key() + "no-coverage", "1", Duration.ofMinutes(5));
    }

    public void requestRevision(Window window, long now) {
        // repair 前缀让同一周期的重新计算与普通缓存恢复分别排队，RankJobs.history 会走不同分支。
        redis.opsForZSet().addIfAbsent(HISTORY, "repair:" + window.period().name() + ":" + window.id(), now);
    }

    public Set<String> pendingHistory(long now) {
        // 每轮最多取一条已到期请求。取出时不删除，处理完成后才调用 finishHistory 移除。
        return redis.opsForZSet().rangeByScore(HISTORY, 0, now, 0, 1);
    }

    public void finishHistory(String request) {
        redis.opsForZSet().remove(HISTORY, request);
    }

    public void deferHistory(String request, long until) {
        redis.opsForZSet().add(HISTORY, request, until);
    }

    private static long number(Map<Object, Object> data, String key) {
        if (data.get(key) == null) throw new IllegalStateException("Missing metadata " + key);
        try {
            return Long.parseLong(data.get(key).toString());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Invalid rank metadata " + key, e);
        }
    }

    private static String dataKey(Window window, long version, String category) {
        return window.key() + "v" + version + ":" + category;
    }

    private static DefaultRedisScript<Long> script(String name) {
        try {
            var resource = new ClassPathResource("ranking/" + name + ".lua");
            return new DefaultRedisScript<>(resource.getContentAsString(StandardCharsets.UTF_8), Long.class);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot load ranking script " + name, e);
        }
    }
}
