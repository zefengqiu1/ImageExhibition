-- 方案 A。仅创建视频浏览明细和排行榜运行记录、历史结果。
-- 旧库由运维独立管理，重复运行这里的 DDL 不会删除数据或迁移已有列。
CREATE DATABASE IF NOT EXISTS dw_ods;
CREATE DATABASE IF NOT EXISTS dw_ads;

-- 同一浏览在 Kafka 重放后可能写入多行。MergeTree 的排序键不限制唯一性，
-- RankRepository.aggregate 会在每个视频和分类下对 event_id 精确去重。
CREATE TABLE IF NOT EXISTS dw_ods.ods_video_view_event
(
    event_id UUID,
    event_version UInt16,
    video_id String,
    category LowCardinality(String),
    -- 三个时间依次对应浏览发生、接口收到、明细入库。只有 event_time 决定事件属于哪个榜单窗口。
    event_time DateTime64(3, 'Asia/Shanghai'),
    received_time DateTime64(3, 'Asia/Shanghai'),
    ingested_at DateTime64(3, 'Asia/Shanghai') DEFAULT now64(3),
    -- 这三个字段用于追溯 Kafka 源记录。客户端重试时同一个 event_id 可能对应不同的 offset。
    kafka_topic LowCardinality(String),
    kafka_partition UInt32,
    kafka_offset UInt64,
    -- 主表按事件时间排序便于算榜。该投影按 ID 排序，供采集器跨批核对视频、分类和事件时间。
    PROJECTION by_event_id
    (
        SELECT event_id, video_id, category, event_time ORDER BY event_id
    )
)
ENGINE = MergeTree
PARTITION BY toYYYYMM(event_time)
ORDER BY (event_time, video_id, event_id);

-- 每次取得租约的任务都尝试记录执行结果。run_id 关联本次归档，version 对应 Redis 快照版本。
CREATE TABLE IF NOT EXISTS dw_ads.rank_run
(
    run_id UUID,
    rank_type LowCardinality(String),
    period_id String,
    window_start DateTime64(3, 'Asia/Shanghai'),
    as_of DateTime64(3, 'Asia/Shanghai'),
    coverage_start DateTime64(3, 'Asia/Shanghai'),
    -- 每个分区在算榜前采样的目标位点，便于排查消费延迟。实际明细按 [window_start, as_of) 过滤。
    input_offsets Map(String, UInt64),
    version UInt64,
    -- 保存各榜候选视频条数。历史恢复时用它核对归档，避免缺行结果被重新发布。
    row_counts Map(String, UInt32),
    duration_ms UInt64,
    finished_at DateTime64(3, 'Asia/Shanghai'),
    status LowCardinality(String)
)
ENGINE = MergeTree
PARTITION BY toYYYYMM(finished_at)
ORDER BY (rank_type, period_id, as_of, version, run_id);

-- 仅封榜/修订时留存候选，必须关联同一成功 run_id 后才可恢复。
CREATE TABLE IF NOT EXISTS dw_ads.ads_video_rank
(
    run_id UUID,
    rank_type LowCardinality(String),
    period_id String,
    category LowCardinality(String),
    video_id String,
    view_count UInt64,
    rank_position UInt16
)
ENGINE = MergeTree
ORDER BY (rank_type, period_id, run_id, category, rank_position);
