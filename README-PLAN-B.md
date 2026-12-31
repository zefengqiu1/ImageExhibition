# Video Exhibition · 方案 B 视频排行榜架构

**Kafka 接收浏览事件，Redis 计算实时榜，ClickHouse 生成日榜、周榜和月榜。四张榜都从 Redis 读取。**

> 设计稿 · 2027-01-01 · 适用于当前 Spring Boot 3 / Java 17、React / TypeScript、MongoDB 项目。
>
> 本文描述拟实施的架构，仓库当前仍使用原有写榜逻辑。文中的批量大小、时间阈值和容量示例用于首轮验证，投产值需以压测和业务要求为准。

## 一页看懂方案

收到一次 `video_view` 后，业务服务只向 Kafka 发布一条规范事件。采集服务和排行服务各读一份。采集服务将明细批量落入 ClickHouse，排行服务立即更新 Redis 时间桶。排行服务另有定时任务，从 ClickHouse 重算自然日、周、月榜，发布到 Redis。读榜接口只取排好序的候选视频，再去 MongoDB 批量查询可公开展示的详情。

| 产品功能 | 怎么计算 | 建议刷新周期 | 用户读取 | 发生故障时 |
|---|---|---:|---|---|
| 近 5 分钟实时榜 | Kafka → Redis 时间桶 → 合并分数 | 5 秒，可调至 10 秒 | Redis 实时快照 | 在新一组桶中重放最近事件 |
| 今日榜 | ClickHouse 聚合当天有效浏览 | 1 分钟 | Redis 日榜 | 保留同一日期最后一份可信快照 |
| 本周榜 | 周一零点至统计截止时刻 | 5 分钟 | Redis 周榜 | 从明细或完整汇总重算 |
| 本月榜 | 月初零点至统计截止时刻 | 10 分钟 | Redis 月榜 | 从明细或完整汇总重算 |
| 历史周榜、月榜 | 周期结束后生成，迟到数据触发修订 | 结束后及补算时 | Redis 命中直接返回，缺失时从 ClickHouse 历史结果回填 | 按周期与版本恢复 |

