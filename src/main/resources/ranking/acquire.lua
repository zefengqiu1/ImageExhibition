-- RankStore.acquire 为同一榜单传入三个键，下面以实时榜为例。
-- KEYS[1] 是 rank:a:{rt}:lease，保存本轮任务的唯一身份 owner。
-- KEYS[2] 是 rank:a:{rt}:fence，保存已分配的最新序号 sequence 和已发布的截止时间 asOf。
-- KEYS[3] 是 rank:a:{rt}:head，指向读者当前能看到的快照。
-- ARGV 依次是 owner、目标截止时间（毫秒）、任务类型（current 或 history）。
-- 返回 0 表示跳过本轮，正数是新任务的版本号。检查与写入租约在同一次脚本执行中完成。

-- 即使下一次实时调度已经到来，只要上轮的租约还在，就不重复发起查询。
if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end

-- 禁止统计时间倒退。当前榜已有相同截止时间就跳过，历史修订则允许同一周期末尾重新出榜。
-- head 过期后 current 为 0，此时允许恢复到 last 对应的时间，但不能发布更早的结果。
local cutoff = tonumber(ARGV[2])
local last = tonumber(redis.call('HGET', KEYS[2], 'asOf') or '0')
local current = tonumber(redis.call('HGET', KEYS[3], 'asOf') or '0')
if cutoff < last or cutoff < current or (cutoff == current and ARGV[3] == 'current') then return 0 end

-- 取已分配序号加一、已发布版本加一、Redis 当前毫秒时间三者中的最大值。
-- 即使上次任务拿到版本后失败，保留的 sequence 也能避免下一次复用它的临时数据键。
local time = redis.call('TIME')
local seq = math.max(tonumber(redis.call('HGET', KEYS[2], 'sequence') or '0') + 1,
                     tonumber(redis.call('HGET', KEYS[3], 'version') or '0') + 1,
                     time[1] * 1000 + math.floor(time[2] / 1000))
-- 先分配新序号，成功发布后才推进 asOf。失败的当前榜仍有机会在同一个截止时间重试。
redis.call('HSET', KEYS[2], 'sequence', seq)
-- 90 秒后自动释放，没有自动续期。旧任务可能仍在运行，所以 publish.lua 还要核对 owner 和版本。
redis.call('SET', KEYS[1], ARGV[1], 'EX', 90)
return seq
