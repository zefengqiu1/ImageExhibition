# Video Exhibition

Video Exhibition 是一个视频展示、搜索、热榜和用户行为埋点服务。后端基于 Spring Boot，对外提供视频列表、详情、搜索、管理、热榜和埋点 API；前端通过 Jenkins 构建后以 Nginx 容器部署。

API 与 `video-analytics-worker` 使用同一个 Spring Boot 镜像，分别启用 `prod-lite` 和 `worker`。MongoDB 管理视频，Kafka 传递浏览事件，ClickHouse 计算排名，Redis 提供快照。Prometheus 每 15 秒采集 API、Worker、Redis Exporter 和自身的指标。

## 项目要点

- 视频数据展示：从 MongoDB 读取视频记录，支持分页、排序和多条件过滤。
- 视频详情接口：按视频 ID 获取公开视频详情。
- 视频搜索：优先使用 Elasticsearch；未启用搜索服务时回退到 MongoDB 查询。
- 视频管理：支持后台分页查询、创建、更新、删除、审核和发布状态管理。
- 视频热榜由 Worker 按事件时间计算，提供近 5 分钟、今日、本周、本月和历史周月榜。
- 埋点接口逐条确认 Kafka 发送结果，浏览和搜索各用独立主题。
- 可观测性：集成 Spring Boot Actuator、Micrometer 和 Prometheus 指标暴露。
- Jenkins 部署 API、Worker、前端、MongoDB、Redis 和监控，连接指定的 Kafka 与 ClickHouse。

## 系统架构

```text
React → API (8081) → MongoDB / Elasticsearch
          │
          ├─ 浏览写入 → Kafka (video-view-events)
          │                  ↓
          │           Worker (8082)
          │           Collector → ClickHouse ODS
          │           Rank Job  ← ClickHouse ODS / ADS
          │                  ↓
          └─ 热榜读取 → Redis (rank:a:*) → MongoDB 批量核验可见性
```

### 核心链路

视频展示链路：

```text
Frontend video list/detail
  -> GET /api/videos/list/{category} 或 GET /api/videos/{id}
  -> VideoDataService
  -> MongoDB videoData collection
```

视频搜索链路：

```text
Frontend search
  -> GET /api/videos/search
  -> VideoSearchService 或 VideoDataService
  -> Elasticsearch 或 MongoDB
```

视频浏览埋点链路：

```text
Frontend track event
  -> POST /api/analytics/track
  -> AnalyticsController 核验视频和分类
  -> VideoViewEventProducer 发送到 video-view-events 并等待确认
  -> video-collector-group 批量写入 ClickHouse
  -> RankJobs 定时算榜并切换 Redis 快照
```

后台管理链路：

```text
Admin console
  -> /api/admin/videos
  -> VideoDataService
  -> MongoDB videoData collection
```

## 技术栈

### 后端与基础框架

- Java 17
- Spring Boot 3.4.5
- Spring Web
- Spring Data MongoDB
- Spring Data Redis
- Spring Kafka
- Spring Boot Actuator
- Lombok

### 数据存储与中间件

- MongoDB：存储视频标题、封面、分类、地区、语言、年份、清晰度、状态、审核状态、发布状态等数据。
- Redis：存储视频实时、日、周、月热榜。
- Elasticsearch 8.14 Java Client：提供视频全文检索和搜索日志能力。
- Kafka 传递浏览和搜索事件。
- ClickHouse 通过 HTTP 批量写入浏览明细，保存任务记录和封榜快照。
- Zookeeper：当前 Compose 中 Kafka 依赖的协调服务。

### 工程与部署

- Maven：项目构建与依赖管理。
- Docker：后端与前端服务镜像构建。
- Docker Compose：本地编排 MongoDB、Redis、Redis Exporter、Prometheus、Grafana、Kafka、Zookeeper、ClickHouse 和 Worker。
- Micrometer + Prometheus：应用指标采集。
- JUnit 5 + Mockito：单元测试相关依赖。
- Apache HttpClient 5：HTTP 客户端能力。

## 目录结构