**第一版建议** 保留现有的 5 个分钟桶口径，提前在后台合并。若产品承诺精确的「过去 300 秒」，直接选用 [60 个 5 秒桶](#realtime)，在每个 5 秒边界对齐计算。两种实现的首次开发成本、Redis 开销和精度不同。

**阅读导航**

| 想解决的问题 | 对应章节 |
|---|---|
| 为什么选方案 B，需要几个服务 | [01 架构与取舍](#architecture) · [02 服务边界与现状](#services) |
| 一次浏览怎样进入系统 | [03 统计规则](#semantics) · [04 事件协议](#event) · [05 Kafka 交付](#kafka) |
| 四张榜怎么算，怎样避免重复 | [06 ClickHouse 明细与汇总](#storage) · [07 实时榜](#realtime) · [08 周期榜](#periods) |
| 如何换榜、查榜和恢复 | [09 Redis 发布](#publish) · [10 业务查询](#query) · [11 故障与重建](#recovery) |
| 如何上线和验收 | [12 监控与容量](#ops) · [13 迁移与回滚](#rollout) · [14 可复核样例](#examples) · [15 验收清单](#tests) |

<a id="architecture"></a>

## 01　架构与取舍

```mermaid
flowchart LR
    UI["React 视频详情页"] -->|"POST /api/analytics/track"| API["业务服务"]
    API -->|"按 videoId 分区"| K["Kafka · video-view-events.v1"]
    K -->|"video-collector-group"| C["采集服务"]
    K -->|"video-ranking-group"| RT["排行服务 · 实时消费"]
    C -->|"批量追加明细"| CH[("ClickHouse")]
    CH -->|"按事件时间聚合"| JOB["排行服务 · 周期任务"]
    JOB -->|"保存历史版本"| CH
    JOB -->|"日榜、周榜、月榜"| R[("Redis")]
    RT -->|"时间桶、实时快照"| R
    UI -->|"GET /api/videos/rank/..."| API
    API -->|"取有序候选 ID 与分数"| R
    API -->|"批量查可见视频"| M[("MongoDB")]
```

图中两处「排行服务」是同一个服务内的两类任务。实时消费和周期查询使用独立线程池与超时预算，防止一个慢月榜查询拖住 Kafka 消费。Prometheus 采集三类服务和基础设施指标，Grafana 展示处理延迟、失败率及榜单新鲜度。

### 三种方案放在一起看

| 判断维度 | A · 全部查 ClickHouse | B · Kafka 实时计分 + ClickHouse 周期汇总 | C · Kafka + Flink |
|---|---|---|---|
| 实时榜更新时间 | 受落库、查询和调度共同影响 | 受消费者延迟和合并频率影响 | 受流任务、水位线与输出策略影响 |
| 高频读榜 | 都可用 Redis 缓存结果 | 读成本与浏览事件量分离 | 都可用 Redis 缓存结果 |
| 迟到与纠错 | 统一用 SQL 重算，最直接 | 短窗口补入，长周期重算，需要两路对账 | 框架提供事件时间与状态机制，仍需定义迟到策略 |
| 故障影响 | ClickHouse 中断时所有榜停止刷新 | ClickHouse 中断时，实时榜仍可运行 | 依赖流处理集群及状态恢复 |
| 新增运维负担 | 最低 | 两个消费组、Redis 状态、周期任务 | 集群、状态、检查点和任务升级 |
| 选择条件 | 流量小、允许分钟级实时性 | 需要秒级展示，团队能维护 Spring Boot 和两种存储 | 大量并发窗口、复杂乱序规则或状态规模超出当前方案 |

**选择 B 的原因。** 5 分钟内的浏览很快过期，适合增量计算。周榜和月榜需要跨天归并、补历史和纠错，按周期从可追溯明细重算更容易核对。把两类计算分开后，一条电影浏览只需更新总榜和电影榜的两个短期桶，日、周、月的 Redis 写入量由任务频率控制。

**要付出的代价。** 接口确认后榜单不会立刻同步，两个消费组可能进度不同。Redis 和 ClickHouse 也没有共同事务。团队需要维护一份事件协议、两套幂等措施、快照版本与重建流程。若流量小且可接受更慢刷新，A 的维护成本更低。先对 B 做压测，只有在有证据表明状态或窗口复杂度已成为瓶颈时，再评估 C。

<a id="services"></a>

## 02　服务边界与现状

### 建议的部署单元

| 部署单元 | 负责的工作 | 明确边界 |
|---|---|---|
| `video-business-service` | 沿用现有后端，校验埋点，生产 Kafka 消息，查询 Redis 和 MongoDB | 不在埋点请求里计算热榜，不向浏览器暴露 Kafka |
| `video-collector-service` | 消费、校验、批量落库、处理坏消息，追踪各分区的写入进度 | 不更新 Redis 排行榜 |
| `video-ranking-service` | 消费实时事件、合并时间桶、查询 ClickHouse、发布和修订快照 | 只写版本化的排行数据，不修改视频业务资料 |

可先用一个代码仓库、三个可分别启动的 Spring Boot 应用。共用事件契约和时间规则，单独配置数据库权限、连接池、线程池和部署资源。无需为每张榜启动一个服务。

```text
video-platform/
├── video-contracts/                    事件 DTO、版本、样例、分类和时间规则
├── video-business-service/             沿用目前的视频及埋点 API
│   ├── AnalyticsController
│   ├── VideoEventProducer
│   └── HotRankController / RankQueryService
├── video-collector-service/
│   ├── VideoViewConsumer / EventValidator
│   └── ClickHouseBatchWriter / DeadLetterPublisher
└── video-ranking-service/
    ├── VideoRankConsumer / RealtimeRankService
    ├── PeriodRankService / RankScheduler
    └── RankSnapshotPublisher / RankRebuildService
```

### 对照当前仓库，改造时先处理这些问题

| 当前位置 | 现状与风险 | 方案 B 的改法 |
|---|---|---|
| `video_exhibition/src/components/ImageDetail.tsx` | 详情请求成功后调用 `trackVideoView`，并不表示已播放视频 | 保留详情浏览 PV 口径，播放行为将来单独定义 |
| `video_exhibition/src/utils/analytics.ts` | 新事件入队就调用 `flush()`，网络异常会重新入队，目前没有稳定的事件 ID | 创建事件时生成 `eventId`，重试保留原 ID，按响应逐条确认 |
| `AnalyticsController.trackEvents` | 先调用 `recordView`，再发送包含 `userInfo/event` 的消息。当前成功计数没有等待 Kafka 确认 | 单一发送入口，按每个发送结果返回状态 |
| `VideoHotRankService.recordView` 与 `VideoViewEventProducer` | 启用 Kafka 后，前者还可调用后者发送 `VIEW` 到同一个旧 Topic。一次浏览可能对应两种消息 | 消除嵌套发送。规范新流只接收 `video_view`，隔离旧 `VIEW/BATCH_VIEW` |
| `VideoHotRankService.getRealtimeTop` | 每次用户请求拉取 5 个完整 ZSet，在 Java 里合并排序 | 排行服务定时计算，API 只读 Top N |
| `HotRankController.enrichRankData` | 循环逐条查详情，查不到时仍可能返回缺少详情的 ID | 批量查公开内容，恢复排名顺序，过滤下架条目并补位 |
| `application-prod-lite.properties` | `feature.kafka.enabled=false`，同时排除了 `KafkaAutoConfiguration` | 新部署配置须同时解除排除并开启 Kafka，保留旧配置供回滚 |
| `dw_schema.sql` | 现有仓库脚本主要使用图片事件、`image_id` 和旧 ETL 结构 | 新增独立的视频表和版本化迁移，避免直接套用旧脚本 |

**先解决双发，再切换统计。** 旧消息缺少共享的 `eventId`。仅凭相同视频、时间和会话，无法可靠判断两条历史记录是否属于同一次浏览。

<a id="semantics"></a>

## 03　先固定统计规则

| 问题 | 第一版建议 |
|---|---|
| 一次浏览是什么 | 进入视频详情且加载成功，一次逻辑访问产生一个 `video_view`。组件重复渲染或网络重试复用同一个 ID |
| 用什么分数 | 有效浏览次数 PV，每个事件加 1。不同访问使用不同 ID，同一用户可以产生多次 PV |
| 要不要 UV、有效播放、时长加权 | 本版不计入。单独记录 `video_play` 或 `video_watch_end` 后再设计其他指标 |
| 什么时间生效 | 以经过校验的 `eventTime` 为准，服务端另外记录 `receivedTime`，采集时记录 `ingested_at` |
| 时区与边界 | 统一 `Asia/Shanghai`。区间左闭右开 `[start, end)`，刚好落在午夜的浏览只属于新的一天 |
| 分类怎么算 | `movie`、`drama`、`variety` 各自加 1，并向 `all` 加 1。分类缺省、未知或为 `all` 时只记总榜一次，计入质量指标 |
| 分类后来发生变化 | 统计沿用事件发生时被冻结的分类。展示时仍按视频当前审核及发布状态过滤 |
| 同分怎么排 | 浏览数降序，然后按规范化 `videoId` 的字节序降序。使用相同的 ASCII 字符串表示，名次按顺序连续编号 |
| 保留多少 | 每个维度先生成 Top 1000，接口默认 10，建议上限 100。保留额外候选用于下架补位 |

`eventId` 解决重复投递。用户持续刷新页面会产生不同的 ID，仍需业务侧单独定义防刷规则。若以后需要「同一用户 30 秒内只记一次」，应在两条消费路径共享的资格判断中统一实现，并对统计口径升级版本。

**时间校验建议。** 先约定移动端和浏览器可接受的时钟偏差。例如，超出服务端时间 30 秒的未来事件先隔离，小幅超前的事件到达自身时间后再参与统计。超过 24 小时才首次上报的记录进入受控补录流程。两项阈值均可调整。Kafka 积压导致的延迟应按已记录的接收时间判断，不能把合法的历史事件当作无效上报丢弃。

<a id="event"></a>

## 04　事件协议与接口确认

### 4.1 从详情页到 Kafka

```mermaid
sequenceDiagram
    participant Web as 详情页
    participant API as 业务服务
    participant K as Kafka
    participant C as 采集服务
    participant CH as ClickHouse
    participant S as 排行服务
    participant R as Redis
    Web->>API: POST /api/analytics/track，携带稳定 eventId
    API->>API: 校验、归一化、冻结计分字段
    API->>K: send，key = videoId
    alt 收到 broker 确认
        K-->>API: partition 和 offset
        API-->>Web: accepted
    else 失败或超时
        API-->>Web: retryable，保留原 eventId
    end
    par 明细消费
        K-->>C: 按分区拉取
        C->>CH: 批量 INSERT
        CH-->>C: 写入确认
        C->>K: 提交采集组进度
    and 实时消费
        K-->>S: 独立消费组拉取
        S->>R: 去重并更新有效时间桶
        R-->>S: 已计分、重复或窗口已过
        S->>K: 提交排行组进度
    end
```

图中的两路消费只针对 Kafka 中实际可读的消息，消息可被消费的时间与 HTTP 响应返回的时间没有固定先后顺序。HTTP 超时可能发生在消息已经写进 Kafka 之后，所以调用方必须允许用原 ID 重试。收到 `accepted` 只说明消息已经由 Kafka 确认，不能据此判断接口返回时四张榜都已更新。

### 4.2 推荐的 Kafka 消息

浏览器沿用现有 `{userInfo, events[]}` 批量请求。后端将每个浏览事件转换成一条扁平消息。示例展示一条跨午夜收到的记录。

```json
{
  "eventId": "550e8400-e29b-41d4-a716-446655440003",
  "eventType": "video_view",
  "eventVersion": 1,
  "videoId": "v01",
  "category": "movie",
  "eventTime": "2026-12-31T23:59:58.000+08:00",
  "receivedTime": "2027-01-01T00:00:03.000+08:00",
  "userId": "anon_10086",
  "sessionId": "session_abc123",
  "deviceType": "mobile",
  "source": "homepage"
}
```

| 字段 | 生成位置 | 约束与用途 |
|---|---|---|
| `eventId` | 客户端创建一次逻辑访问时 | UUID，队列重试、接口重发、死信回放均保持原值 |
| `eventType / eventVersion` | 业务服务 | 只接受已支持的类型和版本。兼容升级可增加可选字段，破坏性变更需显式迁移 |
| `videoId` | 详情页提供，服务端校验 | 非空、长度受限、规范化，作为 Kafka Key 和 Redis 成员 |
| `category` | 按可信的视频分类快照校验 | 首次形成计分事实后固定，避免两次消费时查询到不同分类 |
| `eventTime` | 对应前端 `timestamp` | 前端 Unix 毫秒转为带偏移的时间，存储保留毫秒精度 |
| `receivedTime` | 业务服务 | 接收时间，用于判断客户端迟到与端到端延迟 |
| `userId / sessionId` | 身份上下文或匿名访问标识 | 排 PV 可省略。需要分析时保留最少且去标识化的值，不在指标标签中使用 |
| `deviceType / source` | 客户端，服务端按枚举过滤 | 可选分析维度，不能由其控制计分权重 |

**同 ID 的内容必须稳定。** 同一个 `eventId` 只能对应一个视频、一个有效事件时间和一个分类。重试改变接收时间不改变计分事实。建议入站校验保存首次规范化的计分字段或摘要，在允许的客户端重试期内复用。冲突事件隔离并报警，修正走受控重建。若落地为独立校验存储，要将其可用性计入入口依赖。不能仅凭一条「见过此 ID」的记录跳过尚未确认的 Kafka 发送。

当前页面卸载时才更新 `viewDuration`，首次请求可能早已发出。若要统计观看时长，另外上报结束事件，使用 `viewId` 关联。禁止为补充时长再发一次计分浏览。

### 4.3 批量请求的部分成功

```json
{
  "success": false,
  "successCount": 1,
  "failCount": 2,
  "results": [
    {"eventId": "550e8400-e29b-41d4-a716-446655440101", "status": "accepted"},
    {"eventId": "550e8400-e29b-41d4-a716-446655440102", "status": "retryable", "reason": "broker_timeout"},
    {"eventId": "550e8400-e29b-41d4-a716-446655440103", "status": "rejected", "reason": "invalid_video_id"}
  ]
}
```

1. 业务服务先发出整批异步请求，再在统一超时预算内汇总结果。调用 `send()` 本身不等于收到确认，需处理同步异常和异步异常。参见 [Spring Kafka 的消息发送结果](https://docs.spring.io/spring-kafka/reference/kafka/sending-messages.html)。
2. 仅删除 `accepted`。对 `retryable` 做有上限的指数退避和随机抖动，`rejected` 记录错误原因并停止重试。整个请求无响应时，使用原 ID 重试未确认的条目。
3. 当前前端仅捕获网络异常，还要处理 HTTP 200 内的部分失败。整批因 Kafka 不可用而无法确认时，可返回 HTTP 503。埋点故障不应阻止正常的视频展示。
4. 若只使用内存队列，页面关闭可能丢失未确认的事件。对完整性要求更高时，用有容量和期限限制的本地队列保存未确认事件。明确浏览器端至服务端的保障边界。

<a id="kafka"></a>

## 05　Kafka 配置与消费确认

### 5.1 一个浏览流，两个消费组

原方案中的逻辑 Topic 为 `video-view-events`。当前代码已使用同名 Topic，为避免两种旧载荷混入新消费者，本设计示例使用 **`video-view-events.v1`** 作为迁移后的物理 Topic。全新环境也可沿用无后缀的名称，两端配置必须一致。不要让新消费者同时订阅两条包含同一业务事件的流。

| 配置项 | 建议起点 | 原因及限制 |
|---|---|---|
| Key | `videoId` | 固定分区规则下，同视频倾向落入同一分区。爆款可能形成热点，先监测再考虑按视频分片、二次聚合 |
| 分区 | 3～6 | 在一个消费组内，并行消费通常受分区数限制。扩分区会改变默认 Key 路由，计分按事件时间处理 |
| 副本与确认 | 开发单机 1 副本。生产具备 3 个独立 Broker 时，可用 3 副本、`min.insync.replicas=2`、`acks=all` | 副本不足时优先让发送失败并重试。单机无法提供同等级容错 |
| Producer | `enable.idempotence=true`、`retries>0`、`max.in.flight.requests.per.connection<=5` | 覆盖生产者内部重试。浏览器重复请求、消费重放仍靠业务 ID |
| 消息保留 | 从 7 天评估，同时检查按字节保留上限 | 需覆盖最长故障、补数和追赶时间。按视频 ID 分区的浏览流不能只保留每个 Key 最后一条 |
| 采集组 | `video-collector-group` | 拉取所有合规事件，批量写入 ClickHouse |
| 排行组 | `video-ranking-group` | 独立拉取相同事件，计算实时榜 |
| 死信 | `video-event-dlq` | 保存来源消费组、原 Topic、分区、位点、事件 ID、版本、失败原因和可安全回放的内容 |

同组副本分摊分区，不同消费组各自维护消费进度。将 Collector 和 Ranking 放入同一组会导致两边各收到部分事件。参考 [Kafka 消费组与提交语义](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html)、[Producer 配置](https://kafka.apache.org/41/configuration/producer-configs/) 与 [Topic 配置](https://kafka.apache.org/41/configuration/topic-configs/)。

搜索事件可以继续使用当前的 `search-events`。后续要引入点赞、收藏或分享时再增加 `video-interaction-events`，不让这些事件进入浏览量计分。

### 5.2 配置示例

以下是三个应用分别需要的关键项。示例省略地址认证、序列化和超时策略。地址需按实际网络设置，当前 Compose 中宿主机访问 `localhost:9092`，同网络容器访问 `kafka:9093`。

```properties
# 业务服务
feature.kafka.enabled=true
spring.kafka.bootstrap-servers=kafka:9093
spring.kafka.producer.acks=all
spring.kafka.producer.properties[enable.idempotence]=true
spring.kafka.producer.properties[max.in.flight.requests.per.connection]=5
```

```properties
# 两个消费者均使用，group-id 分别配置
spring.kafka.bootstrap-servers=kafka:9093
spring.kafka.consumer.enable-auto-commit=false
spring.kafka.listener.ack-mode=manual_immediate

# 采集服务使用这一项，排行服务改为 video-ranking-group
spring.kafka.consumer.group-id=video-collector-group
```

实现时明确 listener 的记录或批量模式，在容器消费线程上确认已完成的批次。关闭自动提交不会自动解决错误处理、异步乱序完成或分区再均衡。首版优先采用能完整确认一次 poll 的同步批次，必须跨 poll 拼批时再实现按分区跟踪连续进度。

### 5.3 至少一次交付，按分区确认

```text
拉取一批记录
  ├─ 合法数据 → 目标写入成功，或确认是重复 / 按规则无需计入
  ├─ 永久性格式错误 → 死信消息获确认，保留可追踪审计记录
  └─ 暂时性故障 → 暂停受影响分区、退避重试、保持消费者正常轮询
每个分区只提交到已完成前缀之后的下一个待处理位置
```

例如，某分区先后取到 40、41、42。40 和 42 已落库，41 尚未确认。此时最多提交 **41**，不能跳到 43。待 41 也完成后才可提交 43。整批确认模式可以选择让整批重放，由下游去重。

- **Collector** 以 ClickHouse 确认写入为准。写成功、提交前宕机将导致重投，允许明细存在重复物理行。
- **Ranking** 以 Redis 脚本明确返回「成功、已处理或窗口已过」为准。Redis 超时不能直接当成功，重试时必须沿用 ID。
- **再均衡** 停止接收即将被收回分区的新任务，有限等待在途写入，只提交已经确认的进度。对超时部分允许下个实例重放。
- **坏消息** 只有死信写入确认后才允许推进原位点。死信本身也可能重复，按「消费组 + 原 Topic + 分区 + 位点」追踪。目标存储整体不可用时不能把全部合法消息转入死信。
- **积压保护** 为缓冲区设记录数与字节上限，批处理时间应留出 `max.poll.interval.ms` 的余量。监测最慢分区，不能只看全组均值。

<a id="storage"></a>

## 06　ClickHouse 如何存储与去重

### 6.1 先从最少的表开始

| 层 | 建议表 | 一行代表什么 | 使用场景 |
|---|---|---|---|
| ODS 原始明细 | `dw_ods.ods_video_view_event` | 一次被采集的事件，附带来源分区、位点和入库时间 | 可追溯事实、精确去重、补数、首版周期榜 |
| DWS 完整汇总 | `dw_dws.dws_video_view_1min` | 一分钟、一个视频、一个原始分类在某次修订下的有效次数 | 数据量变大后的周期榜加速 |
| DWS 按日汇总 | `dw_dws.dws_video_view_1day` | 每个自然日、每个视频、每个分类的全量分数 | 周榜、月榜加速，可后置 |
| ADS 排行结果 | `dw_ads.ads_video_rank` | 一张已计算榜单中的一个候选及其名次、版本 | 历史查询、恢复 Redis、对账 |

第一阶段用 ODS 直接计算周期榜，保存周期结束时的 ADS 结果即可。只有查询耗时和内存压力证明确有必要，才上 DWS。旧的图片表无法直接表达新事件的去重与版本语义。

### 6.2 采集服务写入顺序

1. 校验版本、事件类型和必要字段，拒绝把 `VIEW`、`BATCH_VIEW` 或 `count` 当作单条合法浏览。
2. 解析带偏移的时间，转为同一时间轴，保留原始 `event_id`。附带 Kafka Topic、分区和位点，便于定位重投。
3. 每批先用 **1000～5000 条、最多等待 1～3 秒** 做压测起点，另设字节上限，低流量允许小批。每实例并发从 2～3 开始，集群并发需结合分区数调整。若用单次 poll 整批处理，记得同时核对 `max.poll.records`、拉取字节限制与实际批量。
4. 首版使用同步批量 INSERT。若采用异步插入，应等待刷入结果，例如 `async_insert=1` 配合 `wait_for_async_insert=1`。若另有副本安全要求，单独设计副本及写入确认策略。
5. 写入确认后再推进 Kafka 位点。超时或不确定结果允许重试，按事件 ID 核算。写入成功但提交失败时保留原始来源信息。

依据见 [ClickHouse 批量写入](https://clickhouse.com/docs/optimize/bulk-inserts)、[异步写入确认](https://clickhouse.com/docs/optimize/asynchronous-inserts) 和 [Spring Kafka 手动确认](https://docs.spring.io/spring-kafka/reference/kafka/receiving-messages/message-listener-container.html)。

### 6.3 明细表示例

以下 DDL 和文末的样例数据配套使用。生产环境应另行评审分片、副本、权限、备份和保留周期。示例在独立测试库执行，不能直接覆盖旧表。

```sql
CREATE DATABASE IF NOT EXISTS dw_ods;

CREATE TABLE dw_ods.ods_video_view_event
(
    event_id        UUID,
    event_version   UInt16 DEFAULT 1,
    video_id        String,
    category        LowCardinality(String),
    event_time      DateTime64(3, 'Asia/Shanghai'),
    received_time   DateTime64(3, 'Asia/Shanghai'),
    ingested_at     DateTime64(3, 'Asia/Shanghai') DEFAULT now64(3, 'Asia/Shanghai'),
    user_id         String DEFAULT '',
    session_id      String DEFAULT '',
    device_type     LowCardinality(String) DEFAULT '',
    source          LowCardinality(String) DEFAULT '',
    kafka_topic     LowCardinality(String) DEFAULT 'video-view-events.v1',
    kafka_partition UInt32,
    kafka_offset    UInt64
)
ENGINE = MergeTree
PARTITION BY toYYYYMM(event_time)
ORDER BY (toDate(event_time), category, video_id, event_time, event_id);
```

- 一张表只收 `video_view`。原始层只写经过校验的单一分类，每次浏览只占一个分类，查询总榜时取消分类过滤。禁止为同一浏览再追加一行 `all`。
- 同一 `eventId` 可能因为消费重放占用多行。`ORDER BY` 用于排序和查询组织，不能当作唯一约束。`(topic, partition, offset)` 能追踪 Kafka 记录，无法识别浏览器重发到不同位点的同一事件。
- 在「同一 ID 的时间、视频和分类恒定」的约束下，用 `uniqExact(event_id)` 得到每组的精确浏览数。字段冲突要先隔离核实，多个组内分别去重不能修复跨组冲突。
- `uniqExact` 的内存随不同 ID 数增加。若月榜频繁扫描明细导致资源紧张，先改为分段汇总，再考虑更复杂的流处理。参见 [MergeTree](https://clickhouse.com/docs/engines/table-engines/mergetree-family/mergetree) 和 [uniqExact](https://clickhouse.com/docs/sql-reference/aggregate-functions/reference/uniqexact)。

### 6.4 可选的分钟汇总

下面计算跨年样例中已经结束的分钟。实际执行时由任务绑定起止时间，开始、结束都取分钟边界。

```sql
SELECT
    toStartOfMinute(event_time) AS minute_start,
    category,
    video_id,
    uniqExact(event_id) AS view_count
FROM dw_ods.ods_video_view_event
WHERE event_time >= toDateTime64('2026-12-31 23:56:00', 3, 'Asia/Shanghai')
  AND event_time <  toDateTime64('2027-01-01 00:01:00', 3, 'Asia/Shanghai')
GROUP BY minute_start, category, video_id
ORDER BY minute_start, category, video_id;
```

**重算采用整段替换语义。** 例如每分钟回算刚结束的 10 分钟。对每个重算分钟先写完整候选集合，附 `revision`。核对成功后写一条完成记录，包含该分钟、版本、行数和校验值。读取时只选该分钟最新已完成版本，不能把旧版与新版相加。确实为零的分钟也要有完成记录。未完成的版本清理前不可见。

- 采用分钟级完成记录时，要用 `(minute_start, revision)` 选取该分钟全部明细，不能对每个视频独立选最大版本，否则新版本删掉的旧行可能复活。
- 当天和跨天补数按事件时间标记受影响的分钟。超出滚动回算范围的迟到数据进入待修正队列，或按新入库记录识别受影响分区，再依次更新分钟、自然日及相关榜单。
- 初期不直接用增量物化视图做 `count()`。它按新增块触发，重复追加的记录可能再次贡献分数。采用物化视图前需验证去重状态合并、历史回填和修订方案。参见 [ClickHouse 增量物化视图](https://clickhouse.com/docs/materialized-view/incremental-materialized-view)。

<a id="realtime"></a>

## 07　实时榜怎样覆盖最近 5 分钟

### 7.1 把两种时间口径分清楚

设本次快照截止时间 `T = 2027-01-01 00:01:15`，全部采用上海时间。以下两种策略均只统计已经收到并处理、通过校验的浏览。

| 方案 | 统计范围 | 扫描的桶数 | 适用情况 |
|---|---|---:|---|
| 沿用分钟桶 | `[2026-12-31 23:57:00, 2027-01-01 00:01:15)` | 5 | 兼容现有「当前分钟 + 前四分钟」，窗口长度为 240 至不足 300 秒 |
| 严格 300 秒 | `[2026-12-31 23:56:15, 2027-01-01 00:01:15)` | 60 | 以 5 秒为边界生成快照，精确覆盖该边界之前 300 秒 |

```text
23:56:15       23:57:00      23:58       23:59       00:00       00:01:15
    |---------------|------------|-----------|-----------|-----------|
    |<------------------- 严格 300 秒，60 个已结束的 5 秒桶 ----------->|
                    |<---------- 当前分钟与前四个自然分钟 ------------->|
         ↑
      23:56:40 的浏览只会出现在严格窗口
```

- **分钟桶** 用 `floor(epochSeconds / 60)` 确定桶号。取执行合并时的当前桶及之前四桶。合并时当前桶仍在写入，以这次合并实际观察到的状态为准。前端文案宜说明「近 5 个自然分钟」。
- **严格窗口** 取 `T = floor(nowSeconds / 5) × 5`，以 `floor(eventTimeSeconds / 5)` 定位桶。合并桶号 `T/5 - 60` 至 `T/5 - 1`，共 60 个。发生在 `T` 的浏览在下一次快照出现。
- **精确的含义** 是窗口边界精确。每 5 秒发布一次不等于每个请求都计算到当前毫秒。迟到和消费积压会影响完整性，页面可通过 `asOf` 展示统计截止时间。

### 7.2 写入阶段

以下使用独立 Redis 实例或单主分片作为基线。`g1` 表示当前实时计算代次。重建时使用另一代，详见 [故障恢复](#recovery)。示例键用上海时间字符串方便核对，实际也可统一用 Unix 时间桶号。

```text
消费一条已校验的 video_view
  1. 事件在未来 → 等到可计入时处理，或按校验策略隔离
  2. 已经不可能进入当前窗口 → 记录 expired，排行组可确认
  3. 从 eventTime 计算桶，分类集合为去重后的 {all, category}
  4. 一次短 Lua 调用完成下列工作
       校验键类型、事件参数、有效期和待写入的计数值
       若 seen:g1:eventId 已存在，返回 duplicate
       对每个目标桶执行 ZINCRBY，成员用 videoId，分值加 1
       为桶设置绝对过期时间，保留到桶结束后 10 分钟
       写入 seen 标记，至少覆盖该事件仍可参与合并的整个时间段
       返回 applied
  5. 根据确定结果确认排行组进度
```

实现中先检查事件是否仍在有效窗口，再看去重键。超出窗口的旧消息即使去重键已经过期，也不会重新计入当前榜。短窗口的去重期限不能直接复用于日、周、月的历史去重。

Redis 脚本执行时可阻止其他命令插入，但脚本运行时报错不能依赖自动回滚。脚本应短小，在写入前检查参数和类型，监测内存与淘汰。发生部分写入疑虑时标记该代不可信并重建。参见 [Redis Lua 脚本](https://redis.io/docs/latest/develop/programmability/eval-intro/)。

### 7.3 发布阶段

每个分类每 5 秒执行一次合并。合并源必须保留全部候选，不能提前截断每个桶的 Top N。下面是一个分钟桶总榜示例，供隔离 Redis 验证，生产发布还需执行 [版本检查](#publish)。

```redis
ZUNIONSTORE video:rank:v2:tmp:all:run42 5 video:rank:v2:g1:bucket:all:202612312357 video:rank:v2:g1:bucket:all:202612312358 video:rank:v2:g1:bucket:all:202612312359 video:rank:v2:g1:bucket:all:202701010000 video:rank:v2:g1:bucket:all:202701010001 AGGREGATE SUM
EXPIRE video:rank:v2:tmp:all:run42 60
ZRANGE video:rank:v2:tmp:all:run42 0 9 REV WITHSCORES
```

`ZUNIONSTORE` 会把同一成员的分数合并。若结果超过 1000 个，合并完成后才移除最低的多余项。即使没有新事件，也要继续推进窗口，让旧浏览自然退出。最后一个成员退出后，必须发布可信的空榜状态。

**成本与限制。** 合并开销取决于输入成员总数和不同视频数。时间桶越细，需访问的键越多。大型合并会占用 Redis 执行时间，影响同实例的在线请求。先观测耗时与慢查询，必要时隔离排行实例、错开分类任务或分片后进行二次聚合。参见 [ZUNIONSTORE 的操作复杂度](https://redis.io/docs/latest/commands/zunionstore/)。

<a id="periods"></a>

## 08　日榜、周榜、月榜与历史榜

### 8.1 统一一套查询规则

定时任务先一次性确定 `periodStart`、`periodEnd` 和本次逻辑截止时间 `asOf`。实际查询上界取 `min(asOf, periodEnd)`，所有分片、分类和重试使用同一组边界。周期起止由上海时区的日历计算，不能用「现在往前减 24 小时、7 天或 30 天」替代。

| 榜单 | 起点 | 不含的终点 | 周期键示例 |
|---|---|---|---|
| 日榜 | 当天 00:00 | 次日 00:00 | `20270101` |
| 周榜 | ISO 周一 00:00 | 下周一 00:00 | `2026-W53` |
| 月榜 | 当月 1 日 00:00 | 下月 1 日 00:00 | `202701` |

例如 `2027-01-01` 属于 **2026 年第 53 个 ISO 周**。Java 端用 `WeekFields.ISO.weekBasedYear()` 与 `weekOfWeekBasedYear()` 配对，不能用公历年拼接 ISO 周号。

下面的 SQL 直接从 ODS 生成样例周榜。将下界换成 `2027-01-01 00:00:00`，即可计算该样例的当日榜和当月榜。生产中用类型化参数绑定时间与分类。

```sql
SELECT
    video_id,
    uniqExact(event_id) AS view_count
FROM dw_ods.ods_video_view_event
WHERE event_time >= toDateTime64('2026-12-28 00:00:00', 3, 'Asia/Shanghai')
  AND event_time <  toDateTime64('2027-01-01 00:01:15', 3, 'Asia/Shanghai')
GROUP BY video_id
ORDER BY view_count DESC, video_id DESC
LIMIT 1000;
```

- 分类榜在 `GROUP BY` 之前增加相应条件，例如 `AND category = 'movie'`。总榜省略该条件，避免只统计分类缺失的数据。
- 若改用 DWS，按分段汇总 `sum(view_count)`，只能读取已完成的最新版本。当天正在生成的分钟从 ODS 补齐。
- **不能把每天的 Top 100 直接相加。** 假设视频 A 每天 90 次，周一 B 有 100 次，周二 C 有 100 次，其余为 0。两天的 Top 1 分别是 B、C，合计第一却是 A 的 180 次。丢掉非上榜视频后，无法还原正确的长周期榜。

### 8.2 数据增大时怎么减少扫描

用一个固定的时间切点把各数据层拼起来。例如周三 10:35:20 生成周榜，周一、周二日汇总已完成，今天的分钟汇总只完整到 10:30:00。

```text
[周一 00:00, 周三 00:00)      → 已完成的每日全量分数
[周三 00:00, 周三 10:30)      → 已完成的每分钟全量分数
[周三 10:30, 周三 10:35:20)   → ODS 明细按 ID 去重
                               ↓
按 video_id 求和 → 全局排序 → 取 Top 1000
```

三段必须互不重叠且无缺口。中间缺少一个已完成分钟时，向前移动切点或用 ODS 覆盖缺口。不得同时使用某天的日汇总和完整当天的分钟汇总。相同 ID 的事件时间必须稳定，否则同一事件可能在不同段分别计入。

### 8.3 新鲜度、迟到与封榜

**先判断输入是否可信，再发布。** 每次周期任务可记录开始时各 Kafka 分区的末端位点，检查 Collector 已确认写入的位置是否覆盖目标。末端位点与消费提交位点都按「下一条位置」比较。已写入但仍未出现在查询副本的数据，也必须纳入可见性检查。

- 没有消费积压不代表所有事件都已发生或到达。位点用于判断采集进度，`eventTime` 决定归属，`asOf` 指明统计截止。若需可重复核算，还应保存分区截止位点并按其过滤输入，防止重跑时纳入后到记录。
- 临时落后时可等待一个受限时长，再继续展示同一周期的可信旧榜并标记 `stale`。若是新周期且尚无可信结果，返回「生成中」，不得把昨日榜改名为今日榜。
- 每日、每周及每月结束后生成初版历史结果。建议结束后 10 分钟、1 小时和 24 小时各校准一次，前提是采集进度已覆盖待算范围。24 小时后标记稳定，后续长时间故障或人工纠错仍可发新版本。
- 例如一条 23:59:58 的事件在次日才入库，按事件时间修正昨日及其所在周、月。周期可能已结束，也可能仍在进行。若分钟桶仍有效，也能进入实时榜。
- 对结果做最小审计。记录 `rank_type`、`period_start/end`、`category`、`as_of`、`revision`、`calculated_at`、`status`、`row_count` 与来源进度。候选明细带 `rank_position`、`video_id`、`view_count`。只有通过校验并完成的版本才能成为历史查询或恢复依据。

<a id="publish"></a>

## 09　Redis 键、有效期与安全换榜

### 9.1 隔离新旧数据

沿用现有 `video:rank` 前缀，增加 `v2` 隔离重构结果。旧版实时桶形如 `video:rank:realtime:all:<分钟号>`，旧定时清理会扫描该前缀。新版本使用不同前缀，可以并行对账，并避免新旧任务互相覆盖。

| 内容 | 代表性 Key | 类型 | 保留策略建议 |
|---|---|---|---|
| 分钟桶 | `video:rank:v2:g1:bucket:movie:202701010001` | ZSet | 桶结束后 10 分钟到期 |
| 实时去重 | `video:rank:v2:g1:seen:<eventId>` | String | 覆盖对应桶的有效期，按事件时间设绝对截止 |
| 实时结果 | `video:rank:v2:realtime:all` | ZSet | 每次发布续期 60 秒 |
| 今日电影榜 | `video:rank:v2:daily:movie:20270101` | ZSet | 周期结束后 7 天 |
| 本周总榜 | `video:rank:v2:weekly:all:2026-W53` | ZSet | 周期结束后 90 天 |
| 本月剧集榜 | `video:rank:v2:monthly:drama:202701` | ZSet | 周期结束后 180 天 |
| 快照信息 | `<正式榜键>:meta` | Hash | 与正式结果协调过期，记录版本、条数、状态和时间 |
| 临时结果 | `<正式榜键>:tmp:<runId>` | ZSet | 任务失败后自动清理，TTL 需大于正常构建时间 |
| 视频详情缓存，可选 | `video:detail:<videoId>` | String | 例如 30 分钟，审核或上下架时主动失效 |

每个 ZSet 的 `member = videoId`，`score = viewCount`。同一张榜使用相同的 ID 编码和排序规则。当前代码的历史周、月键分别保留 180、540 天，表中的 90、180 天是有 ClickHouse 历史回填后的建议值。历史回填未验收前保留原期限，不更改存量数据。

### 9.2 防止读到半张榜

直接删除旧榜再逐条重写，会让读请求看到短暂的空榜或残缺结果。建议把计算和发布拆开，所有可能耗时的操作放在正式替换之前。

1. **领取任务。** 对 `榜单类型 + 周期 + 分类` 分配单调递增的发布序号。先确定截止时间和输入版本。首版可只运行一个调度实例，多副本时使用带租约的任务协调器和可校验的序号。
2. **生成临时结果。** 在唯一临时键上用 `ZADD` 写入绝对分数，或用 `ZUNIONSTORE` 合并短期桶。为临时键设置清理期限，避免失败后残留。
3. **校验。** 检查所有分区、查询状态、候选数量、分数范围与样本。结果为零时要区分「确实没有浏览」和「条件错误、任务超时、数据未到」。
4. **一次短脚本发布。** 校验任务仍有发布资格，拒绝过期代次、较旧截止时间或同一截止时间下的旧版本。非空时执行 `RENAME` 替换正式键，设置正式 TTL，写入一致的元信息。可信空榜删除旧结果、写 `status=empty, rowCount=0`。计算失败不发布。
5. **一致读取。** 可用短脚本同时获取 `meta` 和 Top N，或前后读版本，若变化就重试。对需要分页补位的请求也要核对版本。

```text
发布前                       发布判定                      对外结果
旧版 v7 + 临时 v8 完整   →   校验通过、序号有效       →    v8
旧版 v8 + 慢任务 v7      →   旧序号，丢弃临时结果     →    v8
旧版 v8 + v9 查询超时    →   记录失败，保留旧值       →    v8，可标 stale
旧版 v8 + v10 确实为空   →   删除旧榜，发布空状态     →    empty v10
```

首次写入空 ZSet 不会产生可重命名的键。`RENAME` 会继承临时键的过期时间，所以发布脚本必须设置正式有效期。过期的任务即使在锁失效后恢复，也不得提交。发布序号或调度代次需要独立于短期快照存活，避免临时结果过期后旧任务复活。参见 [RENAME](https://redis.io/docs/latest/commands/rename/) 和 [EXPIRE](https://redis.io/docs/latest/commands/expire/)。

### 9.3 Redis Cluster 的约束

上面的键示例按单实例设计。Cluster 下，多键脚本、集合合并和重命名需要同槽。可将同一排行分片的去重键、总榜桶、分类桶、临时键和元信息放在同一哈希标签下，如 `{rank-03}`。如果所有键都使用单一标签，写负载会集中到一个分片。

扩容时可先按 `videoId` 稳定分片，让一个视频的全部得分落在同一片，各片独立合并，再由应用层比较每片的候选并发布最终快照。只有视频不跨片、同分规则一致时，合并各片 Top K 才能得到全局 Top K。如果把同一爆款视频打散到多个分片，必须先汇总该视频的所有分片分数，再截断。参见 [Redis Cluster 多键规则](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/)。

<a id="query"></a>

## 10　业务查询与接口兼容

```text
GET 排行榜
  → 校验 top、category、周期，确定正式榜键
  → Redis 同版本读取元信息和一页候选 ID、分数
  → MongoDB 按 ID 集合和公开条件批量读取
  → 按 Redis 原始顺序组装，跳过不可见条目，必要时继续补位
  → 返回连续名次、浏览量、视频详情和数据截止时间
```

### 10.1 保留现有 URL

下表路径都以 `/api/videos/rank` 开头。`category` 可取 `all/movie/drama/variety`，`top` 默认 10。建议拒绝非法分类、无效周期与超范围的 `top`，避免意外返回总榜或超大结果。

| GET 子路径 | 参数示例 | 返回内容 |
|---|---|---|
| `/realtime` | `?category=movie&top=10` | 最新实时快照 |
| `/daily` | `?category=all&top=10` | 当前自然日 |
| `/weekly` | `?category=drama&top=10` | 当前 ISO 周 |
| `/monthly` | `?category=variety&top=10` | 当前自然月 |
| `/weekly/history` | `?week=2026-W53&category=all&top=10` | 指定 ISO 周，检查该周年份是否真的有第 53 周 |
| `/monthly/history` | `?month=202612&category=all&top=10` | 指定自然月 |
| `/all` | `?category=all&top=10` | 一次返回四张榜，各自带时间信息 |

### 10.2 示例响应

以下表示样例周榜选取首名，`total` 延续当前接口的「实际返回条数」。现有字段保持兼容，新字段可逐步接入。`asOf` 是计算截止，`generatedAt` 是完成时间，两者都不等同于完整性保证。

```json
{
  "success": true,
  "type": "weekly",
  "title": "本周热榜",
  "period": "2026-W53",
  "asOf": "2027-01-01T00:01:15+08:00",
  "generatedAt": "2027-01-01T00:01:17+08:00",
  "stale": false,
  "total": 1,
  "data": [
    {
      "rank": 1,
      "videoId": "v01",
      "viewCount": 3,
      "title": "示例电影",
      "category": "movie",
      "imageUrl": "/images/v01.jpg"
    }
  ]
}
```

- **排序与权限。** `ZRANGE key 0 9 REV WITHSCORES` 返回 Top 10，同分依照成员逆字节序。MongoDB 批量过滤 `auditStatus=approved` 且 `publishStatus=published`，按 ID 建索引后再按 Redis 顺序输出。查询失败或已下架不能把裸视频 ID 作为占位项返回。参见 [Redis ZRANGE 排序规则](https://redis.io/docs/latest/commands/zrange/)。
- **补位。** 先取略多的候选，例如请求 10 条时读 20 条。若过滤后不足，按同一版本继续取，直至够数或达到候选上限。最终名次从 1 开始连续编号。历史榜沿用历史分数，展示内容仍遵守当前可见性。
- **空榜与失败。** 已确认当前周期没有有效浏览时，返回 `success=true, data=[], total=0`。同周期旧榜可用时标记 `stale=true`。没有可信快照且无法恢复时返回可识别的暂不可用状态，例如 HTTP 503，并给出 `retryAfterSeconds`。前端分别显示暂无数据、延迟更新和加载失败。
- **历史未命中。** 合并同一周期的并发回填请求，只读取 ADS 最新完成版本。由排行服务负责回填，业务服务可发起内部请求并限定等待时间。禁止每次缓存未命中都同步扫描几个月的 ODS。
- **聚合接口。** `/all` 保留 `realtime/daily/weekly/monthly` 数组，可另加对应的 `meta`。四榜更新时间不同，不强求跨榜全局原子切换。合并四份 ID 后，可共用一次批量详情查询。
- **前端刷新。** 当前 `HotRankPanel.tsx` 在切换标签或分类时拉取。若产品希望用户停留时排名自动变化，实时标签可见时每 5～10 秒拉取，离开标签就停止，取消过期请求。后端刷新本身不会更新已打开的页面。

<a id="recovery"></a>

## 11　故障处理、数据校准与重建

### 11.1 故障矩阵

| 故障 | 仍可用的能力 | 处理与恢复条件 |
|---|---|---|
| Kafka 无法确认发送 | 视频浏览与已有榜单查询 | 对未确认事件返回可重试状态，客户端保留 ID。若要求更强的入口可靠性，评估持久化发件箱及其额外写入成本 |
| Collector 或 ClickHouse 故障 | Kafka 可继续接收，排行组仍能更新实时榜 | 暂停失败批次，保留周期旧榜并标迟到。恢复后按分区追赶并补算受影响日期 |
| 实时排行消费者故障 | Collector 继续落库，资源隔离时周期任务仍可工作 | 监控消费进度和快照年龄。重启后略过已经退出窗口的事件，追平再发布 |
| Redis 不可用 | 业务服务仍可向 Kafka 发送，Collector 仍可写入 | 读请求限流降级。恢复时检查每类状态是否完整，缺少去重键或桶时重建实时代次 |
| MongoDB 不可用 | 已产生的事件仍可由两个消费组处理 | 不能确认可见性的内容暂停展示。若入口依赖数据库校验分类，明确是否可用可信分类快照，否则返回可重试 |
| 同一任务启动两次 | 已发布榜单可读 | 每次构建独立临时键，按截止时间和发布序号拒绝旧任务 |
| 消息格式变更或 ID 冲突 | 其他合法事件可继续 | 隔离原始来源，确认死信已保存后再推进位点。修复后定向重放并审计 |
| Kafka 保留期耗尽 | 已持久化的 ClickHouse 数据可用 | 检查缺失位点区间。未落库且已从 Kafka 删除的浏览，若无额外备份，无法从排行榜推回明细，必须标记缺口 |

### 11.2 Redis 数据丢失后的操作顺序

**不要直接从正在使用的消费组重置位点，也不要把全量结果加到残留榜单上。** 实时榜和周期榜分别恢复。

1. **确认故障范围。** 记录当前发布版本、两组各分区进度、Kafka 最早可读位置、ClickHouse 最后可信范围。冻结受影响的发布任务，保留正常读路径和错误标志。
2. **建立新代。** 创建 `g2` 的独立时间桶、去重键与重建消费组。用 Kafka 接收时间或可信的分区起始位点向前留足窗口与时钟偏差余量。定位记录时要确认 Broker 的记录时间语义，实际归桶仍按消息内 `eventTime`。
3. **一条路径追赶新事件。** 重建组从选定的各分区起点连续读到实时尾部，期间继续消费新事件。只写 `g2`，同代使用同一套去重。旧组仍可维护 `g1`，两个组不能同时对同一代裸加分。
4. **验证与切换。** 记录一组目标末端位点，待各分区都覆盖该位置且实时延迟达标，核对总榜、分类榜、重复率和固定窗口样本。用代次检查阻止旧发布者覆盖，新代接管后由新组继续消费，旧组停止。旧键自然过期，正式接管的组名与位点纳入运维记录。
5. **周期榜恢复。** 用 ODS 或完整汇总重新计算当前日、周、月。已封存的历史优先读 ADS，按最新完成版本写绝对分数。重新核对 TTL、空榜标志和快照年龄。
6. **恢复演练。** 记录从发现、开始重建到切换的耗时。若无法覆盖整个窗口，明确返回部分数据或暂不可用。可以等待一个完整健康窗口再恢复实时展示。

若必须组合 ClickHouse 快照和 Kafka 增量，先保存每个分区的切点 `H[p]`。快照只含位点小于 `H[p]` 的记录，Kafka 从 `H[p]` 继续。**跨切点的同 ID 重试仍会重复**，所以实时重建还必须为快照内处于窗口中的事件恢复去重标记。若只有总分且无法恢复这些 ID，优先从单一完整来源重建。

### 11.3 如何对账

选固定 `[start,end)`、分类、相同数据截止与相同可见性规则。用 ODS 精确去重结果比对 Redis 的视频 ID、顺序和分数，不能拿不断移动的最近 5 分钟直接与几秒前的榜相比。

- 总榜包含未知分类时，`总榜 PV = 三类有效 PV 之和 + 仅总榜 PV`。用未截断的数据检查这一关系。
- Top 1000 的分数和只覆盖候选，不能把它当作全站 PV。
- 每次差异先区分消费进度、时间边界、重复计入、分类冲突和下架过滤，再决定是否触发重建。自动修复使用新版本整榜发布，保留修复原因和原版本，避免反复加减造成漂移。

<a id="ops"></a>

## 12　监控、告警和容量测算

### 12.1 Grafana 应回答哪些问题

| 观察点 | 建议指标或信号 | 优先排查 |
|---|---|---|
| 入口有没有接到浏览 | `video_view_events_received_total`、`video_view_produce_total{result}`、发送延迟 | 前端上报、协议版本、Kafka 确认超时 |
| 消息卡在哪里 | 两组分区 Lag、最老未处理记录年龄、重平衡次数、剩余保留空间 | 热分区、单批处理过慢、Broker 磁盘 |
| 明细有没有落库 | `clickhouse_insert_duration_seconds`、批量行数、失败数、活跃数据片段数和磁盘余量 | 小批次过多、合并压力、超时 |
| 热榜有没有刷新 | `video_rank_last_success_timestamp_seconds`、`video_rank_as_of_timestamp_seconds`、`video_rank_publish_total{result}` | 定时任务、锁竞争、写入异常、旧版本被拒 |
| 计数是否可信 | `video_rank_events_total{result}`、死信量、对账差异、未知分类比例 | 重复投递、事件时间、消息格式、错误过滤 |
| 查询是否稳定 | 读榜 P95/P99、MongoDB 批查次数、过滤后缺项数、历史回填并发 | N+1 查询、大量下架、缓存击穿 |
| 基础设施是否够用 | Redis 内存、淘汰、慢命令，JVM 堆、GC 和线程池，ClickHouse 读行数和峰值内存 | 合并阻塞、精确去重压力、批次与并发 |

项目的服务概览和 Spring Boot 看板可以继续使用。新增两个独立的 Spring Boot 抓取目标，为各实例区分 `job`、`application`、`namespace`、`instance`。Kafka Lag 和 ClickHouse 数据库指标需另行接入，新增业务指标也需要服务实现。服务探针正常和榜单及时更新要分开检查。

建议仅使用可枚举的 `rank_type`、`category`、`result`、`group` 等低基数维度，禁止将 `eventId`、`videoId`、`userId`、完整错误消息放进指标标签。日志保留事件 ID 和来源位点用于追踪，避免打印完整埋点或凭据。

### 12.2 首轮告警建议

以下数值用作压测后的调参起点。拉取间隔若仍为 15 秒，Prometheus 对 5 秒任务的观测会有采样延迟。

| 条件 | 建议动作 |
|---|---|
| 实时榜连续 30 秒未成功发布 | 查看排行组 Lag、Redis 耗时与任务锁。超过 60 秒检查是否已过期 |
| 日、周、月榜分别超过 3、15、30 分钟未刷新 | 区分查询失败、采集落后和旧任务覆盖保护 |
| 任一组积压持续增加，预估追平时间逼近剩余保留时间 | 立即检查限流、并发、分区热点和存储容量 |
| 活跃榜或去重数据发生 Redis 淘汰 | 认为当前计分可能不完整，检查内存并评估整代重建 |
| 失败、死信、冲突 ID 或对账差异连续出现 | 按版本和分区定位，确定是否暂停发布 |

假设所有排行实例都暴露同一组指标，可按榜单类型和分类查看最后成功发布距今多少秒。

```promql
time() - max by (rank_type, category) (
  video_rank_last_success_timestamp_seconds
)
```

还要为指标本身消失、实例全部离线配置告警。对于无浏览的分类，定时发布可信空榜也应更新成功时间。不能用「距最近一次浏览多久」判断调度是否停摆。

### 12.3 一个可替换的容量算例

假设平均每秒 100 次浏览，峰值 1000 次，每条 Kafka 载荷平均 500 字节，保留 7 天。下表只用于说明计算方法，不代表本项目实际流量。

| 资源 | 估算方法 | 算例 |
|---|---|---|
| 每日逻辑事件数 | 平均每秒事件 × 86400 | 864 万条 |
| 每日原始载荷 | 每日条数 × 500 B | 4.32 GB |
| Kafka 7 天原始载荷 | 4.32 GB × 7 | 30.24 GB，3 副本合计约 90.72 GB |
| 峰值实时计分 | 峰值事件 × 每事件最多两个分类维度 | 约 2000 次 ZSet 加分/秒，另有去重和过期操作 |
| 去重键数量 | 峰值持续 10 分钟 × 1000 次/秒 | 约 60 万个，桶边界、过期余量与双代重建会增加数量 |
| 合并任务 | 4 个分类，每 5 秒一次 | 平均每秒 0.8 次合并，峰值取决于是否错开调度 |

Kafka 还受压缩、记录头、索引、日志段及额外空间影响。ClickHouse 需要根据真实列压缩率、保留天数、副本和后台合并测算。Redis 以实测单键内存和每桶不同视频数估算，预留临时榜、重建双代和持久化开销。高频重复观看同一视频与每次观看不同视频，两者的桶大小可能相差很大。

**积压恢复公式。** 当持续处理能力大于新流入速度时，预估追平秒数为 `积压条数 ÷ (处理条数/秒 − 新增条数/秒)`。例如积压 180 万条，恢复后每秒处理 2500 条，持续流入 1000 条，每秒净消化 1500 条，约 20 分钟追平。若净消化速度不为正，单纯等待无法追平。

<a id="rollout"></a>

## 13　分阶段实施与回滚

### 13.1 准备环境

- 本地现有 Compose 可提供 MongoDB、Redis、Kafka 及其依赖、Prometheus 和 Grafana。ClickHouse、Collector、Ranking 及新的抓取任务需要另行编排。Jenkins 当前的 `prod-lite` 也没有开启这条完整链路。
- 用独立配置启用新版采集。业务服务只获得所需的 Topic 生产权限和榜单读权限。Collector 读取对应组、写 ODS。Ranking 读取对应组与明细，写汇总、历史及排行键。按实际职责分配死信与回放权限。
- 各环境分隔 Topic、消费组、表和 Redis 键。密钥通过部署环境注入。数据库和消息端口仅在受控网络使用，未授权用户不能直接写入浏览流或排行榜。
- 建议新增独立开关控制「生产规范事件」「维护旧榜」「读取新版榜」。共享一个 `feature.redis.enabled` 开关无法分别控制旧写入与新查询，迁移时应拆开。

### 13.2 推荐实施顺序

| 阶段 | 动作 | 进入下一阶段前要满足 |
|---|---|---|
| P0-1 定口径 | 冻结事件 ID、时间、分类、可见性和重试协议，建立样例 | 同一事件的重试内容一致，跨年用例通过 |
| P0-2 单一入口 | 前端生成 ID，业务服务发布新版 Topic，清除旧的嵌套发消息路径 | 新流每次逻辑浏览只走一条生产路径，失败不报成功 |
| P0-3 明细采集 | 部署 Collector、ODS 和死信处理 | 收到确认的样例可追溯，写入后宕机重投不增加逻辑 PV |
| P0-4 实时榜 | 部署独立排行组、时间桶、去重和合并任务，只写 `v2` | 旧榜仍服务用户，按相同口径核对新榜、空榜和窗口退出 |
| P0-5 周期榜 | 从 ODS 重算，发布日周月榜，封存 ADS | 跨天、跨周、跨月、迟到与重复用例通过，历史缺口有明确说明 |
| P0-6 联调与切流 | 添加核心新鲜度与积压告警，小范围切换读路径 | 压测达标，双版本可对账，能够回退和重建 |
| P1 优化 | 接入完整看板、DWS、批量详情缓存和限流 | 能证明优化后与 ODS 基准结果一致 |
| P2 扩展 | 按实际需求评估播放时长、用户画像、推荐或 Flink | 新需求有独立口径，不改变已发布榜的历史含义 |

### 13.3 切换时最容易漏掉的历史问题

假设 1 月 15 日才开始采集新事件，当月新表仅有 15 日以后的明细。直接切月榜会把前 14 天的浏览量丢掉。

| 可用历史 | 建议 |
|---|---|
| 有完整且可去重的原始事件 | 回填到明确切点，在切点之后接续新流，按分区和事件 ID 验证无缺口、无重叠 |
| 只有可信的全量旧周期分数 | 在精确切点冻结每视频的全量基线，并确认新流只追加切点后的增量。标记历史来源，禁止当前旧榜与新榜反复相加 |
| 只有 Top N、缺少事件 ID 或无法隔离切点 | 旧榜服务到当前周期结束，下一完整周期再切换。也可明确展示「自某日开始统计」的部分周期，不冒充完整榜单 |

切流顺序建议为 **实时榜 → 日榜 → 周榜 → 月榜 → 历史榜**。控制器按榜型和周期选择读源。保留旧榜写入的短期观察期内，旧路径只写旧键，新路径只写新键，并且只有一个规范 Kafka 生产入口。对比时需排除分钟桶与严格窗口口径差异、旧数据双计问题以及先后读取的时间差。

**回滚条件与动作。** 若出现持续漏计、权限过滤失效或严重查询超时，先切回仍健康且数据持续更新的对应旧榜。保持新事件收集，暂停有误的发布，修复后以独立版本重算并重新对账。若旧榜已停止更新，不直接回切到旧键，改用最近可信快照或返回暂不可用。历史数据验收和回滚演练结束后，再停掉旧写入及旧清理任务。

<a id="examples"></a>

## 14　用同一组数据复核四张榜

**场景。** 上海时间 `2027-01-01 00:01:15` 生成一次测试快照。假设所有样本已消费，历史无其他数据，`v01` 和 `v02` 都公开可见。这个固定时间用于验证统计口径，日周月在正式环境中的实际刷新时间可以不同。

| 事件 ID 尾号 | 视频 | 分类 | 发生时间 | 说明 |
|---|---|---|---|---|
| 001 | v01 | movie | 12 月 31 日 23:56:40 | 在严格窗口内，已退出五个分钟桶 |
| 002 | v02 | drama | 12 月 31 日 23:58:50 | 正常浏览 |
| 003 | v01 | movie | 12 月 31 日 23:59:58 | 次日 00:00:03 才收到，仍归入 12 月 |
| 003 | v01 | movie | 12 月 31 日 23:59:58 | 次日 00:00:07 重试，不重复加分 |
| 004 | v02 | drama | 1 月 1 日 00:00:02 | 新年第一天 |
| 005 | v01 | movie | 1 月 1 日 00:00:04 | 新年第一天 |

> 核对范围　建表、插入、分钟汇总、周榜与对比查询已用 ClickHouse Local 25.12.3.21 运行。Redis 分钟桶合并、同分排序和换名继承 TTL 已在隔离实例运行。下面的静态样例只验证计算规则，完整服务的投递、去重和故障恢复仍需按第 15 章联调。

### 14.1 预期结果

| 榜单 | v01 | v02 | 第一名及原因 |
|---|---:|---:|---|
| 实时榜，5 个分钟桶 | 2 | 2 | v02，同分按 ID 降序 |
| 实时榜，严格 300 秒 | 3 | 2 | v01，包含 001 |
| 今日榜，20270101 | 1 | 1 | v02，003 属于昨日 |
| 本周榜，2026-W53 | 3 | 2 | v01，元旦还在同一 ISO 周 |
| 本月榜，202701 | 1 | 1 | v02，12 月浏览不进入 1 月 |
| 历史月榜，202612 | 2 | 1 | v01，重试只算一次 |

### 14.2 ClickHouse 验证

在独立空白测试环境先执行 [第 6.3 节 DDL](#storage)，再插入以下模拟记录。两个 003 使用不同 Kafka 位点，模拟 HTTP 重试导致的两次发布。

```sql
INSERT INTO dw_ods.ods_video_view_event
    (event_id, video_id, category, event_time, received_time, kafka_partition, kafka_offset)
VALUES
    ('550e8400-e29b-41d4-a716-446655440001', 'v01', 'movie', '2026-12-31 23:56:40.000', '2026-12-31 23:56:41.000', 0, 40),
    ('550e8400-e29b-41d4-a716-446655440002', 'v02', 'drama', '2026-12-31 23:58:50.000', '2026-12-31 23:58:51.000', 1, 70),
    ('550e8400-e29b-41d4-a716-446655440003', 'v01', 'movie', '2026-12-31 23:59:58.000', '2027-01-01 00:00:03.000', 0, 41),
    ('550e8400-e29b-41d4-a716-446655440003', 'v01', 'movie', '2026-12-31 23:59:58.000', '2027-01-01 00:00:07.000', 0, 43),
    ('550e8400-e29b-41d4-a716-446655440004', 'v02', 'drama', '2027-01-01 00:00:02.000', '2027-01-01 00:00:02.500', 1, 71),
    ('550e8400-e29b-41d4-a716-446655440005', 'v01', 'movie', '2027-01-01 00:00:04.000', '2027-01-01 00:00:04.500', 0, 42);
```

以下查询把两种实时口径和三个自然周期放在同一行对比。再执行第 6.4 节的分钟汇总及第 8.1 节的周榜 SQL，可分别核对时间分组和总排名。

```sql
WITH
    toDateTime64('2027-01-01 00:01:15', 3, 'Asia/Shanghai') AS t,
    toDateTime64('2027-01-01 00:00:00', 3, 'Asia/Shanghai') AS midnight,
    toDateTime64('2026-12-28 00:00:00', 3, 'Asia/Shanghai') AS monday
SELECT
    video_id,
    count() AS raw_rows,
    uniqExactIf(event_id, event_time >= toStartOfMinute(t) - INTERVAL 4 MINUTE) AS five_buckets,
    uniqExactIf(event_id, event_time >= t - INTERVAL 300 SECOND) AS last_300s,
    uniqExactIf(event_id, event_time >= midnight) AS jan_1,
    uniqExactIf(event_id, event_time >= monday) AS iso_week,
    uniqExactIf(event_id, event_time >= toStartOfMonth(t)) AS jan_total
FROM dw_ods.ods_video_view_event
WHERE event_time < t
GROUP BY video_id
ORDER BY video_id;
```

预期输出如下。

```text
video_id  raw_rows  five_buckets  last_300s  jan_1  iso_week  jan_total
v01       4         2             3          1      3         1
v02       2         2             2          1      2         1
```

### 14.3 Redis 验证

下面只验证合榜与排序。在一次性空白 Redis 中写入已经按 ID 去重的 5 条浏览，执行一次即可。为复现历史窗口，这组离线示例省略了生产环境的时间校验、去重脚本和桶过期设置。不要向业务实例执行这些命令。

```redis
ZINCRBY video:rank:v2:g1:bucket:all:202612312356 1 v01
ZINCRBY video:rank:v2:g1:bucket:all:202612312358 1 v02
ZINCRBY video:rank:v2:g1:bucket:all:202612312359 1 v01
ZINCRBY video:rank:v2:g1:bucket:all:202701010000 1 v02
ZINCRBY video:rank:v2:g1:bucket:all:202701010000 1 v01
```

执行 [第 7.3 节的三条合并与读取命令](#realtime)，合并范围从 23:57 至次日 00:01。23:56 桶仍然存在，但不参与这次合并。预期返回 `v02 2`、`v01 2`。临时键只有 60 秒有效期。以下命令可在到期前单独验证重命名继承 TTL 的行为。

```redis
RENAME video:rank:v2:tmp:all:run42 video:rank:v2:realtime:all
TTL video:rank:v2:realtime:all
ZRANGE video:rank:v2:realtime:all 0 9 REV WITHSCORES
```

正式发布仍应使用版本检查与元信息更新，不能直接用这里的单次 `RENAME` 替代。

<a id="tests"></a>

## 15　上线验收清单

| 测试 | 输入或故障注入 | 通过标准 |
|---|---|---|
| 01 正常链路 | 一次电影详情访问 | 规范事件一条，两个组均能处理，电影与总榜各加 1，明细可追踪 |
| 02 上报重试 | 同一个 ID 投递三次，含不同 Kafka 位点 | 实时和周期得分各贡献 1，无重复放大 |
| 03 字段冲突 | 同 ID 改视频、分类或事件时间 | 冲突被隔离并报警，原有计分事实保持不变 |
| 04 空分类 | `null`、空串、未知值和 `all` | 每个合法 ID 只给总榜贡献 1，不生成非法键 |
| 05 窗口边界 | 恰好在 `T-300s`、`T` 及边界外 1 毫秒的事件 | 严格模式包含左端、排除右端。迟到但仍在范围内的记录下一次可见 |
| 06 静默窗口 | 停止所有新浏览超过一个完整窗口 | 最后一个有效事件退出后发布空榜，旧热门视频不再显示 |
| 07 跨年与跨月 | 运行第 14 章样例，包括午夜前发生、午夜后送达 | 得分和名次与预期表完全相同 |
| 08 采集进程中断 | ClickHouse 写入后、位点确认前终止 Collector | 重投不影响去重后的计分，分区进度最终追平 |
| 09 排行进程中断 | Redis 写入后、位点确认前终止 Ranking | 脚本识别重复，分类与总榜均不重复加分 |
| 10 存储故障 | 暂停 ClickHouse，继续发送浏览 | 实时榜继续更新，周期榜标记陈旧，恢复后补写并校准 |
| 11 换榜竞争 | 先启动的慢任务最后完成，新任务先发布 | 慢任务被拒绝，用户看不到残缺临时榜 |
| 12 空榜与查询失败 | 分别构造零条有效结果和查询超时 | 前者发布空状态，后者保留可信旧结果或返回不可用 |
| 13 下架与补位 | 第 1 名在 MongoDB 下架 | 不返回该 ID 或隐私内容，剩余公开候选按顺序补位 |
| 14 Redis 重建 | 在隔离环境模拟丢失桶与去重键，期间持续写入 | 新代追平，对账通过再切换，无双倍计分 |
| 15 回滚 | 分榜型切换新版读源后模拟异常 | 能回到可信旧榜或明确降级，不重复生产消息，不重置正常消费组 |
| 16 容量与延迟 | 分别模拟热门单视频和高基数视频，逐步提高流量 | 记录消费延迟、合并耗时、读榜 P99、资源峰值和追赶速度，确认满足约定目标 |

### 进入开发前需要确认的产品决策

1. **计分行为** 建议第一版保持详情浏览 PV。若业务要播放榜，先定义有效播放触发条件与独立事件。
2. **实时口径** 若保留当前分钟桶，文案应反映近似范围。若继续明确承诺「过去 5 分钟」，建议选 60 个 5 秒桶。
3. **时效和历史** 建议从实时 5 秒、日 1 分钟、周 5 分钟、月 10 分钟试运行，历史封榜后允许有审计的修订。
4. **旧周期切换** 无可靠完整历史时，采用分周期切换，保留旧榜到新周期开始。

建议先用同一个事件 ID 串起接口、两组消费、ClickHouse 明细和 Redis 实时榜。跑通重试、跨午夜和故障恢复后，再扩大到所有分类和周期。
