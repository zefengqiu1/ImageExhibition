# Video Exhibition

Video Exhibition 提供视频列表、详情、搜索、审核发布和排行榜。前端采用 React 和 TypeScript，后端用同一个 Spring Boot 工程构建 **API 与 Worker 两个独立进程**。用户访问 API，Worker 在后台消费浏览事件和计算排名。

**当前采用方案 A。** MongoDB 保存视频资料和上下架状态，Kafka 传递浏览事件，ClickHouse 保存明细并计算全部四种时间窗口的播放量，Redis 提供已发布的排行榜快照。打开榜单只需要访问 Redis 和 MongoDB。页面访问量增加时，ClickHouse 无需为每个读榜请求重新聚合。

[系统架构](#architecture) · [目录结构](#layout) · [视频与搜索](#catalog) · [事件采集](#events) · [热榜设计](#rankings) · [主要 API](#api)

[本地运行](#local) · [联调与测试](#verification) · [关键配置](#configuration) · [监控与排障](#monitoring) · [部署](#deployment) · [部署验证](#smoke) · [运行边界](#limits)

| 想了解的内容 | 对应文档 | 与当前代码的关系 |
|---|---|---|
| 事件明细、窗口重算与快照发布 | [方案 A](./README-PLAN-A.md) | 当前实现采用的主流程，具体参数与运行方式以本文和源码为准 |
| Kafka 与 MongoDB 的指标和排查方法 | [监控方案](./README-MONITORING.md) | 已有应用端指标，文中另列待接入的服务端监控 |
| 多 Worker、分片、复制延迟与故障切换 | [分布式消息一致性](./README-DISTRIBUTED-CONSISTENCY.md) | 扩容设计与演练清单。当前采集依赖单写入者 |
| 为什么没有用 Redis 增量计算实时榜 | [方案 B](./README-PLAN-B.md) | 备选设计，当前没有这条计分链路 |

<a id="architecture"></a>

## 系统架构

### 一张图看懂当前读写路径

```mermaid
flowchart TB
    UI["React 前端"] -->|"开发环境直连，部署后经 Nginx 转发 /api/"| API["Spring Boot API · 8081"]
    API -->|"列表、详情、管理、核验公开视频"| M[("MongoDB · videoData")]
    API -.->|"可选全文搜索及热词"| ES[("Elasticsearch")]
    M -.->|"可选 Change Stream 同步"| ES
    API -->|"video_view"| K["Kafka · video-view-events"]
    API -->|"search"| SK["Kafka · search-events"]
    subgraph Worker["video-analytics-worker · 8082"]
        C["ViewCollector 批量采集"]
        J["RankJobs 定时算榜与历史恢复"]
    end
    K -->|"video-collector-group"| C
    C -->|"格式错误或身份冲突"| D["Kafka · video-event-dlq"]
    C -->|"HTTP 批量写入"| O[("ClickHouse ODS 浏览明细")]
    J -.->|"核对分区目标和消费组进度"| K
    O -->|"整窗精确去重"| J
    J -->|"运行记录、封榜归档"| A[("ClickHouse ADS")]
    A -->|"按成功批次恢复"| J
    J -->|"写新版本，再切换 head"| R[("Redis · rank:a:*")]
    API -->|"读取已发布版本"| R
```

实线表示业务读写，虚线表示可选搜索能力或进度检查。浏览器成功加载详情后，前端再发一次埋点请求。API 等待 Kafka 发送回执即可返回，入库和算榜由 Worker 异步完成。搜索埋点使用独立主题，当前 Worker 只订阅浏览主题。

### 同一份 JAR 怎样启动两个服务

[启动类](./src/main/java/com/worker1/worker1/ImageExhibitionApplication.java)通过 Spring Profile 决定扫描哪些组件。公共包 `com.worker1.ranking.shared` 定义事件、时间窗口、快照和 Redis 读写协议。两个进程使用相同的 [Docker 镜像](./Dockerfile)，分别设置 `SPRING_PROFILES_ACTIVE`。

| 运行角色 | Profile 与端口 | 负责的工作 | 依赖与边界 |
|---|---|---|---|
| 轻量 API | [prod-lite](./src/main/resources/application-prod-lite.properties) · `8081` | 公开查询、后台管理、埋点、读榜 | 查询 MongoDB，向 Kafka 发送事件，从 Redis 读榜。关闭 Elasticsearch |
| 带全文检索的 API | [默认配置](./src/main/resources/application.properties) · `8081` | 加载 API 组件和可选的 ES 搜索、日志、索引同步服务 | 未指定 `worker` 时加载 API。默认启用 ES 相关组件，本地全量模式另需 ES 与可用的 MongoDB 变更流 |
| 采集与排行进程 | [worker](./src/main/resources/application-worker.properties) · `8082` | 一条 Kafka 消费线程批量写库，独立的 5 线程调度池运行算榜和恢复任务 | 访问 Kafka、ClickHouse、Redis，排除 MongoDB 自动配置，不加载业务 Controller。8082 提供 Actuator |

本地推荐使用 **`prod-lite` API + 一个 `worker`**。API 和 Worker 不需要相互发 HTTP 请求。Kafka 连接上报与采集，Redis 连接发布与读取。两端必须连接同一个 Kafka 集群和同一个 Redis 数据库。

### 前端入口与数据来源

[App.tsx](./video_exhibition/src/App.tsx) 定义路由，[Axios 配置](./video_exhibition/src/api/axios.ts)统一设置服务地址。开发时默认直连 `http://localhost:8081`，生产构建默认使用同源路径，由 [Nginx](./video_exhibition/nginx.conf) 把 `/api/` 转给 `backend:8081`。可在前端启动或构建时指定 `REACT_APP_API_BASE_URL`。

| 页面 | 实际调用与数据来源 |
|---|---|
| `/`、`/list/movie`、`/list/drama`、`/list/variety` | [首页](./video_exhibition/src/pages/List.tsx)默认展示电影。[视频请求封装](./video_exhibition/src/api/acops.ts)调用列表 API，按公开状态、分类、筛选项分页 |
| `/video/:id` | [详情组件](./video_exhibition/src/components/ImageDetail.tsx)获取公开视频，成功后调用 `trackVideoView` |
| `/search` | [搜索页](./video_exhibition/src/pages/SearchList.tsx)请求搜索结果，并通过独立埋点上报搜索行为 |
| `/rank/all` | [排行榜页面](./video_exhibition/src/components/RankPage.tsx)切换全站和三个分类。[HotRankPanel](./video_exhibition/src/components/HotRankPanel.tsx)按选中的周期请求前 10 名 |
| `/admin/videos` | [视频管理页](./video_exhibition/src/pages/VideoAdminPage.tsx)调用增删改查、审核和发布接口 |
| `/analytics` | [保留的旧报表页面](./video_exhibition/src/pages/AnalyticsPage.tsx)仍引用 `/api/reports/*` 和 `/api/etl/run-daily`。当前后端没有这些接口，查看服务运行情况请使用 Grafana |

### 技术栈与部署入口

| 层次 | 当前工程使用的技术 |
|---|---|
| 前端 | [React 19、TypeScript、React Router、Axios、react-scripts](./video_exhibition/package.json)，生产静态资源由 Nginx 提供 |
| 后端 | [Java 17、Spring Boot 3.4.5、Spring Web、Spring Data MongoDB / Redis、Spring Kafka、Lombok](./pom.xml) |
| 数据与检索 | MongoDB、Redis、Kafka、ClickHouse HTTP 接口、可选的 Elasticsearch Java Client 8.14.0。本地 Kafka 使用 ZooKeeper |
| 观测与测试 | Actuator、Micrometer、Prometheus、Redis Exporter、Grafana、JUnit 5、Mockito、React Testing Library |
| 构建和发布 | Maven Wrapper、npm、Docker、[本地 Compose](./docker-compose.yml)、[Jenkins 流水线](./Jenkinsfile)、[Kubernetes 清单](./deployment.yaml) |

<a id="layout"></a>

## 目录结构

```text
.
├── pom.xml                         # 后端依赖、打包和 DDL 资源
├── Dockerfile                      # API 和 Worker 共用镜像
├── docker-compose.yml              # 本地中间件、Worker、监控
├── dw_schema.sql                   # 明细、运行记录、历史榜三张表
├── Jenkinsfile                     # 镜像构建、部署和验证
├── deployment.yaml                 # Kubernetes 部署清单
├── deploy/
│   ├── worker.sh                   # 切换单个 Worker 并检查就绪
│   ├── monitoring.sh               # 校验并部署监控组件
│   ├── check-monitoring.sh         # 检查应用、Redis 和榜单时效
│   ├── prometheus/                 # 抓取目标与告警规则
│   └── grafana/                    # 数据源、看板加载配置与两份 JSON
├── src/
│   ├── main/java/com/worker1/
│   │   ├── worker1/                # 应用入口与 API
│   │   │   ├── config/             # Elasticsearch 与 HTTP 客户端
│   │   │   ├── controller/         # 视频、搜索、管理、上报、读榜
│   │   │   ├── model/              # 搜索结果、分页和日志模型
│   │   │   ├── service/            # 业务服务、事件生产者、榜单读取
│   │   │   └── store/              # MongoDB 文档和 Repository
│   │   └── ranking/
│   │       ├── shared/             # ViewEvent、RankPeriod、RankSnapshot、RankStore
│   │       └── worker/             # 采集、位点检查、ClickHouse 客户端、算榜任务
│   ├── main/resources/
│   │   ├── application*.properties # 公共、prod-lite 和 worker 配置
│   │   └── ranking/                # acquire、stage、publish、release 四个 Lua 脚本
│   └── test/java/com/worker1/      # API、采集、周期、调度和集成测试
└── video_exhibition/
    ├── src/                        # 路由、页面、组件、请求和埋点队列
    ├── package.json
    ├── Dockerfile
    └── nginx.conf                  # 静态资源、前端路由与 API 代理
```

<a id="catalog"></a>

## 核心数据模型与视频搜索

### MongoDB 中的视频生命周期

默认数据库为 `imageurl`，视频集合为 `videoData`。[VideoManageData](./src/main/java/com/worker1/worker1/store/model/VideoManageData.java) 对应管理文档，[VideoData](./src/main/java/com/worker1/worker1/store/model/VideoData.java) 是公开字段模型。两者共用一份视频资料。

| 字段 | 含义 |
|---|---|
| `id`、`title`、`description`、`imageUrl` | 详情、列表和热榜展示的标识、标题、简介和封面 |
| `category`、`type`、`region`、`language`、`year`、`quality`、`status` | 分类及筛选条件，`status` 表示视频业务状态 |
| `auditStatus` | 审核状态包括 `pending`、`approved`、`rejected` |
| `publishStatus` | 发布状态包括 `draft`、`published`、`offline` |
| `videoUrl`、`reviewer`、`rejectReason` | 管理端维护的播放地址和审核信息，公开详情不返回这些字段 |
| `createdAt`、`updatedAt`、`reviewedAt` | 创建、更新和审核时间 |

[VideoDataService](./src/main/java/com/worker1/worker1/service/VideoDataService.java) 创建视频时，缺省审核与发布状态为 `pending` 和 `draft`。公开列表、详情、MongoDB 搜索、浏览上报和热榜展示都要求 **`auditStatus=approved` 且 `publishStatus=published`**。

例如 V001 上榜后被下架，历史明细仍然存在。API 读取排行榜时会重新批量核验 MongoDB，跳过 V001，再从同一版候选中顺序补足名次。视频后来变更分类时，已有事件仍按上报时记录的分类统计。

模型声明了 `category_filters_idx`、`category_created_at_idx` 和 `public_video_idx` 三个复合索引。部署时应核对实际集合的索引。现有 `/api/index/*` 操作的是旧图片集合，不能用于确认这些视频索引。

### 搜索请求和搜索埋点分别走哪条路

| 场景 | 实际路径 |
|---|---|
| `prod-lite` 的关键词查询 | [VideoSearchController](./src/main/java/com/worker1/worker1/controller/VideoSearchController.java)没有加载 ES 搜索服务时，在 MongoDB 中对标题和简介做忽略大小写的文本匹配，按创建时间倒序分页 |
| 启用 ES 后的关键词查询 | [VideoSearchService](./src/main/java/com/worker1/worker1/service/VideoSearchService.java)查询 `videos` 索引，按标题匹配，优先按相关度排序。ES 查询异常时当前代码可返回空结果，不会自动重试 MongoDB |
| ES 索引来源 | [BatchIndexService](./src/main/java/com/worker1/worker1/service/BatchIndexService.java)支持重建索引。[MongoChangeStreamSyncService](./src/main/java/com/worker1/worker1/service/MongoChangeStreamSyncService.java)监听视频变更，批量写入符合条件的视频，移除下架或删除的视频 |
| 搜索热词 | 启用 ES 时，[SearchLogService](./src/main/java/com/worker1/worker1/service/SearchLogService.java)向 `search_logs` 写入归一化关键词，聚合近 7 天热词，Redis 通过 `hot_search_keywords:` 前缀缓存结果。`prod-lite` 下热词接口返回空数组 |
| 搜索行为埋点 | 前端另外调用 `POST /api/analytics/track`，API 以会话 ID 为键发送到 `search-events`。仓库当前未提供这个主题的消费者，视频热榜不统计搜索次数 |

<a id="events"></a>

## 一次视频浏览怎样进入 ClickHouse

**计数口径为详情页浏览量（PV）。** 页面成功获取一次详情，前端产生一个新的 `eventId`。这个动作不要求用户点击播放或观看满一定时长。同一用户再次打开详情并产生新 ID，会再计一次。单独用 curl 请求详情只读取资料，不会自动上报浏览。

```mermaid
sequenceDiagram
    participant UI as 详情页
    participant API as API
    participant M as MongoDB
    participant K as Kafka
    participant C as ViewCollector
    participant DB as ClickHouse
    UI->>API: POST /api/analytics/track
    API->>M: 按 ID 批量核验公开状态和分类
    M-->>API: 公开视频资料
    API->>K: video-view-events，按 videoId 分区
    K-->>API: 发送确认
    API-->>UI: 按 index 和 eventId 返回逐条回执
    K-->>C: 按消费组批量拉取
    C->>DB: 查询历史事件身份
    opt 有合法记录
        C->>DB: 批量插入明细并等待成功
    end
    opt 有坏消息或身份冲突
        C->>K: 写入 video-event-dlq 并等待确认
    end
    C->>K: 确认本批后提交消费位点
```

### 1. 浏览器保留原始事件

[analytics.ts](./video_exhibition/src/utils/analytics.ts) 为每次浏览生成 UUID 和 Unix 毫秒时间。内存队列调度时最多保留 200 项，每批最多发送 20 条。网络超时、回执错位或收到 `retryable` 时，按原 ID 和发生时间重发，最多重试 5 次，延迟依次为 1、2、4、8、16 秒。页面离开时尝试用 `sendBeacon` 补发队列中的一批。浏览器崩溃、长时间离线或队列溢出仍可能丢失未确认事件。

### 2. API 校验、补全字段并确认发送

[AnalyticsController](./src/main/java/com/worker1/worker1/controller/AnalyticsController.java) 接受每批 1 至 100 条事件，按批量查询 MongoDB 的结果确定视频与分类。单个请求内出现同 ID 不同内容时拒绝冲突项。整批 Kafka 发送共用约 3 秒的等待预算。

| 传递位置 | 关键字段与约束 |
|---|---|
| 浏览器 → API | `eventType=video_view`、`eventId`、`videoId`、`timestamp`。时间允许比服务端接收时间早 24 小时或晚 30 秒 |
| API → `video-view-events` | [ViewEvent v1](./src/main/java/com/worker1/ranking/shared/ViewEvent.java) 使用顶层 `eventVersion=1`、`eventType`、`eventId`、`videoId`、`category`、`eventTime`、`receivedTime`。浏览消息不附带用户资料 |
| Kafka 分区键 | [VideoViewEventProducer](./src/main/java/com/worker1/worker1/service/VideoViewEventProducer.java) 使用 `videoId` 作为消息键。业务去重依据是消息体内的 `eventId` |
| `video-event-dlq` | Worker 使用原主题、分区和位点组成键，消息携带失败原因和可用的事件信息。按源位置追踪同一条死信的重发 |

API 已设置 `acks=all` 和生产者幂等。它可以处理生产者内部重试。浏览器重新调用 API 仍是一次新的 Kafka 发送，同一事件可能拥有多个位点。`accepted` 只表示拿到 Kafka 成功回执，此时页面无需等待 ClickHouse 写入或 Redis 更新。

### 3. Worker 写库、隔离异常，再提交位点

[ViewCollector](./src/main/java/com/worker1/ranking/worker/ViewCollector.java) 以 `video-collector-group` 消费 `video-view-events`。每次最多拉取 2000 条，关闭自动提交，使用 `batch` 和 `manual_immediate`。先按 ID 查已有归属，批内优先处理较早接收的事件，比较 `videoId + category + eventTime`。

| 输入或故障 | 当前处理 |
|---|---|
| 合法新事件 | [ClickHouse 客户端](./src/main/java/com/worker1/ranking/worker/ClickHouse.java)通过 HTTP 使用 `JSONEachRow` 批量写入，等待同步插入完成 |
| 同一事件重复投递，归属一致 | 记录 `duplicate`，仍允许写入明细，聚合时按事件 ID 精确去重 |
| 同 ID 的视频、分类或发生时间不一致 | 已识别的冲突进入死信主题，不把冲突行加入有效明细 |
| JSON 损坏、字段或消息契约无效 | 进入死信主题。旧格式 `VIEW`、`BATCH_VIEW` 和嵌套 `userInfo/event` 则记录 `legacy` 后跳过 |
| 明细写入失败或死信无法确认 | 不确认本批。[错误处理器](./src/main/java/com/worker1/ranking/worker/CollectorConfiguration.java)间隔 2 秒持续重试，消费位点可能停住 |

**写库成功后进程突然退出。** 假设位点 100、101、102 对应三个独立事件。写完后尚未提交 103，重启时从 100 再读一次，表里可能出现六行。相同窗口、视频和分类下只有三个唯一事件 ID，算榜结果仍为 3。整个流程采用至少一次消费和业务去重，不能直接把明细行数或 `stored` 指标当成播放量。

**当前只部署一个采集写入者。** 历史身份校验采用先查后写，ClickHouse 排序键无法提供唯一约束。两个 Worker 可能同时查到同一 ID 不存在，再分别写入不同的视频或分类。扩容前需解决并发身份冲突、跨分片去重和副本读取延迟，详见[分布式一致性设计](./README-DISTRIBUTED-CONSISTENCY.md)。

<a id="rankings"></a>

## 热榜设计

### ClickHouse 三张表各自负责什么

[dw_schema.sql](./dw_schema.sql) 由 Maven 打入 JAR，Worker 默认启动时执行。三张表都使用普通 `MergeTree`。建表语句使用 `IF NOT EXISTS`，已有数据不会被删除，已有表的列和投影也不会被自动迁移。

| 表 | 写入时机与用途 | 排查时重点看 |
|---|---|---|
| `dw_ods.ods_video_view_event` | 每批有效浏览写入明细，按事件月份分区。`by_event_id` 投影用于核对跨批身份 | `event_id` 识别同一次浏览，`event_time` 决定入榜窗口，`received_time` 与 `ingested_at` 区分上报和入库延迟。保留 Kafka 主题、分区和位点 |
| `dw_ads.rank_run` | 取得租约的任务结束时尝试记录结果。当前榜的每次刷新只留运行记录，完整候选在 Redis | `run_id`、`rank_type`、`period_id`、`window_start`、`as_of`、`input_offsets`、`version`、`row_counts`、`status` 和耗时 |
| `dw_ads.ads_video_rank` | 日、周、月封榜或修订时归档四张榜的候选。历史缓存恢复时按同一个 `run_id` 读取 | 分类、视频 ID、播放量和名次，核对成功运行记录及每榜候选数量 |

### 统计窗口、调度与时效

[RankPeriod](./src/main/java/com/worker1/ranking/shared/RankPeriod.java) 统一使用上海时区 `Asia/Shanghai` 和左闭右开区间 `[windowStart, asOf)`。[RankJobs](./src/main/java/com/worker1/ranking/worker/RankJobs.java) 预留 5 秒给上报和采集，再向下对齐统计截止时间。调度器可以更频繁地检查任务，已有相同截止时间的当前榜会跳过重复计算。

| 榜型 | 窗口起点 | 调度检查频率 | `asOf` 推进间隔 | 标记 `stale` / 停止提供当前榜 |
|---|---|---|---|---|
| `realtime` | 截止前 300 秒，可跨零点 | 每 10 秒 | 10 秒 | 超过 30 秒 / 60 秒 |
| `daily` | 当天零点 | 每分钟的第 8、38 秒 | 1 分钟 | 超过 3 分钟 / 6 分钟 |
| `weekly` | ISO 周一零点 | 每分钟第 12 秒 | 5 分钟 | 超过 15 分钟 / 30 分钟 |
| `monthly` | 每月 1 日零点 | 每分钟第 18 秒 | 10 分钟 | 超过 30 分钟 / 60 分钟 |

### 一轮计算为什么不会重复加分

以 11:00:15 触发的实时榜为例，本轮统计 `[10:55:10, 11:00:10)`。

1. **申请执行权。** [RankStore](./src/main/java/com/worker1/ranking/shared/RankStore.java)为该周期申请租约。未取得租约就跳过本轮 Kafka 进度检查和 ClickHouse 聚合。
2. **等待已进入 Kafka 的消息。** [KafkaProgress](./src/main/java/com/worker1/ranking/worker/KafkaProgress.java)对每个分区采样一次末端位点，固定本轮 `target`。例如 P0 目标 1000、已提交 1010，P1 目标 2000、已提交 1980，仍需等 P1 推进 20 个位点。P1 到 2000 后，即使最新末端已到 2010，本轮也可继续。约每 200 毫秒检查一次，轮询预算约 3 秒。超时则不发布新榜。
3. **按事件时间重算。** [RankRepository.aggregate](./src/main/java/com/worker1/ranking/worker/RankRepository.java#L47)按时间过滤明细，按视频和分类计算 `uniqExact(event_id)`，再用 `arrayJoin` 展开总榜和分类榜。`movie`、`drama`、`variety` 各进总榜与对应分类，`unknown` 只进总榜。每榜按播放量降序、视频 ID 降序取前 1000 个候选。
4. **发布绝对分数。** 上轮 V001 有 100 次播放，本轮有 5 次滑出窗口、3 次新增，查询结果为 98。Worker 在新 ZSet 中用 `ZADD` 写入 98，全部准备好再切换读入口。相邻窗口即使重叠 290 秒，也不会把新结果加到旧分数上。

`target` 表示至少要处理到的位置。它会写入 `rank_run.input_offsets` 便于审计，但 SQL 没有按这个值截断输入。采样后到达、查询时已可见且发生时间落在本轮窗口的事件也可能计入。查询后才入库的事件需要等后续重算或修订。

### Redis 如何发布和读取同一版

[周期键生成规则](./src/main/java/com/worker1/ranking/shared/RankPeriod.java#L46)使用 `rank:a:` 前缀。同一周期四张榜共享一个 `head`，各时间周期独立发布。例如实时榜使用 `{rt}`，日、周、月分别使用 `{day-20270102}`、`{week-2026-W53}`、`{month-202701}`。

| 实时榜示例 | 写入与读取规则 |
|---|---|
| `rank:a:{rt}:lease` | [acquire.lua](./src/main/resources/ranking/acquire.lua)保存本次任务的唯一 `owner`，租约 90 秒，当前没有自动续期 |
| `rank:a:{rt}:fence` | 记录已分配序号和成功发布的 `asOf`。旧任务即使在租约过期后完成，也必须通过最终身份和版本检查 |
| `rank:a:{rt}:v102:all` | [stage.lua](./src/main/resources/ranking/stage.lua)给各非空分类写独立 ZSet，成员为视频 ID，分数为绝对 PV。未完成发布的临时键 120 秒后过期 |
| `rank:a:{rt}:head` | [publish.lua](./src/main/resources/ranking/publish.lua)核对租约、版本、截止时间和四张榜的条数，一次切换版本、时间与数量元数据。预期数量为 0 时允许没有数据键 |
| 异常退出 | [release.lua](./src/main/resources/ranking/release.lua)仅在 `owner` 匹配时释放租约，避免旧任务删除新任务的锁 |

[VideoHotRankService](./src/main/java/com/worker1/worker1/service/VideoHotRankService.java) 先读取 `head`，在本次请求内固定版本，按分数倒序获取候选并批量核验 MongoDB。切换后旧版数据保留 120 秒。如果读取途中旧键被淘汰，丢弃已读页面，从最新 `head` 完整重读一次，避免前后两页来自不同排名。再次失败则返回 503。

### 封榜、迟到与缓存恢复

- **当前榜丢失。** 下一次检查可以从明细重算。`RANKING_ENABLED=false` 会停止定时算榜和历史处理，采集仍继续，旧版会按时效规则停止提供。
- **迟到浏览。** 23:59:58 的浏览在次日 00:03 入库，仍属于前一天。任务每 5 分钟检查已结束的周期，按封榜、结束后 10 分钟、1 小时、24 小时四个节点修订。日榜回看两期，周榜和月榜各回看一期，错过多个节点只补最近已到期的一次。
- **历史缓存未命中。** API 将同一周期的请求合并到 `rank:a:history:pending`。Worker 每 5 秒检查队列，优先按 `as_of` 到达周期末尾且状态为 `success` 的最新归档恢复。核对四张榜的条数后重新发布，缺少可用归档时按覆盖情况重算。
- **覆盖范围。** `coverageStart` 表示开始有数据的时间。月中开始采集时，本月榜带 `partial=true`。完全早于采集起点的周期无法恢复，不应显示为零播放。`partial` 无法诊断中间缺失的数据。
- **跨系统故障。** 封榜先归档，再发布 Redis，最终写运行记录。三步没有跨库事务。发布成功后若运行记录失败，在线榜可能比可恢复的归档新，需要核对版本、`run_id` 和明细。

自动修订范围之外的补录，可在核对明细和覆盖时间后手动排队。下面的命令会向**本地 Redis 写入修订请求**，仅用于确实需要重算的已结束周期。按需把最后一项替换为 `repair:WEEKLY:2026-W53` 或 `repair:DAILY:20261231`。

```bash
docker compose exec redis redis-cli ZADD rank:a:history:pending NX 0 repair:MONTHLY:202612
```

<a id="api"></a>

## 主要 API

以下路径相对业务 API，宿主机默认地址为 `http://localhost:8081`。Worker 的 `8082` 用于运维检查，不提供这些接口。

### 视频列表、详情与搜索

| 方法与路径 | 参数和结果 |
|---|---|
| `GET /api/videos/list/{category}` | `all`、`movie`、`drama`、`variety`。返回 `imageUrlList` 和 `total`，保留已有字段名 |
| `GET /api/videos/{id}` | 返回一个公开视频。不存在或不可见时返回 404 |
| `GET /api/videos/search` | 接收 `keyword`、`page`、`size`，返回 `list` 和 `total` |
| `GET /api/videos/hotKeywords` | `topN` 默认 10，最多 50，返回关键词数组 |
| `GET /api/videos/health` | 搜索 Controller 的响应检查，不能据此判断 MongoDB 或 ES 是否健康 |

列表默认 `page=0`、`size=10`、`sortBy=createdAt`、`sortDir=desc`。可按 `type`、`region`、`language`、`year`、`quality`、`status` 过滤。搜索分页同样从 0 开始，默认每页 10 条。

### 视频热榜

[HotRankController](./src/main/java/com/worker1/worker1/controller/HotRankController.java) 接受 `top` 和 `category`。`top` 范围 1 到 100，默认 10。`category` 支持 `all`、`movie`、`drama`、`variety`，默认 `all`。

| 方法与路径 | 含义 |
|---|---|
| `GET /api/videos/rank/realtime` | 最近 5 分钟 |
| `GET /api/videos/rank/daily` | 今日 |
| `GET /api/videos/rank/weekly` | 本周 |
| `GET /api/videos/rank/monthly` | 本月 |
| `GET /api/videos/rank/weekly/history?week=2026-W52` | 已结束的 ISO 周，格式 `YYYY-Www` |
| `GET /api/videos/rank/monthly/history?month=202612` | 已结束的自然月，格式 `yyyyMM` |
| `GET /api/videos/rank/all` | 依次读取四个当前周期的数据，分别返回 `realtime`、`daily`、`weekly`、`monthly` 数组和 `meta` |

`/rank/all` 是前端页面，`/api/videos/rank/all` 是组合接口。页面按当前选项卡请求单个周期，页面可见时实时榜在一次请求结束约 10 秒后再刷新。组合接口各周期有独立的版本和截止时间，任一周期不可用时整个请求可能返回 503。首次启动建议先验证 `realtime`。

单榜响应中的 `data` 包含 `rank`、`videoId`、`viewCount` 和视频资料，`total` 为本次返回条数。时间字段均为 Unix 毫秒。

| 字段或状态 | 如何理解 |
|---|---|
| `windowStart`、`asOf`、`generatedAt` | 统计区间起点、统计截止时间、结果生成时间。算榜延迟看 `asOf` |
| `version` | 当前周期的快照标识。历史修订可以在相同截止时间生成新版 |
| `stale`、`partial`、`coverageStart` | 更新已延迟、首次采集未覆盖完整周期、数据覆盖起点。这两种情况可以同时存在 |
| 200、`success=true`、`data=[]` | 有效快照中没有可返回的公开视频 |
| 400 | 榜单参数不合法，或所请求的历史周期尚未结束 |
| 503、`Retry-After: 10` | `pending=true` 表示正在等首版或历史恢复，其他情况表示暂不可用。前端区分生成中、故障和空榜 |

### 视频管理

[VideoAdminController](./src/main/java/com/worker1/worker1/controller/VideoAdminController.java) 的查询支持公开列表的分页、排序和筛选参数，另可按 `category`、`auditStatus`、`publishStatus` 过滤。

| 接口 | 操作 |
|---|---|
| `GET /api/admin/videos` | 管理端分页查询，包含非公开视频 |
| `POST /api/admin/videos` | 创建，成功返回 201 |
| `PUT /api/admin/videos/{id}` | 更新可编辑字段 |
| `DELETE /api/admin/videos/{id}` | 删除，成功返回 204 |
| `PATCH /api/admin/videos/{id}/audit` | 更新 `auditStatus`，可同时传 `reviewer` 和 `rejectReason` |
| `PATCH /api/admin/videos/{id}/publish` | 更新 `publishStatus` |

### 埋点

`POST /api/analytics/track` 支持 `video_view` 和 `search`。以下浏览样例仅展示请求格式，联调时替换为已发布的视频 ID、当前毫秒时间和本次访问独有的 UUID。

```json
{
  "events": [
    {
      "eventType": "video_view",
      "eventId": "6be331b4-276e-466a-9884-170cc47e281b",
      "videoId": "v1",
      "timestamp": 1798732880000
    }
  ]
}
```

返回 `success`、`successCount`、`failCount` 和逐条 `results`。HTTP 200 可能包含部分失败。按 `index` 和 `eventId` 对齐回执，检查 `status` 与 `reason`。

- `accepted` 表示已确认发送，停止重试。
- `retryable` 表示目录查询失败、Kafka 不可用或发送等待超时。只重发未确认项，并复用原 ID 和时间。
- `rejected` 表示格式、视频资格或身份冲突等问题。检查原因后再处理。搜索埋点还要求提供 `userInfo`，消息沿用 `userInfo/event` 结构。

### 其他接口的范围

- [MongoDbIndexController](./src/main/java/com/worker1/worker1/controller/MongoDbIndexController.java) 提供 `POST /api/index/create`、`DELETE /api/index/delete` 和 `GET /api/index/list`，目标为 `DbImageUrl` 对应的 `imageurl` 集合。项目还保留 `/api/images/*`、`/api/labels` 和 `/api/labels/rankings`。
- [ElasticsearchAdminController](./src/main/java/com/worker1/worker1/controller/ElasticsearchAdminController.java) 仅在启用 Elasticsearch 时加载，提供 `/api/admin/elasticsearch/*` 下的索引维护与状态查询。

<a id="local"></a>

## 本地运行

本地预期有 **9 个 Compose 服务、1 个宿主机 API 进程、1 个可选的前端开发进程**。准备 JDK 17、仓库内的 Maven Wrapper、Docker Compose v2。开发前端还需要 Node.js 和 npm，Jenkins 当前使用 Node.js 20 构建。以下命令从仓库根目录开始。

| 服务 | 宿主机入口 | Compose 网络内的地址 |
|---|---|---|
| 前端开发服务 | [localhost:3002](http://localhost:3002)，下方命令指定端口 | 本地 Compose 不构建前端 |
| 业务 API | [localhost:8081](http://localhost:8081/actuator/health) | Prometheus 通过 `backend:8081` 指向宿主机 |
| Worker | [localhost:8082](http://localhost:8082/actuator/health/readiness) | `worker:8082` |
| MongoDB、Redis | `127.0.0.1:27017`、`127.0.0.1:6379` | `mongo:27017`、`redis:6379` |
| Kafka、ZooKeeper | `127.0.0.1:9092`、`127.0.0.1:2181` | `kafka:9093`、`zookeeper:2181` |
| ClickHouse HTTP | `http://127.0.0.1:8123` | `http://clickhouse:8123` |
| Prometheus、Grafana | [9090](http://localhost:9090/targets)、[3000](http://localhost:3000) 或 `GRAFANA_PORT` | `prometheus:9090`、`grafana:3000` |
| Redis Exporter | 无宿主机端口映射 | `redis-exporter:9121` |

### 1. 准备配置、打包并启动 Compose

首次使用空环境时，下面的示例用 OpenSSL 生成本地密码，保留已有的 `.env`。若文件已经存在，请确认 `GRAFANA_ADMIN_PASSWORD` 和 `CLICKHOUSE_PASSWORD` 均有值。已有数据卷应沿用原凭据。`.env` 已列入 `.gitignore`，不要提交。

```bash
if [ ! -e .env ]; then
  (
    umask 077
    printf 'GRAFANA_ADMIN_PASSWORD=%s\n' "$(openssl rand -hex 20)" > .env
    printf 'CLICKHOUSE_PASSWORD=%s\n' "$(openssl rand -hex 20)" >> .env
  )
fi
docker compose config --quiet
./mvnw clean package
docker compose up -d --build
docker compose ps
```

先打包再构建镜像，因为根目录 `Dockerfile` 直接复制 `target/imageExhibition-0.0.1-SNAPSHOT.jar`。Worker 会等待 Kafka、ClickHouse 和 Redis 健康检查通过后启动。暂时没有启动宿主机 API 时，Prometheus 的 `backend` 目标会显示 `DOWN`。

### 2. 首次初始化 MongoDB

本地 Compose 以 `--replSet rs0` 启动 MongoDB。先检查是否已有主节点。**仅在确认是未初始化的新卷时**执行第二条命令，已有副本集跳过初始化。

```bash
docker compose exec mongo mongosh --quiet --eval 'db.hello()'
```

```bash
docker compose exec mongo mongosh --eval 'rs.initiate({_id:"rs0",members:[{_id:0,host:"localhost:27017"}]})'
```

再次执行 `db.hello()`，等待 `isWritablePrimary` 为 `true`。如果是已有副本集暂时未选出主节点，先排查副本集状态，避免重复初始化。

### 3. 在宿主机启动 API

```bash
REDIS_HOST=127.0.0.1 MONGO_URI='mongodb://127.0.0.1:27017/imageurl?directConnection=true' \
  KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:9092 SPRING_PROFILES_ACTIVE=prod-lite \
  java -jar target/imageExhibition-0.0.1-SNAPSHOT.jar
```

`prod-lite` 的 MongoDB、Redis 默认主机名适用于容器网络。宿主机运行时显式设置上面的地址，并确保 Docker 可以访问宿主机的 8081 端口。API 无需配置 ClickHouse 密码。

### 4. 在另一个终端启动前端

```bash
cd video_exhibition
npm ci
PORT=3002 REACT_APP_API_BASE_URL=http://localhost:8081 npm start
```

打开 [首页](http://localhost:3002/)、[视频管理](http://localhost:3002/admin/videos) 和 [排行榜](http://localhost:3002/rank/all)。示例把前端设在 3002，避免与默认使用 3000 的 Grafana 冲突。若 Grafana 的默认端口已占用，可在根目录 `.env` 中设置 `GRAFANA_PORT=3001` 后重新应用 Compose 配置。

### 其他开发方式与数据保留

- **调试 Worker。** 先停止 Compose 的 Worker，避免两个写入者并行运行。宿主机用同一份 JAR，设置 `SPRING_PROFILES_ACTIVE=worker`、`CLICKHOUSE_USER=analytics`、与容器一致的 `CLICKHOUSE_PASSWORD`，以及必要的采集起点配置。调试结束后先停宿主机 Worker，再恢复 Compose 的 Worker。
- **调试 ES。** 另行启动 Elasticsearch 和支持 Change Stream 的 MongoDB，停止占用 8081 的轻量 API，再从根目录使用默认配置运行 `./mvnw spring-boot:run`。[自定义 ES 客户端](./src/main/java/com/worker1/worker1/config/ElasticsearchConfig.java)当前直接连接 `localhost:9200`。已有视频需要确认 `videos` 索引已建立并填充。
- **日常停止与恢复。** 前端和 API 在各自终端停止。容器短暂停机使用 `docker compose stop` 和 `docker compose start`。MongoDB、ClickHouse、Redis、Prometheus、Grafana 有显式命名卷。当前 Compose 没有为 Kafka 和 ZooKeeper 声明命名数据卷，删除和重建容器前需要核对数据挂载及消息保留情况。
- **重新打包。** 先停掉使用目标 JAR 的宿主机进程，或从独立副本启动，避免 `clean` 覆盖正在运行的文件。单独构建后端镜像可在打包后执行 `docker build -t video-exhibition-backend .`。

<a id="verification"></a>

## 联调与自动化验证

### 从一次详情访问验证整条链路

1. 确认 API、Worker 就绪。空数据库可以先在本地管理页创建一条测试视频，设置审核通过并发布。在对应分类列表中找到视频，再进入详情页。
2. 在浏览器网络面板找到 `POST /api/analytics/track`，检查对应 `eventId` 的 `results` 是否为 `accepted`。等待下一个实时榜窗口。首次开始采集后，日、周、月榜要分别等到对应的截止点推进。
3. 从根目录执行下面的只读检查。对比消费位点、最近明细、Redis 发布版本和 API 返回的 `asOf`。同一视频的多个真实访问会产生多个事件 ID。

```bash
curl -fsS http://localhost:8081/actuator/health/readiness
curl -fsS http://localhost:8082/actuator/health/readiness
curl -fsS 'http://localhost:8081/api/videos/list/all?page=0&size=10'
docker compose exec kafka kafka-consumer-groups --bootstrap-server kafka:9093 \
  --describe --group video-collector-group
docker compose exec clickhouse sh -c 'clickhouse-client --user "$CLICKHOUSE_USER" \
  --password "$CLICKHOUSE_PASSWORD" --query "
    SELECT event_id, video_id, event_time, kafka_partition, kafka_offset
    FROM dw_ods.ods_video_view_event
    WHERE event_time >= now() - INTERVAL 10 MINUTE
    ORDER BY ingested_at DESC LIMIT 10"'
docker compose exec redis redis-cli HGETALL 'rank:a:{rt}:head'
curl -i 'http://localhost:8081/api/videos/rank/realtime?category=all&top=10'
```

这里仅显示最近 10 分钟内发生的浏览中最后入库的 10 行。若目标事件较早或流量较大，按[具体事件 ID 查询](./README-DISTRIBUTED-CONSISTENCY.md#operations)。正常空榜也会更新 `asOf`。若有消息却没上榜，先排除时间范围、分类、候选名次和上下架状态，再看[监控与排障](#monitoring)。

### 自动化测试

后端测试覆盖上报回执、消费确认、窗口边界、算榜调度和榜单可见性。前端测试覆盖重试队列与榜单展示。前端先安装锁文件依赖。

```bash
./mvnw test
(cd video_exhibition && CI=true npm test -- --watchAll=false --runInBand)
```

Compose 的 Redis 和 ClickHouse 就绪后，可显式运行 [RankPipelineIT](./src/test/java/com/worker1/ranking/worker/RankPipelineIT.java)。两个集成用例分别由端口变量启用。ClickHouse 使用[方案 A 的九行样例](./README-PLAN-A.md#example)执行聚合 SQL，Redis 使用随机周期标识验证过期任务、空榜和缺失数据，结束后清理测试键。

```bash
TEST_REDIS_PORT=6379 TEST_CLICKHOUSE_PORT=8123 CLICKHOUSE_USER=analytics \
  CLICKHOUSE_PASSWORD="$(sed -n 's/^CLICKHOUSE_PASSWORD=//p' .env)" \
  ./mvnw -Dtest=RankPipelineIT test
```

<a id="configuration"></a>

## 关键配置

Spring Boot 先读取 [application.properties](./src/main/resources/application.properties)，再按角色覆盖配置。Compose 的 `.env` 用于插值，宿主机直接执行的 `java -jar` 需要在启动环境里提供相应变量。

| 配置 | 使用方 | 当前行为 |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | API、Worker | `prod-lite` 和 `worker` 分进程启动 |
| `MONGO_URI` | API | 默认 `mongodb://localhost:27017/imageurl?replicaSet=rs0`，`prod-lite` 默认 `mongodb://mongo:27017/imageurl` |
| `REDIS_HOST`、`SPRING_DATA_REDIS_PORT`、`REDIS_PASSWORD` | 两个进程 | 公共配置为 `localhost:6379`，`prod-lite` 和 Compose Worker 使用 `redis`。连接和读写超时均为 2 秒 |
| `KAFKA_BOOTSTRAP_SERVERS` | 两个进程 | 默认 `localhost:9092`，Compose 内使用 `kafka:9093`。还需确保 Broker 返回的监听地址可达 |
| `CLICKHOUSE_URL`、`CLICKHOUSE_USER`、`CLICKHOUSE_PASSWORD` | Worker | 默认 HTTP 入口 `http://localhost:8123`、用户 `default`。Compose 使用 `http://clickhouse:8123` 和 `analytics` |
| `CLICKHOUSE_IMAGE` | Compose | 默认 `clickhouse/clickhouse-server:25.12`，可在根目录 `.env` 覆盖 |
| `CLICKHOUSE_INITIALIZE` | Worker | 默认为 `true`。数据库已由运维建好时可关闭，需事先核对三张表的列和投影 |
| `RANKING_ENABLED` | Worker | 默认为 `true`。仅控制 `RankJobs`，不关闭 `ViewCollector` |
| `RANKING_COVERAGE_START` | Worker | 完整采集起点，采用带时区的 ISO 8601 时间，如 `2026-12-31T16:00:00Z`。未填时先读取成功记录中的最早覆盖起点，查不到才使用本次启动时间 |
| `feature.kafka.enabled`、`feature.redis.enabled`、`feature.elasticsearch.enabled` | API | `prod-lite` 依次为 `true`、`true`、`false`，控制事件发送、榜单服务和 ES 相关组件 |
| `GRAFANA_ADMIN_PASSWORD`、`GRAFANA_PORT` | Compose | 新 Grafana 数据库初始化管理员密码，宿主机端口默认 3000。已有卷保留原来的登录信息 |

<a id="monitoring"></a>

## 监控与排障

### 数据从哪里来

[Prometheus 配置](./deploy/prometheus/prometheus.yml)每 15 秒抓取以下四个目标。两个 Java 进程通过 Actuator 暴露 `health`、`info` 和 `prometheus`。Grafana 使用[预配置的数据源](./deploy/grafana/provisioning/datasources/prometheus.yml)查询 Prometheus。

| Prometheus job | 采集地址 | 重点观察 |
|---|---|---|
| `backend` | `backend:8081/actuator/prometheus` | HTTP、JVM、MongoDB 客户端、Kafka 生产者、埋点回执 |
| `video-analytics-worker` | `worker:8082/actuator/prometheus` | Kafka 消费、采集结果、任务时长、榜单时效与 ClickHouse 读取量 |
| `redis` | `redis-exporter:9121/metrics` | Redis 可达性、内存、连接数、命令速率 |
| `prometheus` | `localhost:9090/metrics` | Prometheus 自身状态 |

本地 Prometheus 通过 `host-gateway` 把 `backend` 映射到宿主机。Jenkins 部署时使用容器网络内的 `backend` 和 `worker` 别名。Kafka、MongoDB 和 ClickHouse 当前主要通过应用端观察，配置中没有这三个服务的独立服务端 Exporter。扩展方案见 [README-MONITORING.md](./README-MONITORING.md)。

### 看板、探针和告警

- [Prometheus Targets](http://localhost:9090/targets) 查看抓取状态，[Alerts](http://localhost:9090/alerts) 查看告警。`up{job="redis"}=1` 表示采集器可达，还要确认 `redis_up{job="redis"}=1` 才能判定采集器连上 Redis。
- Grafana 默认在 [服务概览](http://localhost:3000/d/image-exhibition) 和 [Spring Boot 3.x Statistics](http://localhost:3000/d/image-exhibition-spring-boot) 展示指标。管理用户名默认为 `admin`。若更改了 `GRAFANA_PORT`，用实际端口打开。
- [两份看板](./deploy/grafana/dashboards/)自动加载到 `Image Exhibition` 目录。Spring Boot 看板基于 [Grafana 20727 第 1 版](https://grafana.com/grafana/dashboards/20727-spring-boot-3-x-statistics/)，使用独立 UID 和项目 MongoDB 连接池指标。Prometheus 通过 `application` 与 `namespace=image-exhibition` 标签区分应用。
- `prod-lite` 的 `/actuator/health/readiness` 检查应用就绪状态与 MongoDB，完整 `/actuator/health` 还可反映 Redis 状态。Worker 就绪检查要求监听器运行、已分到 Kafka 分区，并能查询 ClickHouse 明细表。两者均不能独立证明榜单已发布。
- [五条告警规则](./deploy/prometheus/video-alerts.yml)覆盖 Worker 不可抓取、消费落后或批次失败、事件契约异常、API 上报未确认和排行榜延迟。当前未在 Compose 中配置 Alertmanager 或外部通知渠道。

### 在 Prometheus 中快速定位故障

| 问题 | 查询或检查 |
|---|---|
| 哪些浏览尚未确认发送 | `increase(analytics_events_total{type="video_view",status="retryable"}[5m])`，检查 API 到 MongoDB 和 Kafka 的连接 |
| 为什么有明细却没上榜 | `sum by (outcome) (increase(video_collector_records_total[5m]))`，检查死信、冲突、旧格式和失败批次 |
| 本轮算榜还差多少个位点 | `video_collector_lag` 是上一次检查距离固定目标的位点差，初始值为 -1。实际等待时长和持续变化的最新消费积压需另查 |
| 哪个周期停止刷新 | `time() - (video_rank_asof_seconds > 0)`，单位为秒。客户端返回的 `asOf` 为毫秒 |
| 查询代价是否上升 | 查看 `video_rank_run_seconds_count`、`video_rank_run_seconds_sum` 和 `rate(video_clickhouse_read_bytes_total[5m])`。月榜的候选上限不会限制整窗扫描量 |
| 热榜接口慢，但截止时间正常 | 先看 API HTTP 耗时、Redis 和 MongoDB 批量核验，再看同版本补位次数。常规读榜不直接查 ClickHouse |

<a id="deployment"></a>

## 部署方式

| 部署方式 | 由仓库创建或启动 | 需要另外准备 |
|---|---|---|
| [本地 Compose](./docker-compose.yml) | MongoDB 单节点副本集、Redis、ZooKeeper、单 Broker Kafka、ClickHouse、Worker、Redis Exporter、Prometheus、Grafana | 宿主机 API 和前端开发服务，默认不需要 ES |
| [Jenkins + Docker](./Jenkinsfile) | 构建两个镜像，运行前端、API、Worker、MongoDB、Redis 和监控组件 | 可从应用网络访问的 Kafka 和 ClickHouse，以及 Jenkins 凭据 |
| [Kubernetes](./deployment.yaml) | `image-exhibition` 命名空间、前端、API、Worker、MongoDB、Redis、相关 Service、存储与 Nginx ConfigMap | 现有 Kafka 和 ClickHouse、`video-analytics` Secret。清单未创建监控栈或 ES |

### Jenkins 发布顺序与配置

1. 从 `movie` 分支检出代码，执行 `./mvnw clean package`。在 Node.js 20 容器中安装前端依赖、运行测试和构建静态资源。
2. 构建并推送后端和前端镜像，标签包括 Jenkins 构建号和 `latest`。API 与 Worker 使用同一后端构建号。[前端 Dockerfile](./video_exhibition/Dockerfile)需要预先构建的 `build/`、Nginx 配置及相应 TLS 文件。
3. 准备 `image-exhibition-net` 网络，启动或复用 MongoDB 与 Redis。Jenkins 新建的 MongoDB 使用单实例模式，Redis 开启 AOF 并使用持久卷，网络别名为 `redis`。
4. [worker.sh](./deploy/worker.sh)先停止并替换原 Worker，使用 `worker` 网络别名启动新实例，等待 `8082/actuator/health/readiness` 通过。避免新旧采集写入者长期并行。
5. [monitoring.sh](./deploy/monitoring.sh)用 `promtool` 校验抓取配置和告警规则，重建 Redis Exporter、Prometheus、Grafana 容器，复用对应数据卷并复制配置。首次从旧部署迁移前先备份并核对镜像版本。
6. 替换 `prod-lite` API 和 Nginx 前端，检查 API 就绪后在应用网络内运行 [check-monitoring.sh](./deploy/check-monitoring.sh)。该脚本检查 Grafana 健康状态、API 与 Worker 抓取、Redis 连接以及实时榜统计截止时间是否在 60 秒以内。

**凭据与参数。** Jenkins 使用 `github-token` 和 `dockerhub-credentials` 检出与推送。另需 Secret text 凭据 `clickhouse-password` 和 `grafana-admin-password`。构建参数包括 `KAFKA_BOOTSTRAP_SERVERS`、`CLICKHOUSE_URL`、`CLICKHOUSE_USER`、`CLICKHOUSE_INITIALIZE` 和 `RANKING_COVERAGE_START`。默认的 `kafka:9093` 与 `http://clickhouse:8123` 需要在该网络中实际可解析、可访问。

**首次切换。** 核对 `video-view-events` 的现有订阅方、分区和保留期。Worker 可按 Broker 默认值创建缺失的浏览主题和 `video-event-dlq`，另需准备 `search-events`。已有协议迁移时，将采集起点设为新协议完整生效的时间。对比同一固定窗口的新旧结果后再切换流量。本版只写 `rank:a:` 榜单，若需要按接口灰度或回切，保留独立更新的旧服务。两套已截断的 Top K 无法直接合并。

### Kubernetes 清单

在 `image-exhibition` 命名空间准备 `video-analytics` Secret，包含 `KAFKA_BOOTSTRAP_SERVERS`、`CLICKHOUSE_URL`、`CLICKHOUSE_USER` 和 `CLICKHOUSE_PASSWORD`，可按需加入 `CLICKHOUSE_INITIALIZE` 与 `RANKING_COVERAGE_START`。

- API 仅读取 Secret 中的 Kafka 地址。Worker 通过 `envFrom` 引用该 Secret，使用单副本 `Recreate` 策略，终止宽限期 60 秒。
- API 和 Worker 的内部服务分别为 `backend:8081` 与 `worker:8082`。前端使用 NodePort `30080` 和 `30443`，Nginx 负责前端路由和 API 代理。
- MongoDB、Redis 各为单副本，使用独立 PVC。当前清单中的应用运行在 Kubernetes 上，数据层仍按单实例设计。多副本和分片设计见[分布式架构文档](./README-DISTRIBUTED-CONSISTENCY.md)。

<a id="smoke"></a>

## Jenkins 部署后验证

### 1. 在部署主机上检查容器和探针

```bash
docker ps
docker logs --tail=200 backend
docker logs --tail=100 video-analytics-worker
docker logs --tail=100 frontend
curl -i http://127.0.0.1:8081/actuator/health
curl -i http://127.0.0.1:8081/actuator/health/readiness
curl -fsS http://127.0.0.1:8081/actuator/prometheus | sed -n '1,20p'
docker run --rm --network image-exhibition-net curlimages/curl:8.10.1 \
  -fsS http://worker:8082/actuator/health/readiness
```

确认 `backend`、`video-analytics-worker`、`frontend`、`mongo`、`image-exhibition-redis`、`redis-exporter`、`prometheus`、`grafana` 均在运行。健康检查应返回 HTTP 200 和 `UP`，指标端点应输出 Prometheus 文本。Jenkins 不发布 Worker 的 8082 端口，因此在应用网络内检查它。

### 2. 验证业务 API 与前端

```bash
curl -i 'http://127.0.0.1:8081/api/videos/list/all?page=0&size=10'
curl -i 'http://127.0.0.1:8081/api/videos/list/movie?page=0&size=10'
curl -i 'http://127.0.0.1:8081/api/videos/list/drama?page=0&size=10'
curl -i 'http://127.0.0.1:8081/api/videos/search?keyword=test&page=0&size=10'
curl -i http://127.0.0.1:8081/api/videos/health
curl -i 'http://127.0.0.1:8081/api/videos/rank/realtime?top=10&category=all'
```

列表为空时检查数据、审核状态和发布状态。搜索结果为空还需查看 API 日志，搜索异常也可能返回空列表。若热榜返回 503，先检查 `pending`、Worker 日志和最新统计截止时间。

使用前端实际域名验证 HTTP 和 HTTPS。下面的 `SITE_HOST` 应与证书和部署入口匹配。正常情况下返回 200 或预期的重定向。

```bash
curl -I "http://$SITE_HOST/"
curl -I "https://$SITE_HOST/rank/all"
curl -i "https://$SITE_HOST/api/videos/rank/realtime?top=10"
```

在浏览器中访问详情与排行榜，检查 `/api/` 代理、逐条上报回执和榜单刷新，确认没有跨域、混合内容、404 或 500 错误。单纯打开首页无法验证后台采集是否正常。

### 3. 验证监控服务

Jenkins 的 Prometheus 与 Grafana 端口只绑定部署主机回环地址。开发机上设置 `SERVER_HOST` 为实际 SSH 主机地址，将 `user` 换为登录用户后建立转发。

```bash
ssh -N -L 19090:127.0.0.1:9090 -L 13000:127.0.0.1:3000 "user@$SERVER_HOST"
```

打开 [Prometheus Targets](http://127.0.0.1:19090/targets) 和 [Grafana 服务概览](http://127.0.0.1:13000/d/image-exhibition)。确认四个抓取目标均正常、`redis_up` 为 1，且实时榜的 `asOf` 持续推进。概览的 HTTP 图表过滤了 Actuator 流量，访问业务接口后等待至少两次抓取再查看。

<a id="limits"></a>

## 当前架构的运行边界

- **上报与上榜之间存在延迟。** Kafka 暂不可用时，上报可返回 `retryable`。ClickHouse 或死信发送失败时，Worker 保留失败批次重试，进度检查超时则跳过算榜。读者只能在规定时效内继续使用旧版。
- **Redis 快照可以重建。** 当前榜来自明细，历史榜可优先恢复成功归档。Redis 数据缺失时先查 Worker、可用明细和归档，避免直接重置消费组或向榜单手工累加。
- **数据保留决定可恢复范围。** 本地 Kafka 配置的日志保留时间为 168 小时，无法单独支撑整月回放。ClickHouse 当前建表语句没有自动清理明细的 TTL，需要按查询负载、修订周期和磁盘预算规划保留与备份。
- **扩容前先验证一致性。** 当前直接查询 ODS，尚未引入 DWS、Flink 或历史图片 ETL。单机版本的精确去重、读副本选择和 Redis 发布保护各有边界。容量评估见[方案 A 的查询成本分析](./README-PLAN-A.md#scaling)，多节点演练见[分布式验收清单](./README-DISTRIBUTED-CONSISTENCY.md#tests)。