```text
.
├── Dockerfile
├── Jenkinsfile
├── docker-compose.yml
├── dw_schema.sql           # Worker 可重复执行的三张视频表 DDL
├── pom.xml
├── deploy
│   ├── grafana             # 数据源和看板
│   ├── worker.sh           # Jenkins 部署独立采集和排行进程
│   ├── monitoring.sh       # Jenkins 部署监控
│   ├── check-monitoring.sh # 验证抓取结果
│   └── prometheus
│       ├── prometheus.yml
│       └── video-alerts.yml
├── src
│   ├── main
│   │   ├── java/com/worker1/ranking   # shared 协议、Redis 快照和 worker 实现
│   │   ├── java/com/worker1/worker1
│   │   │   ├── config        # Elasticsearch、RestTemplate 等配置
│   │   │   ├── controller    # 视频、热榜、埋点、管理 API
│   │   │   ├── model         # API DTO 与搜索分页模型
│   │   │   ├── service       # 视频、搜索、热榜等业务服务
│   │   │   └── store         # MongoDB Repository 与文档模型
│   │   └── resources
│   │       ├── application.properties
│   │       ├── application-prod-lite.properties
│   │       ├── application-worker.properties
│   │       └── ranking       # Redis 发布脚本
│   └── test
│       └── java/com/worker1/worker1
└── video_exhibition       # 前端项目
```

## 核心数据模型

公开视频数据模型为 `VideoData`，管理端数据模型为 `VideoManageData`，MongoDB collection 为 `videoData`。

主要字段：

- `id`：视频 ID。
- `title`：标题。
- `description`：简介。
- 封面地址：用于列表和详情页展示视频封面。
- `videoUrl`：视频播放地址，管理端模型字段。
- `category`：分类，例如 `movie`、`drama`、`variety`。
- `type`：类型。
- `region`：地区。
- `language`：语言。
- `year`：年份。
- `quality`：清晰度。
- `status`：业务状态。
- `auditStatus`：审核状态，支持 `pending`、`approved`、`rejected`。
- `publishStatus`：发布状态，支持 `draft`、`published`、`offline`。
- `createdAt`、`updatedAt`、`reviewedAt`：时间字段。

`VideoManageData` 定义了分类过滤、创建时间和公开数据查询相关复合索引，用于支撑列表筛选和排序。

## 热榜设计

本次实现范围见[方案 A](README-PLAN-A.md)。详情请求成功记一次 PV。前端每次访问生成一个 UUID，重试保留 ID 和发生时间。API 校验公开视频并使用库中分类。Worker 对相同 ID 的视频、事件时间和分类做一致性检查，冲突项送 `video-event-dlq`。旧版 `VIEW`、`BATCH_VIEW` 和嵌套消息只记录指标。存储故障会重试整个批次，落库和死信发送都确认后才提交位点。

| 榜型 | 上海时区统计范围 | 刷新间隔 | 标记延迟 / 暂停展示 |
|---|---|---|---|
| realtime | 截止时间前 300 秒 | 10 秒 | 30 秒 / 60 秒 |
| daily | 当天零点起 | 1 分钟 | 3 分钟 / 6 分钟 |
| weekly | ISO 周一零点起 | 5 分钟 | 15 分钟 / 30 分钟 |
| monthly | 当月 1 日零点起 | 10 分钟 | 30 分钟 / 60 分钟 |

- 统计采用左闭右开区间，预留 5 秒再取对齐的截止点。日周月任务错峰执行。先固定各 Kafka 分区的末端位点，采集进度追上后再查明细。没有浏览的健康周期也会发布空榜。
- `dw_ods.ods_video_view_event` 保留每次投递的来源。一次查询用 `uniqExact(event_id)` 合并重复浏览，生成总榜、电影、剧集和综艺榜，各保留 1000 个候选。同分按视频 ID 降序。未识别分类只进总榜。
- `rank:a:{rt}:head`、`rank:a:{day-20270101}:head`、`rank:a:{week-2026-W53}:head`、`rank:a:{month-202701}:head` 指向对应周期的版本。先写本版四个 ZSet 的绝对分值，Lua 校验租约、版本和条数后切换。旧版保留 120 秒。
- 接口批量核验审核通过且已发布的视频，隐藏内容按原顺序补位。响应时间为 Unix 毫秒。`stale` 标识延迟，`partial` 与 `coverageStart` 标明首次采集不满一个周期的情况。有效空榜返回 200 和空数组，生成中或不可用返回 503 和 `Retry-After`。
- `dw_ads.rank_run` 记录任务结果。已结束周期在 `dw_ads.ads_video_rank` 归档，封榜及结束后约 10 分钟、1 小时、24 小时检查修订。历史请求未命中时合并到 `rank:a:history:pending`，Worker 优先恢复最近成功版本。超出自动检查范围的补录可执行 `docker compose exec redis redis-cli ZADD rank:a:history:pending NX 0 repair:MONTHLY:202612`，按需替换为 `WEEKLY:2026-W53` 或 `DAILY:20261231`。只支持已结束周期。
- 本期使用一个 Worker、一个消费者线程和独立调度线程池。跨批 ID 冲突校验依赖单写入者，部署时保持单副本，避免两个消费者并行首次写入同一 ID。`RANKING_ENABLED=false` 可暂停算榜并继续采集。

