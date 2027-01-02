-- 任务异常退出或发现该周期没有数据覆盖时调用。KEYS[1] 是租约键，ARGV[1] 是本轮任务的 owner。
-- 必须在同一个脚本内比较再删除。A 的租约到期后若 B 已接管，A 的 finally 只能返回 0，不能释放 B 的锁。
if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
return 0
