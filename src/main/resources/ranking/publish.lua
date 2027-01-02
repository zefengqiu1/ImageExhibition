-- RankStore.publish 已把候选写入各自的新版本。此脚本统一校验并切换 head，同一周期的键使用同一哈希槽。
-- KEYS[1..3] 依次为 lease、fence、head，KEYS[4..7] 为新版本，KEYS[8..11] 为旧版本。
-- ARGV[1..7] 依次为 owner、版本号、窗口起点、截止时间、生成时间、采集起点、head 的有效秒数。
-- ARGV[8..11] 为四张榜预期的视频数。所有四元组的顺序都与 RankSnapshot.BOARDS 一致，即 all、movie、drama、variety。
-- 返回 1 表示发布成功，0 表示任务失去发布资格，-1 表示候选数量不符。

-- 例如任务 A 暂停超过 90 秒，B 接管并发布了新版本。A 恢复后即使写完自己的临时键，
-- 也会因租约已丢失、持有者变化或序号落后而被拒绝。最后再检查已发布的截止时间不能倒退。
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
if redis.call('HGET', KEYS[2], 'sequence') ~= ARGV[2] then return 0 end
if tonumber(redis.call('HGET', KEYS[2], 'asOf') or '0') > tonumber(ARGV[4]) then return 0 end

-- i=1 时比较总榜 KEYS[4] 和 ARGV[8]，其余三张榜同理。缺失的键 ZCARD 为 0，只有预期为空时才通过。
-- 所有校验都放在写操作之前，任一校验失败时旧 head 和旧榜的有效期都保持原样。
for i = 1, 4 do
    if redis.call('ZCARD', KEYS[3+i]) ~= tonumber(ARGV[7+i]) then return -1 end
end

-- 新榜数据比 head 多留 120 秒，旧榜也保留 120 秒。切换前已读到旧版本的请求还能按原版本继续翻页。
local ttl = tonumber(ARGV[7])
for i = 1, 4 do
    redis.call('EXPIRE', KEYS[3+i], ttl + 120)
    redis.call('EXPIRE', KEYS[7+i], 120)
end

-- fence 记录成功发布到哪个时刻。head 一次写入版本、窗口和各榜条数，读者据此定位同一份快照。
-- 这里的原子性限定在 Redis 脚本内，前面的 ClickHouse 查询和后面的运行记录各自独立。
redis.call('HSET', KEYS[2], 'asOf', ARGV[4])
redis.call('HSET', KEYS[3], 'version', ARGV[2], 'windowStart', ARGV[3], 'asOf', ARGV[4],
           'generatedAt', ARGV[5], 'coverageStart', ARGV[6], 'all', ARGV[8], 'movie', ARGV[9],
           'drama', ARGV[10], 'variety', ARGV[11])
redis.call('EXPIRE', KEYS[3], ttl)
-- 脚本开头已确认持有者，切换与释放之间不会插入其他客户端的抢锁操作。
redis.call('DEL', KEYS[1])
return 1