## 主要 API

### 视频列表与详情

- `GET /api/videos/list/{category}`：分页获取公开视频列表。
- `GET /api/videos/{id}`：获取公开视频详情。

常用查询参数：

- `page`：页码，默认 `0`。
- `size`：每页数量，默认 `10`。
- `sortBy`：排序字段，默认 `createdAt`。
- `sortDir`：排序方向，默认 `desc`。
- `type`：类型过滤。
- `region`：地区过滤。
- `language`：语言过滤。
- `year`：年份过滤。
- `quality`：清晰度过滤。
- `status`：状态过滤。

### 视频搜索

- `GET /api/videos/search`：搜索视频。
- `GET /api/videos/health`：视频搜索服务健康检查。

搜索参数：

- `keyword`：搜索关键词。
- `page`：页码，默认 `0`。
- `size`：每页数量，默认 `10`。

### 视频热榜

- `GET /api/videos/rank/realtime`：实时热榜。
- `GET /api/videos/rank/daily`：日榜。
- `GET /api/videos/rank/weekly`：当前周榜。
- `GET /api/videos/rank/weekly/history?week=YYYY-Www`：历史周榜。
- `GET /api/videos/rank/monthly`：当前月榜。
- `GET /api/videos/rank/monthly/history?month=yyyyMM`：历史月榜。
- `GET /api/videos/rank/all`：一次性获取实时、日、周、月榜。

常用参数：

- `top` 取 1 到 100，默认 `10`。
- `category`：分类过滤，默认 `all`，支持 `movie`、`drama`、`variety`、`all`。

### 视频管理

- `GET /api/admin/videos`：分页查询管理端视频列表。
- `POST /api/admin/videos`：创建视频。
- `PUT /api/admin/videos/{id}`：更新视频。
- `DELETE /api/admin/videos/{id}`：删除视频。
- `PATCH /api/admin/videos/{id}/audit`：更新审核状态。
- `PATCH /api/admin/videos/{id}/publish`：更新发布状态。

管理端查询参数除公开视频列表参数外，还支持：

- `auditStatus`：审核状态过滤。
- `publishStatus`：发布状态过滤。

### 埋点

- `POST /api/analytics/track`：批量接收前端用户行为事件。

支持的事件类型：

- `video_view` 必须提供 UUID 格式 `eventId`、`videoId` 和 Unix 毫秒 `timestamp`。时间允许过去 24 小时至未来 30 秒，单批 1 至 100 条。Kafka 消息采用顶层 `eventVersion=1`，Key 为视频 ID，浏览消息省略用户信息。
- `search` 继续向 `search-events` 发送 `userInfo/event`，保留会话 Key。
- `results` 按下标返回 `accepted`、`retryable` 或 `rejected`。HTTP 200 可能包含部分失败。只重试未确认项，保持原 ID 和时间。页面内最多重试 5 次，离开页面时队列采用尽力发送。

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

联调时替换为当前时间、每次逻辑访问独有的 UUID 和已经发布的视频 ID。

### MongoDB 索引管理

- `POST /api/index/create`：创建单字段或复合索引。
- `DELETE /api/index/delete`：删除指定索引。
- `GET /api/index/list`：查看集合索引。

## 本地运行

### 本地启动方案 A

