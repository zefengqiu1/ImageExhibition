-- 这里只准备一个分类的新版本，读者使用的 head 保持不动。
-- KEYS[1] 是新版本的 ZSet，例如 rank:a:{rt}:v101:all。ARGV 依次传入播放量、视频 ID，最多 1000 对。
-- 新键必须尚未使用。遇到同版本重写时拒绝合并，避免上次残留的视频混入本轮结果。
if redis.call('EXISTS', KEYS[1]) == 1 then return -1 end

-- ZADD 写本窗口的完整分数。若连续两轮都算出 V001 为 100，两个版本各存 100，读者只读其中一版。
-- 同一批里重复的视频 ID 只新增一个成员，Java 会核对返回的新增数和候选数，发现差异就停止发布。
local count = redis.call('ZADD', KEYS[1], unpack(ARGV))
-- 如果进程写到一半退出，临时键在 120 秒后自动清理。发布成功时 publish.lua 会延长有效期。
redis.call('EXPIRE', KEYS[1], 120)
return count
