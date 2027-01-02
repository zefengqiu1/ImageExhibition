# Video Exhibition · Kafka 与 MongoDB 监控方案

这份文档面向[方案 A 的视频排行榜](./README-PLAN-A.md)。当用户反馈“播放后没上榜”或“排行榜打开很慢”时，先区分**榜单更新慢**和**接口读取慢**，再沿对应路径排查。

> **实施状态（2027-01-02）**　项目已接入 Spring Boot、Worker、Redis 和 Prometheus 自监控。Kafka 与 MongoDB 已有应用端指标。文中标为「拟接入」的采集器、面板、规则和通知渠道仍是设计建议。本次只新增文档。

[现有监控](#baseline) · [Kafka](#kafka) · [MongoDB](#mongodb) · [Grafana 面板](#dashboards) · [告警与通知](#alerts) · [排查示例](#diagnosis) · [接入与验收](#rollout)

<a id="baseline"></a>

## 01　现有监控能回答什么

| 现象 | 先看什么 | 接着检查 |
|---|---|---|
| 播放后榜单一直没更新 | 上报回执、消费组已提交位点、榜单 `asOf` | Worker 是否卡在写入 ClickHouse、发送死信或发布 Redis |
| 排名已更新，页面打开仍然慢 | 排行榜接口耗时、MongoDB 连接池等待数 | Redis 读取、MongoDB 批量查询、视频可见性过滤 |
| 没有播放，实时榜为空 | 接口是否成功、`asOf` 是否继续前进 | 时间在推进且结果为空是正常情况。接口 503 或时间停住才需要继续排查 |
| Grafana 曲线突然中断 | Prometheus 的 Targets 页面 | 依次确认采集器能否被抓取、能否连接服务、指标标签是否匹配 |

**两条业务路径**

- 写入与更新。浏览器上报 `video_view`，API 先到 MongoDB 核验视频，再发往 Kafka。Worker 消费后写入 ClickHouse，定时任务重新算分并发布 Redis 快照。
- 查询与展示。API 从 Redis 读取指定版本的分数和视频 ID，再向 MongoDB 批量获取当前可见的视频。读榜请求不会直接执行 ClickHouse 明细聚合。

### 本地入口

| 入口 | 用途 |
|---|---|
| [服务概览](http://localhost:3001/d/image-exhibition) | 查看上报确认、采集结果、算榜进度、Redis 和 ClickHouse 读取量 |
| [Spring Boot 3.x Statistics · 20727](http://localhost:3001/d/image-exhibition-spring-boot) | 选择后端应用 `worker1`，查看 JVM、HTTP 和 MongoDB 驱动连接池 |
| [Prometheus 查询](http://localhost:9090/) · [采集目标](http://localhost:9090/targets) · [告警](http://localhost:9090/alerts) | 试跑本文 PromQL，核对抓取状态和告警条件 |
| [API 健康](http://localhost:8081/actuator/health) · [Worker 就绪](http://localhost:8082/actuator/health/readiness) | 区分业务服务可用性和采集服务就绪状态 |
| [排行榜数据](http://localhost:8081/api/videos/rank/all) | 对照各周期的 `asOf`、`version`、`stale`、`partial`，例如实时榜截止时间在 `meta.realtime.asOf` |

以上链接沿用当前本地环境的 Grafana 端口 `3001`。其他环境按 `GRAFANA_PORT` 调整，Compose 默认值为 `3000`。本地启动方法见[项目 README](./README.md)。

### 采集架构

箭头表示指标来源与使用方。Prometheus 主动抓取指标，Grafana 查询 Prometheus。虚线表示拟接入的部分。

```mermaid
flowchart LR
    API["Spring Boot API"] -->|"Actuator"| P["Prometheus"]
    W["Worker"] -->|"Actuator"| P
    R[("Redis")] --> RE["Redis Exporter"] --> P
    K["Kafka"] -.-> KE["Kafka Exporter"]
    KE -.-> P
    K -.-> J["JMX Exporter"]
    J -.-> P
    M[("MongoDB")] -.-> ME["MongoDB Exporter"]
    ME -.-> P
    P --> G["Grafana"]
    P -.-> AM["Alertmanager"]
    AM -.-> N["邮件或消息渠道"]
```

[Prometheus 配置](./deploy/prometheus/prometheus.yml)的抓取间隔为 15 秒。当前有四个抓取任务，拟新增的地址均为 Docker 网络内地址。

| 状态 | 采集任务或组件 | 地址 | 数据来源 |
|---|---|---|---|
| 已配置 | `backend` | `backend:8081/actuator/prometheus` | API、Kafka 生产者、MongoDB 驱动 |
| 已配置 | `video-analytics-worker` | `worker:8082/actuator/prometheus` | Kafka 客户端、入库结果、算榜进度 |
| 已配置 | `redis` | `redis-exporter:9121/metrics` | Redis Exporter 连接 `redis:6379` |
| 已配置 | `prometheus` | `localhost:9090/metrics` | Prometheus 容器自身 |
| 拟接入 · 第一期 | `kafka-exporter` | `kafka-exporter:9308/metrics` | 连接 `kafka:9093`，采集主题、分区与消费组 |
| 拟接入 · 第一期 | `mongodb-exporter` | `mongodb-exporter:9216/metrics` | 连接 `mongo:27017`，采集数据库服务端状态 |
| 拟接入 · 第二期 | `kafka-jmx` | `kafka:7071/metrics` | 计划在 Broker JVM 内加载 JMX Exporter，7071 为建议端口 |

Alertmanager 是接收并分发告警的组件。若后续启用，建议使用 `alertmanager:9093`。它和 `kafka:9093` 的服务名不同，可在各自容器内使用相同端口。

<a id="kafka"></a>

## 02　Kafka 怎样判断消息卡在哪里

### 第一步，确认 API 发出了多少条事件

[AnalyticsController](./src/main/java/com/worker1/worker1/controller/AnalyticsController.java) 按每条事件返回回执。`accepted` 表示 Kafka 发送成功，Worker 后面还要处理这条消息。`retryable` 可能来自 MongoDB 核验失败、Kafka 发送失败或等待超时。`rejected` 表示事件校验未通过或视频不可见等情况。

| 现有指标 | 在 Grafana 上看什么 |
|---|---|
| `analytics_events_total` | 按 `status` 展示浏览事件的接受、可重试和拒绝速率 |
| `kafka_producer_record_send_total`、`kafka_producer_record_error_total` | 生产者累计发送与错误数量，画趋势时先对每条计数器求 `rate` |
| `kafka_producer_record_send_rate`、`kafka_producer_record_error_rate` | 客户端已经计算的每秒速率，直接展示 |
| `kafka_producer_topic_record_send_total`、`kafka_producer_topic_record_error_total` | 按 Topic 拆开浏览事件与搜索事件，避免把搜索流量算入浏览量 |

**现有 PromQL · 每秒各类浏览事件回执**

```promql
sum by (status) (
  rate(analytics_events_total{job="backend",type="video_view"}[5m])
)
```

若 `retryable` 上升而 Kafka 发送错误没有增加，先检查 MongoDB 连接池，再读上报接口回执中的 `reason`。例如 `catalog_unavailable` 表示无法核验视频，`timeout` 表示等待超时。当前指标只按状态和类型聚合。

### 第二步，区分三个消费进度

本项目使用 `video-view-events`、消费组 `video-collector-group` 和死信主题 `video-event-dlq`。[ViewCollector.consume](./src/main/java/com/worker1/ranking/worker/ViewCollector.java#L58) 先写 ClickHouse，再等待异常消息发送到死信主题，最后确认整批 Kafka 位点。

| 观察角度 | 指标 | 能回答的问题 |
|---|---|---|
| 客户端拉取进度，已有 | `kafka_consumer_fetch_manager_records_lag_max` | 客户端当前消费位置与分区末端最大相差多少？消息拉到内存后仍可能在等待写库 |
| 本轮算榜进度，已有 | `video_collector_lag` | 已提交位点离本轮启动时采样的固定目标还差多少？ |
| 整个消费组进度，拟接入 | `kafka_consumergroup_lag`、`kafka_consumergroup_lag_sum` | 最新分区末端与消费组已提交位点相差多少？积压集中在哪个分区？ |

**同一时刻，算榜可以开始，消费组仍可能落后。** 假设只有一个分区，位点表示下一条待读的位置。本次任务将目标固定在 1000，需要处理完位点 999。

| 时间 | Kafka 最新末端 | 固定 target | Worker 已提交 | 算榜还差 | 消费组还差 |
|---|---:|---:|---:|---:|---:|
| 11:00:15.000 | 1000 | 1000 | 980 | 20 | 20 |
| 11:00:15.200 | 1050 | 1000 | 990 | 10 | 60 |
| 11:00:15.600 | 1300 | 1000 | 1000 | 0 | 300 |

第三行已经满足本轮算榜条件。此时仍有 300 个位点的积压，需要继续观察后续提交速度。位点差只能近似反映待处理记录量，不能直接当作有效播放次数或延迟秒数。

[KafkaProgress.awaitCommitted](./src/main/java/com/worker1/ranking/worker/KafkaProgress.java#L69) 对每个分区单独计算 `max(0, target - committed)`，再求和。采样后大约每 200 毫秒检查一次，轮询预算约 3 秒。超时后本轮跳过算榜。实际统计由 [ClickHouse 聚合 SQL](./src/main/java/com/worker1/ranking/worker/RankRepository.java#L47) 的事件时间窗口决定，固定目标只用于等待进度。

`video_collector_lag` 初始值为 -1，表示尚未采样。它记录最近一次检查结果。Prometheus 每 15 秒采集一次，短暂的等待可能落在两次抓取之间。排查时应同时查看任务失败和榜单更新时间。

**现有 PromQL · 最近一次算榜进度检查还差多少个位点**

```promql
video_collector_lag{job="video-analytics-worker"} >= 0
```

对照客户端指标时要注意，[Kafka 的 records-lag-max](https://kafka.apache.org/36/operations/monitoring/) 使用消费者当前位置计算。即使消费者已拉取全部消息，ClickHouse 写入和位点提交也可能仍在进行。

### 第三步，确认消息是否处理完成

| 现有指标 | 读法 |
|---|---|
| `kafka_consumer_fetch_manager_records_consumed_total` | 客户端消费量。与发送量比较时要对齐 Topic、时间范围和实例 |
| `kafka_consumer_coordinator_assigned_partitions`、`kafka_consumer_coordinator_commit_total` | Worker 是否分到分区，是否有提交活动。提交次数和提交的消息数是两个量 |
| `video_collector_records_total` | `stored` 含合法的重复明细，`duplicate` 记录重投，`batch_failure` 记录失败批次。各分类可能重叠，不能相加当作播放量 |
| `video_rank_asof_seconds` | 各周期最近发布的统计截止时间，单位为 Unix 秒。对比 API 回应里的 `asOf` 时注意 API 使用毫秒 |

**现有 PromQL · 最近 5 分钟内各类采集结果的增量**

```promql
sum by (outcome) (
  increase(video_collector_records_total{job="video-analytics-worker"}[5m])
)
```

**现有 PromQL · 各榜距统计截止时间有多少秒**

```promql
time() - (video_rank_asof_seconds{job="video-analytics-worker"} > 0)
```

这条查询排除了尚未发布的 0 值。面板还应单独标出“尚未发布”和“无采样”，避免空白被理解成延迟为零。

### 第四步，补充 Kafka 服务端监控

第一期用 [Kafka Exporter](https://github.com/danielqsj/kafka_exporter) 通过 Docker 内部地址 `kafka:9093` 读取元数据和消费进度。宿主机调试地址是 `localhost:9092`。限制 `topic.filter` 和 `group.filter` 的范围，先覆盖浏览主题、死信主题和指定消费组。

| 拟接入的指标 | 面板用途 |
|---|---|
| `kafka_brokers` | 可发现的 Broker 数量，本地期望为 1 |
| `kafka_topic_partition_current_offset` | 主题各分区的末端位点，也可观察死信主题是否出现新写入 |
| `kafka_consumergroup_current_offset` | 每个分区最后提交到哪里，识别仍有流量但提交停滞的分区 |
| `kafka_consumergroup_members` | 消费组活跃成员数量，配合分区分配和 Worker 就绪状态查看 |
| `kafka_consumergroup_lag`、`kafka_consumergroup_lag_sum` | 同看逐分区积压和总积压，定位单分区热点 |

**接入后可用的 PromQL · 每个分区的已提交位点积压**

```promql
kafka_consumergroup_lag{
  job="kafka-exporter",
  topic="video-view-events",
  consumergroup="video-collector-group"
}
```

**第二期**在 Broker 上增加 JMX Exporter。重点检查 Produce 和 Fetch 请求耗时、请求队列、消息与字节吞吐量、JVM 堆和 GC、离线分区。多 Broker 部署再重点跟踪副本未同步和 Leader 变化。单 Broker 的副本告警为零，仍然可能只有一份数据。指标含义见 [Apache Kafka 监控文档](https://kafka.apache.org/36/operations/monitoring/)。

<a id="mongodb"></a>

## 03　MongoDB 怎样定位查询慢和连接等待

MongoDB 在两处影响视频业务。上报时，API 要确认视频可以公开浏览。读榜时，[VideoHotRankService](./src/main/java/com/worker1/worker1/service/VideoHotRankService.java#L46) 从 Redis 拿到候选 ID 和分数，再通过 [VideoDataService.getPublicByIds](./src/main/java/com/worker1/worker1/service/VideoDataService.java#L123) 批量取详情。若部分候选已下架，API 会从同一版本继续翻页。

### 先看 Java 应用的连接池

在 [Dashboard 20727](./deploy/grafana/dashboards/spring-boot-20727.json) 选择 `worker1`，展开 `MongoDB Connection Pool`。当前 Worker 专注 Kafka、ClickHouse 和 Redis，MongoDB 驱动指标主要在 API 进程里。

| 已采集指标 | 含义 | 怎么判断 |
|---|---|---|
| `mongodb_driver_pool_size` | 当前连接池内的连接数 | 与配置的最大连接数分开看，连接池会按需扩张 |
| `mongodb_driver_pool_checkedout` | 正在使用的连接数 | 如果它接近当前池大小，同时等待数增长，说明借连接开始排队 |
| `mongodb_driver_pool_waitqueuesize` | 正在等连接的请求数 | 持续排队时同步查看命令耗时和服务端负载 |
| `mongodb_driver_pool_checkoutfailed_total` | 获取连接失败累计次数 | 看时间窗口内的增量，区分历史失败与正在发生的故障 |
| `mongodb_driver_commands_seconds_count`、`mongodb_driver_commands_seconds_sum` | 命令次数与累计用时 | 用总耗时除以总次数，得到按命令次数加权的平均耗时 |
| `mongodb_driver_commands_seconds_max` | 记录到的最大命令耗时 | 观察耗时尖峰。最大值不能替代 P95 或 P99 |

**现有 PromQL · 按 API 实例查看连接等待**

```promql
sum by (instance) (
  mongodb_driver_pool_waitqueuesize{job="backend"}
)
```

**现有 PromQL · 近 5 分钟 MongoDB 驱动命令平均耗时，单位毫秒**

```promql
1000 *
sum by (instance) (rate(mongodb_driver_commands_seconds_sum{job="backend"}[5m]))
/
(sum by (instance) (rate(mongodb_driver_commands_seconds_count{job="backend"}[5m])) > 0)
```

分母只保留有命令执行的实例。没有流量时面板显示无样本。该平均值包含不同命令，定位某个慢查询还要按实际标签细分，并对照 API 耗时和查询计划。

例如某实例连接池上限为 100，100 个连接都在使用，另有 300 个请求等待。如果命令同时变慢，先检查索引、磁盘和数据库压力。直接扩大连接池可能让更多慢请求同时进入数据库。

### 再看 MongoDB 服务端

第一期拟接入 [Percona MongoDB Exporter](https://github.com/percona/mongodb_exporter)。按需启用采集项，先确认所选版本的 `/metrics` 实际名称，再编写面板。服务端字段可对照 [MongoDB serverStatus](https://www.mongodb.com/docs/manual/reference/command/serverstatus/)。

| 面板 | 关注的服务端指标 | 排查目的 |
|---|---|---|
| 节点与连接 | 可连接性、运行时间、当前连接数、可用连接数 | 识别重启、连接耗尽和客户端连接突增 |
| 读写压力 | 每秒查询、插入、更新、删除次数，读写耗时 | 区分流量增长与相同流量下的性能下降 |
| 查询效率 | 扫描文档数、扫描索引键数、返回文档数 | 发现扫描量异常放大，再定位具体查询 |
| WiredTiger | 缓存上限、已用与脏数据字节、淘汰量、页面读写 | 对照命令耗时和磁盘 I/O，判断热数据能否有效留在缓存 |
| 容量 | 数据库和索引大小、重点集合文档数与增长趋势 | 规划存储，避免对所有集合高频采集 |
| 副本集 | 可写 Primary、成员健康状态 | 本地 `rs0` 先看能否写入。将来增加副本后再看复制延迟、选举和 Oplog 覆盖时间 |

**部署注意事项**

- 本地是单节点副本集。容器通过 `mongo:27017` 直连，可沿用 `mongodb://mongo:27017/?directConnection=true`，避免驱动将副本集公布的 `localhost` 解释成采集器自身。多节点环境应改用成员都能访问的地址，另行验证副本发现。
- 启用认证的环境使用独立监控账号。按 Percona 文档核对 `admin` 库的 `clusterMonitor` 和 `local` 库的 `read` 权限。凭据通过部署环境注入，避免出现在代码、Grafana 标签和日志中。
- 服务端连接占用率可按 `当前连接数 ÷ (当前连接数 + 剩余可用连接数)` 估算。应用连接池等待数反映单个应用实例的体验，二者需要分别看。

<a id="dashboards"></a>

## 04　Grafana 面板怎么安排

保留已有的[服务概览](./deploy/grafana/dashboards/overview.json)和 Spring Boot 20727。日常先看业务结果，出现异常再进入两张拟新增的详情面板，保持相同的时间范围。可在 Grafana Explore 选择 [Image Exhibition Prometheus](./deploy/grafana/provisioning/datasources/prometheus.yml) 数据源试跑文中的查询。

| 区域 | Kafka Monitoring | MongoDB Monitoring |
|---|---|---|
| 顶部状态卡 | Broker 数、每秒生产与消费量、已提交位点积压、活跃消费者数 | 可写 Primary、当前连接、命令速率、平均耗时、数据大小 |
| 第一排趋势 | 生产和消费速率叠图，右侧展示消费组总积压 | 读写速率与命令耗时叠图，右侧展示连接池等待与失败 |
| 第二排定位 | 分区积压、提交位点、Worker 批次失败、死信新增 | 扫描与返回文档趋势、索引大小、WiredTiger 缓存及淘汰 |
| 第三排资源 | 第二期补 Broker 请求延迟、队列、JVM 和 GC | 第二期补磁盘空间、I/O 与多节点复制延迟 |
| 筛选项 | 环境、Topic、消费组、分区 | 环境、应用实例、MongoDB 节点、重点数据库 |

速率图统一标明每秒，积压图用位点数，延迟图注明秒或毫秒。查询结果缺失时显示“无数据”，不要自动填 0。避免把 `eventId`、`videoId`、用户 ID 或完整查询语句做成 Prometheus 标签，防止时间序列数量随业务数据增长。

<a id="alerts"></a>

## 05　告警与通知

### 已配置的五条规则

[video-alerts.yml](./deploy/prometheus/video-alerts.yml) 每 15 秒评估一次。下表中的回看窗口用于计算增量，`for` 表示条件还要连续成立多久才会触发。

| 规则 | 触发条件 | 持续时间 | 级别 |
|---|---|---|---|
| `VideoAnalyticsWorkerDown` | Prometheus 无法抓取 Worker | 1 分钟 | 严重 |
| `VideoCollectorBehind` | 算榜等待的位点差大于 0，或最近 2 分钟出现批次失败 | 1 分钟 | 警告 |
| `VideoEventContractViolation` | 最近 5 分钟出现冲突 ID、旧格式、字段异常、契约不符或解析失败 | 评估命中即触发 | 警告 |
| `VideoViewPublishFailures` | 最近 2 分钟内 `video_view` 的 `retryable` 回执有增量 | 1 分钟 | 警告 |
| `VideoRankingStale` | 距截止时间超过实时榜 30 秒、日榜 180 秒、周榜 900 秒或月榜 1800 秒 | 1 分钟 | 警告 |

实时榜超过 30 秒会在 API 中标记 `stale`，超过 60 秒会停止提供该快照。现有告警还需持续 1 分钟，因此接口可能先报 503。日常判断用户是否受影响时，应同时看接口错误率和榜单时间。代码见 [RankPeriod](./src/main/java/com/worker1/ranking/shared/RankPeriod.java) 和 [VideoHotRankService](./src/main/java/com/worker1/worker1/service/VideoHotRankService.java#L46)。

### 拟新增的告警

这些数值是第一轮试运行的建议。先对照高峰、低峰和低流量时段的实际数据，再决定生产阈值。相同根因的规则应合并通知，避免与现有五条重复报警。

| 对象 | 建议条件 | 持续时间或回看窗口 | 级别 |
|---|---|---|---|
| 采集器 | Kafka 或 MongoDB 采集目标抓取失败，或预期目标消失 | 持续 1 分钟 | 警告 |
| Kafka Broker | 可用 Broker 为 0 或无法连接集群 | 持续 1 分钟 | 严重 |
| Kafka 消费组 | 预期常驻的 `video-collector-group` 无活跃成员 | 持续 1 分钟 | 严重 |
| Kafka 积压 | 浏览 Topic 的消费组总积压超过 1000 个位点 | 持续 2 分钟 | 警告 |
| Kafka 积压趋势 | 连续有生产流量且积压持续增长 | 持续 3 分钟 | 警告 |
| Kafka 发送失败 | 同一 Topic 的发送错误占比超过 1%，且样本量足够 | 持续 2 分钟 | 严重 |
| Kafka 死信 | `video-event-dlq` 末端位点出现增长 | 回看 5 分钟 | 警告 |
| MongoDB 可用性 | 数据库无法连接，或副本集没有可写 Primary | 持续 1 分钟 | 严重 |
| MongoDB 服务端连接 | 连接占用率超过 80% | 持续 5 分钟 | 警告 |
| 应用连接池 | 等待获取连接的请求数持续大于 0 | 持续 2 分钟 | 警告 |
| 应用连接池 | 获取连接失败次数出现增量 | 回看 1 分钟 | 严重 |
| MongoDB 命令 | 5 分钟平均命令耗时超过 200 毫秒，且样本量足够 | 持续 3 分钟 | 警告 |
| 数据盘 | 文件系统使用率超过 85%，同时展示剩余可用字节 | 持续 5 分钟 | 警告 |

**采集器与被监控服务要分别判断。** `up = 1` 只说明 Prometheus 能抓到采集端。还需核对采集器与 Kafka 或 MongoDB 的连接状态。消费组消失时可能整条时间序列都不存在，单写“成员数等于 0”会漏报。建议为预期长期存在的目标增加缺失检测，并在采集器故障时合并下游缺失告警。

**磁盘要分层看。** Docker Desktop 内的 Linux 文件系统和 Mac 实际可用空间可能相差很大。两边都要采集，尤其要关注宿主机剩余空间。MongoDB 数据大小或 Kafka 日志大小只能解释部分磁盘消耗。建议优先补齐宿主机容量监控。

**通知渠道。** 当前 Prometheus 配置中没有 Alertmanager 接收端。先在 [Prometheus Alerts](http://localhost:9090/alerts) 核对规则状态。第二期可将告警接到 Alertmanager，按环境、服务和故障类型分组，邮件直接投递，钉钉或飞书通过适配的 Webhook 转发。接通后需要验证触发、去重和恢复通知。

<a id="diagnosis"></a>

## 06　遇到问题怎么查

### 场景 A　用户播放了视频，榜单没有变化

假设每秒写入 2000 条，Worker 每秒只完成 1000 条。按一条消息占一个位点、初始无积压估算，10 秒后约有 10000 个位点尚未追上。先看提交进度，再判断排行榜是否受影响。

1. **上报是否成功。** 看 `analytics_events_total`。若可重试回执上升，检查视频核验、Kafka 发送结果和超时日志。
2. **消费组是否还在提交。** 检查活跃成员、分区分配、最新位点和已提交位点。只有一个分区时，增加同组消费者无法让多个实例同时处理这个分区。
3. **是哪一步阻塞。** 拉取位点在前进、提交位点不动时，查看 `batch_failure`、ClickHouse 插入和死信发送。任一写入失败都可能让整批重试。
4. **算榜是否发布。** 对照 [RankJobs.execute](./src/main/java/com/worker1/ranking/worker/RankJobs.java#L161) 的进度检查、聚合、发布三步。若积压已消退但 `asOf` 停住，检查 ClickHouse 查询和 Redis 租约、版本、候选条数校验。
5. **上榜条件是否满足。** 截止时间已更新时，核对事件时间、分类、去重 ID、候选名次和视频可见性。滑动窗口中旧播放离开时，分数也可能保持不变。

在项目根目录执行以下只读命令，可在尚未接入 Kafka Exporter 时核对消费组。该命令使用 Docker 网络内的 Kafka 地址。

```bash
docker compose exec -T kafka kafka-consumer-groups --bootstrap-server kafka:9093 --describe --group video-collector-group
```

检查每个分区的 `CURRENT-OFFSET`、`LOG-END-OFFSET` 和 `LAG`。间隔一段时间再看一次，比单个时间点更容易识别“正在追赶”和“提交停住”。若新组还没有提交记录，先检查分配和首批处理结果。

### 场景 B　Redis 很快，排行榜接口却要两秒

假设 Redis 读取只花 1 毫秒，借用 MongoDB 连接等待 800 毫秒，查询详情又花 1200 毫秒。仅这三段就超过 2 秒。先对照 API 响应时间、连接池等待和数据库命令耗时，再决定是否需要调整连接池。

| 同时观察到的现象 | 下一步 |
|---|---|
| 等待数持续增长，数据库命令耗时也升高 | 先查慢查询、索引、WiredTiger 淘汰和磁盘 I/O |
| 等待数增长，命令耗时稳定 | 对照流量、每个实例的连接上限和连接持有时间 |
| MongoDB 和 Redis 都稳定，仅榜单接口变慢 | 核对接口是否多次翻页、候选是否大量下架、读取期间是否重试了快照 |

### 场景 C　电影列表只返回 20 条，却扫描了 50 万条

以 `GET /api/videos/list/movie?page=0&size=20` 为例。若请求量变化很小，扫描文档数却明显上涨，先查看 [VideoDataService](./src/main/java/com/worker1/worker1/service/VideoDataService.java) 的过滤、排序、分页和计数逻辑。把接口内的计数查询与列表查询分开分析。

服务端扫描指标是汇总值。定位到具体慢查询后，在受控环境使用 `explain("executionStats")` 核对 `nReturned`、`totalDocsExamined`、`totalKeysExamined` 和执行计划，确认实际条件能否使用合适的索引。

<a id="rollout"></a>

## 07　接入顺序与验收

### 第一期　复用现有应用指标，补齐中间件视角

1. 在 Docker 内部网络增加 Kafka Exporter 和 MongoDB Exporter，固定经过验证的镜像版本。采集端口只供 Prometheus 访问。基础监控预计无需改动 Java 业务逻辑。
2. 在 Prometheus 增加两个独立的抓取任务，沿用 15 秒间隔。先检查目标、指标名和标签，再添加面板和告警。采集成本较高的集合统计按需降低频率。
3. 把两张新面板放入现有 Grafana 自动加载目录。复用 Prometheus 数据源，保留已有服务概览和 20727 面板。
4. 先观察基线，再启用新阈值。优先增加宿主机和 Docker 数据盘容量监控。

### 第二期　补充内部资源和外部通知

- 加入 Kafka JMX Exporter 和 ClickHouse 服务端监控，区分 Broker 请求排队、Worker 消费变慢与 ClickHouse 写入异常。
- 补充宿主机与容器 CPU、内存、磁盘 I/O、容器重启和剩余空间趋势。
- 接入 Alertmanager，验证真实接收渠道能收到一次故障通知和一次恢复通知。

### 预计涉及的项目文件

| 文件 | 后续改动 |
|---|---|
| [docker-compose.yml](./docker-compose.yml) | 本地增加采集器，并挂载新增规则文件 |
| [Jenkinsfile](./Jenkinsfile) 和 [deploy/monitoring.sh](./deploy/monitoring.sh) | 部署采集器、传入连接参数、校验配置并将新规则复制到 Prometheus 容器 |
| [deploy/prometheus/prometheus.yml](./deploy/prometheus/prometheus.yml) | 增加抓取任务、加载新规则，后续配置通知接收端 |
| [deploy/prometheus/video-alerts.yml](./deploy/prometheus/video-alerts.yml) | 保留业务告警，检查与新增规则的重叠条件 |
| `deploy/prometheus/kafka-alerts.yml`、`deploy/prometheus/mongodb-alerts.yml` | 计划新增两份中间件告警规则 |
| `deploy/grafana/dashboards/kafka.json`、`deploy/grafana/dashboards/mongodb.json` | 计划新增两张详情面板，沿用[现有自动加载配置](./deploy/grafana/provisioning/dashboards/default.yml) |
| [deploy/check-monitoring.sh](./deploy/check-monitoring.sh) | 扩展发布后的只读检查，同时验证采集目标和中间件实际状态 |

### 接入完成后的验收清单

- [ ] 原有四个抓取任务正常。第一期新增两个目标后，Targets 页面能看到六个预期目标。
- [ ] 同一时间段内，Kafka 面板按分区显示的消费进度与命令行结果基本一致，允许存在抓取间隔造成的差异。
- [ ] 在隔离测试环境制造短暂消费延迟，确认积压上升，恢复后积压回落，榜单 `asOf` 继续推进。
- [ ] 对照一次普通视频列表请求和一次非空排行榜请求，确认驱动命令、连接池和 MongoDB 服务端面板均有可解释的数据。
- [ ] 能区分无流量、采集器不可达、中间件不可达以及指标缺失。无流量时不会因分母为零触发失败率告警。
- [ ] 在测试环境验证规则加载、告警触发和恢复。若已启用外部通知，再确认收件人收到预期消息。