使用 JDK 17、Maven Wrapper、Docker 和 Docker Compose v2。在仓库根目录执行以下命令。首次启动前将 `GRAFANA_ADMIN_PASSWORD` 写入本地 `.env`，此文件不提交到 Git。如果本机 3000 端口已占用，可在该文件另起一行设置 `GRAFANA_PORT=3001`。

```bash
if [ ! -e .env ]; then
  (umask 077 && echo "GRAFANA_ADMIN_PASSWORD=$(openssl rand -hex 20)" > .env)
fi
if ! grep -q '^CLICKHOUSE_PASSWORD=' .env; then
  echo "CLICKHOUSE_PASSWORD=$(openssl rand -hex 20)" >> .env
fi
./mvnw clean package
docker compose up -d --build mongo redis kafka clickhouse worker redis-exporter prometheus grafana
```

首次使用空 MongoDB 卷时，等 MongoDB 就绪后初始化单节点副本集。已有副本集跳过这一步。

```bash
docker compose exec mongo mongosh --eval 'rs.initiate({_id:"rs0",members:[{_id:0,host:"localhost:27017"}]})'
```

在宿主机启动后端，保持 8081 端口可从 Docker 访问。

```bash
REDIS_HOST=127.0.0.1 MONGO_URI='mongodb://127.0.0.1:27017/imageurl?directConnection=true' \
  KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:9092 SPRING_PROFILES_ACTIVE=prod-lite \
  java -jar target/imageExhibition-0.0.1-SNAPSHOT.jar
```

- Worker 就绪检查 <http://localhost:8082/actuator/health/readiness>。首次启动时会执行打包在 JAR 里的 `dw_schema.sql`。已有表需核对列和索引，禁用自动建表可设置 `CLICKHOUSE_INITIALIZE=false`。脚本中没有删除旧表或旧数据的操作。
- 后端健康检查 <http://localhost:8081/actuator/health>，热榜 <http://localhost:8081/api/videos/rank/all>。
- Prometheus 目标列表 <http://localhost:9090/targets>。Compose 通过 `host-gateway` 将 `backend` 指向宿主机。后端未启动时该目标显示 DOWN。
- Grafana 服务概览 <http://localhost:3000/d/image-exhibition>。如果设置了 `GRAFANA_PORT`，按实际端口访问。初始用户名为 `admin`，初始密码取自 `.env`。已有数据卷沿用原密码。
- [Spring Boot 3.x Statistics](http://localhost:3000/d/image-exhibition-spring-boot) 基于 [Grafana 20727 第 1 版](https://grafana.com/grafana/dashboards/20727-spring-boot-3-x-statistics/)，自动加载到 `Image Exhibition` 目录。项目版使用 MongoDB 连接池指标，保留手动导入版的独立 UID。Prometheus 为后端添加 `application=worker1` 和 `namespace=image-exhibition` 标签。修改应用名时请同步更新 `deploy/prometheus/prometheus.yml`。
- Redis、ClickHouse 和 MongoDB 使用项目独立数据卷。Kafka 与 ZooKeeper 需保留原有数据挂载。短暂停机使用 `docker compose stop`，重启使用 `docker compose start`。修改监控配置后重启 Prometheus 和 Grafana。

如需全文搜索，可另行启动 Elasticsearch，然后使用默认配置运行 `./mvnw spring-boot:run`。只在宿主机调试 Worker 时，先停止 Compose 的 Worker，设置 `CLICKHOUSE_USER=analytics`、对应的 `CLICKHOUSE_PASSWORD` 和 `SPRING_PROFILES_ACTIVE=worker`，再运行同一 JAR。

### 自动化验证

常规测试用 `./mvnw test` 和 `cd video_exhibition && CI=true npm test -- --watchAll=false --runInBand`。前端需先安装锁文件中的依赖。

本地 Compose 的 Redis 和 ClickHouse 就绪后，可单独运行以下集成测试。它用内联数据执行方案 A 第 12 节的九行样例，并在随机命名的临时 Redis 键上验证发布保护和回收。测试结束后只清理自己创建的键。

```bash
TEST_REDIS_PORT=6379 TEST_CLICKHOUSE_PORT=8123 CLICKHOUSE_USER=analytics \
  CLICKHOUSE_PASSWORD="$(sed -n 's/^CLICKHOUSE_PASSWORD=//p' .env)" \
  ./mvnw -Dtest=RankPipelineIT test
```

### 打包

```bash
./mvnw clean package
```

生成的 JAR 默认位于 `target` 目录。宿主机调试时先停掉使用该文件的进程，或从独立副本启动，避免重新打包时覆盖正在使用的文件。

### 构建 Docker 镜像

```bash
docker build -t video-exhibition-backend .
```

## 关键配置

配置文件位于 `src/main/resources/application.properties`。

当前默认配置：

- 后端端口：`server.port=8081`
- Redis：`localhost:6379`
- Elasticsearch：`localhost:9200`
- API 和 Worker 共用 `KAFKA_BOOTSTRAP_SERVERS`，宿主机默认 `localhost:9092`，Compose 内部使用 `kafka:9093`。
- Worker 在 8082 提供 Actuator。`CLICKHOUSE_URL` 默认 `http://localhost:8123`。Compose 使用 `analytics` 账号和 `.env` 中的密码。
- Actuator 暴露：`management.endpoints.web.exposure.include=health,info,prometheus`
- Prometheus 指标：`/actuator/prometheus`

### Jenkins 线上配置

Jenkins 流水线使用 `SPRING_PROFILES_ACTIVE=prod-lite` 启动后端容器，对应配置文件为 `src/main/resources/application-prod-lite.properties`。

`prod-lite` 关键行为：

- 后端端口：`8081`。
- MongoDB 地址通过环境变量 `MONGO_URI` 注入。
- Actuator 只暴露 `health`、`info`、`prometheus`。
- Elasticsearch 健康检查关闭。
- Redis 默认地址为 `redis:6379`，支持 `REDIS_HOST`、`SPRING_DATA_REDIS_PORT`、`REDIS_PASSWORD`。Jenkins 使用内部网络和 AOF 数据卷，不发布 Redis 和 Exporter 端口。
- Elasticsearch 关闭。Kafka 连接由 Jenkins 参数 `KAFKA_BOOTSTRAP_SERVERS` 提供。`/actuator/health/readiness` 只检查业务就绪状态和 MongoDB，完整健康检查保留 Redis 状态。

**首次发布** 先确认 API 和 Worker 在 `image-exhibition-net` 能访问同一个 Kafka，Worker 能访问指定的 ClickHouse。Jenkins 不会另建 Kafka 集群或迁移既有主题。核对 `video-view-events` 的保留期和其他订阅方，准备 `video-event-dlq` 及 `search-events`。Worker 会尝试按 Broker 默认值创建前两个缺失的主题。新增 Secret text 凭据 `clickhouse-password`，填写 `CLICKHOUSE_URL`、`CLICKHOUSE_USER` 和 `CLICKHOUSE_INITIALIZE` 构建参数。DDL 已由运维执行时关闭初始化即可。

Jenkins 先部署采集进程，再替换 API 和前端。切换旧部署时显式设置 `RANKING_COVERAGE_START` 为所有生产实例完成协议切换的 UTC 时间，例如 `2026-12-31T16:00:00Z`。新环境留空会使用首次 Worker 启动时刻，重启从成功运行记录恢复。第一版需等到下一次截止点，月榜最长约 10 分钟。生产切换前对比固定窗口的新旧结果。此版本只写 `rank:a:`，不更新旧榜。分榜灰度或回切需保留仍在独立更新的旧服务，并在上游按路径分流。不要合并两份已截断的 Top K。

首次部署前在 Jenkins 中新增类型为 Secret text、ID 为 `grafana-admin-password` 的凭据。该值只用于新 Grafana 数据库的管理员初始化。首次从旧版迁移前请备份 Grafana 和 Prometheus 数据卷并核对镜像版本，避免降级。流水线会重建监控容器，复用原来的 `grafana_data` 卷和已有的 Prometheus 数据卷，并复制本次构建的配置。

Kubernetes 使用 `deployment.yaml`。在 `image-exhibition` 命名空间准备 `video-analytics` Secret，包含 `KAFKA_BOOTSTRAP_SERVERS`、`CLICKHOUSE_URL`、`CLICKHOUSE_USER` 和 `CLICKHOUSE_PASSWORD`，可选 `CLICKHOUSE_INITIALIZE` 和 `RANKING_COVERAGE_START`。API 只读 Kafka 地址。Worker 采用单副本 Recreate 策略。

## Jenkins 部署后验证

以下命令中的服务器地址以当前 `Jenkinsfile` 中的 `SERVER_HOST=192.210.161.144` 为例。如果服务器地址变更，请替换为实际地址。

### 1. 检查容器状态

在部署服务器上执行：

```bash
docker ps
docker logs --tail=200 backend
docker logs --tail=100 video-analytics-worker
docker logs --tail=100 frontend
```

确认以下容器处于运行状态：

- `backend`
- `video-analytics-worker`
- `frontend`
- `mongo`
- `image-exhibition-redis`
- `redis-exporter`
- `prometheus`
- `grafana`

重点检查 `backend` 日志中是否有 Spring Boot 启动成功、MongoDB 连接异常或端口占用错误。

### 2. 验证后端健康检查

```bash
curl -i http://192.210.161.144:8081/actuator/health
```

预期返回 `200`，响应体包含：

```json
{"status":"UP"}
```

### 3. 验证 Prometheus 指标

```bash
curl -i http://192.210.161.144:8081/actuator/prometheus
```

预期返回 `200`，并能看到 JVM、HTTP、Spring 等指标文本。

### 4. 验证前端访问

```bash
curl -I http://192.210.161.144
curl -I https://192.210.161.144
```

预期返回 `200`、`301` 或 `302`。如果浏览器中页面能正常加载，还需要打开开发者工具检查 API 请求是否指向正确的后端地址，并确认没有 CORS、404、500 或 Mixed Content 错误。

### 5. 验证基础业务接口

```bash
curl "http://192.210.161.144:8081/api/videos/list/all?page=0&size=10"
curl "http://192.210.161.144:8081/api/videos/list/movie?page=0&size=10"
curl "http://192.210.161.144:8081/api/videos/list/drama?page=0&size=10"
curl "http://192.210.161.144:8081/api/videos/search?keyword=test&page=0&size=10"
curl "http://192.210.161.144:8081/api/videos/health"
```

如果接口返回 `200` 且数据为空，通常表示服务链路可用但 MongoDB 中暂无对应数据。如果返回 `500`，优先查看后端日志：

```bash
docker logs --tail=300 backend
```

### 6. 验证监控服务

监控端口只绑定部署主机的回环地址。可用 SSH 转发到开发机上未占用的端口。

```bash
ssh -N -L 19090:127.0.0.1:9090 -L 13000:127.0.0.1:3000 user@192.210.161.144
```

打开 [Prometheus](http://127.0.0.1:19090/targets) 和 [Grafana 服务概览](http://127.0.0.1:13000/d/image-exhibition)。Prometheus 中 `up{job="backend"}`、`up{job="video-analytics-worker"}`、`up{job="redis"}` 和 `redis_up{job="redis"}` 均应为 1。如果采集器在线但 `redis_up` 为 0，检查 Exporter 到 Redis 的连接。HTTP 图表过滤了 Actuator 流量，可以访问热榜接口产生样本，等待至少两次采集后查看。

排行榜指标可在 Prometheus 查询 `video_collector_lag`、`video_collector_records_total`、`time() - video_rank_asof_seconds`、`video_rank_run_seconds_count` 和 `video_clickhouse_read_bytes_total`。告警规则在 `deploy/prometheus/video-alerts.yml`，通过 Prometheus 的 Alerts 页面查看。外部通知需另接 Alertmanager。

## 注意事项

- 本地 MongoDB 默认 URI 带有 `replicaSet=rs0`，如果本地 MongoDB 未配置副本集，需要修改连接串或初始化副本集。
- Kafka 暂时不可用时，API 会返回 `retryable`。ClickHouse 不可用时保留消费进度并重试。Redis 丢失可从 ClickHouse 重建，避免手工重置消费组。
- 第一版直接查询 ODS，未引入 DWS、Flink 或历史图片 ETL。生产部署前需确定明细保留期、磁盘容量、目标流量和故障恢复要求。
