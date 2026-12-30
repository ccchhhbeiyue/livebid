# livebid · 直播竞拍系统

一个基于 **Spring Boot 4 + Java 21** 的直播竞拍后端，**微服务架构**（阶段 4）：Spring Cloud Gateway 统一入口，Nacos 注册发现，OpenFeign 服务间调用，RocketMQ 平台同步事件；8 个可独立启动的服务进程。

配套：Vue 3 前端、MediaMTX（WebRTC 直播推拉流）、Prometheus / Grafana / Tempo / Loki 观测栈，以及 Docker Compose 一键容器化交付（`prod` profile 默认生效）。

## 技术栈

| 类别 | 选型 |
| --- | --- |
| 语言 / 运行时 | Java 21 |
| 框架 | Spring Boot 4.0.6 |
| 微服务 | Spring Cloud 2025.1.6（Gateway 5.0.6 / OpenFeign 5.0.4 / LoadBalancer 5.0.6）、Spring Cloud Alibaba 2025.1.0.0（Nacos 注册发现，nacos-client 3.1.1） |
| 消息 | RocketMQ 5.3.3（原生客户端 `rocketmq-client 5.3.3`） |
| 持久层 | MyBatis（XML Mapper）+ MySQL 8 |
| 数据库迁移 | Flyway（仅 livebid-user 启动时执行） |
| 缓存 / 竞拍主链路 | Redis（Lettuce）；房间事件广播走 Redis Pub/Sub |
| 连接池 | HikariCP |
| 接口文档 | springdoc 3.0.3（auction：`/v3/api-docs`；user：`/users/v3/api-docs`） |
| 构建 | Maven（多模块 Reactor） |
| 直播推拉流 | MediaMTX（WebRTC：WHIP 推流 / WHEP 拉流） |
| 可观测性 | Micrometer（指标 → Prometheus）、Micrometer Tracing + OpenTelemetry（链路 → Tempo）、OTLP 日志直推 Loki、Grafana 总览面板 |
| 部署 | Docker Compose（`observe` / `media` profile 按需）、Nginx 前端镜像 |
| 其他 | Lombok、Jakarta Validation |

## 模块结构

```
livebid
├── livebid-common       公共基础：统一返回体 Result、结果码、业务异常、配置守卫
├── livebid-api          跨服务 API 契约（查询/命令/平台同步消息 PlatformSyncMessage 等）
├── livebid-auth         JWT 共享库（签发/验签、LoginUser），user 与 gateway 共用
├── livebid-web-support  Web 公共支撑：全局异常处理、UserHeaderFilter、InternalTokenFilter、共享配置与 logback
├── livebid-remote       OpenFeign 客户端 + api 契约的 Feign 适配器 + 内部令牌拦截器
├── livebid-mq           RocketMQ 封装：LivebidMqProperties / RocketMqProducer / PlatformSyncMqPublisher
├── livebid-migration    纯资源 jar：Flyway 的 db/migration 脚本
├── livebid-gateway      网关（8080）：路由表 + 统一 JWT 鉴权 + 未匹配路由兜底 404
├── livebid-user         用户服务（8081）：注册登录、角色；唯一持有 Flyway 迁移
├── livebid-room         直播间服务（8082）：建房、开播/下播、场控、观看累计
├── livebid-auction      竞拍服务（8083）：拍品管理、出价主链路（Redis + Lua）、排行榜、落锤结算调度
├── livebid-order        订单服务（8084）：成交订单生成与状态机
├── livebid-notify       通知服务（8085）：WebSocket 推送 + Redis Pub/Sub 房间事件订阅
├── livebid-platform     平台适配服务（8086）：LivePlatformGateway 防腐层、模拟平台、回调入站（Feign 转发 room）
└── livebid-file         文件服务（8087）：上传接口与 /uploads 静态访问
```

依赖方向：业务服务只依赖 `common` / `api` / `auth` / `web-support` / `remote` / `mq`，服务之间**不直接依赖**；跨服务协作一律走 Feign（内部接口）或 RocketMQ（平台同步事件）。网关不暴露 `/internal/**`。

## 服务端口与网关路由

| 服务 | 端口 | 网关路由前缀 |
| --- | --- | --- |
| livebid-gateway | 8080 | 统一入口（无前缀） |
| livebid-user | 8081 | `/users`, `/users/**`（含 user 文档 `/users/v3/api-docs`） |
| livebid-room | 8082 | `/rooms`, `/rooms/**` |
| livebid-auction | 8083 | `/goods`, `/goods/**`；`/v3/api-docs`, `/swagger-ui/**` |
| livebid-order | 8084 | `/orders`, `/orders/**` |
| livebid-notify | 8085 | `/ws`, `/ws/**`（WebSocket，`lb:ws://`） |
| livebid-platform | 8086 | `/platform`, `/platform/**` |
| livebid-file | 8087 | `/files`, `/files/**`, `/uploads`, `/uploads/**` |

鉴权约定：

- 除白名单（注册/登录、只读 `GET /goods` / `GET /goods/**` / `GET /rooms` / `GET /rooms/**`、`/actuator/health`、`GET /actuator/prometheus`、`GET /ws/**`、`GET /v3/api-docs/**`、`GET /users/v3/api-docs`、`/swagger-ui/**`、`GET /uploads/**`、`POST /platform/callbacks/**`）外，一律需要 `Authorization: Bearer <JWT>`。
- 网关验签后注入 `X-User-Id` / `X-User-Role` 转发给业务服务；进入网关时先剥离客户端伪造的同名可信头。
- `/actuator/**` 除匿名 `health` 与只读 `GET /actuator/prometheus` 外需运营角色（role=2）。
- 服务间 Feign 调用走 `/internal/**`，须带 `X-Internal-Token`（服务侧 `InternalTokenFilter` 校验）。

## 快速开始

### 前置条件

- JDK 21+
- Maven 3.9+（全局 `mvn`；仓库未带 `mvnw` 可执行脚本）
- MySQL 8，创建数据库：

```sql
CREATE DATABASE live_bid DEFAULT CHARACTER SET utf8mb4;
```

- 基础设施容器（Docker）：Nacos（8848/9848）、RocketMQ NameServer（9876）与 Broker（10909/10911）、Redis（6379）、MediaMTX（8889，可选）
  - RocketMQ 需要存在 topic `LIVEBID_PLATFORM_SYNC`（读写队列数均为 1）
  - 本机容器名：`my-nacos`、`my-rocketmq-namesrv`、`my-rocketmq-broker`、`my-redis`、`livebid-mediamtx`
  - MediaMTX 启停：`powershell -NoProfile -ExecutionPolicy Bypass -File script\mediamtx.ps1 up|down|status`（WHIP/WHEP 8889、ICE 8189/udp、控制 API 9997）；容器 `Up` 后请确认 `docker ps` 的 `Ports` 列出现 8889 映射——映射丢失时开播会报「推流异常」，用 `down` 再 `up` 重建

### 配置环境变量

数据库凭证与密钥**不进代码仓**，全部通过环境变量注入（fail-fast）：

```powershell
# PowerShell（设置后需重启 IDE 才能读到）
[Environment]::SetEnvironmentVariable('DB_USERNAME','root','User')
[Environment]::SetEnvironmentVariable('DB_PASSWORD','<你的密码>','User')
[Environment]::SetEnvironmentVariable('JWT_SECRET','<足够长的随机串>','User')
```

可选变量：`DB_HOST`（默认 localhost）、`DB_PORT`（默认 3306）、`DB_NAME`（默认 live_bid）、`REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD`、`NACOS_ADDR`（默认 127.0.0.1:8848）、`ROCKETMQ_NAME_SERVER`（默认 127.0.0.1:9876）、`INTERNAL_TOKEN`（默认 `livebid-internal-token`）、`PLATFORM_PROVIDER`（默认 simulated；切 `douyin` 时必须同时提供 `DOUYIN_APP_ID` / `DOUYIN_APP_SECRET`，否则启动 fail-fast）、`SIMULATED_CALLBACK_SECRET`（默认 `simulated-callback-secret`）。

### 构建与启动

```powershell
mvn clean install -DskipTests
powershell -NoProfile -ExecutionPolicy Bypass -File _start.ps1   # 启动全部 8 个服务
powershell -NoProfile -ExecutionPolicy Bypass -File _stop.ps1    # 按端口 8080-8087 停止
```

- `_start.ps1 -Services user` 可只启动指定服务（多个用逗号分隔，通过 `-Command "& ... -Services a,b"` 传递）。
- Flyway 迁移由 `livebid-user` 启动时执行；`_start.ps1` 会等 user 的 `/actuator/health` 返回 200 再启动其余服务。
- 业务日志：`logs\livebid-<服务名>.log`、`logs\livebid-<服务名>-error.log`；控制台重定向：`logs\<服务名>-console*.log`。
- 冒烟回归：`script\smoke-*.ps1`（25 个脚本，全部打 `http://localhost:8080` 网关）；`_regress4.ps1` 顺序执行全部脚本并把输出与退出码写到 `logs\regress-4\`。
- ⚠ Windows PowerShell 5.1 下含中文的 `.ps1` 必须是 **UTF-8 带 BOM**，否则按 GBK 解析会出语法错误；编辑脚本后请运行 `_addbom.ps1`（只覆盖 `script\*.ps1`，根目录脚本需手工加 BOM）。

## 接口一览（统一经网关 `http://localhost:8080`）

| 域 | 方法与路径 | 说明 |
| --- | --- | --- |
| 用户 | `POST /users`、`POST /users/login` | 注册、登录；文档 `GET /users/v3/api-docs` |
| 房间 | `GET /rooms`、`POST /rooms`、`GET /rooms/{roomCode}`、`POST /rooms/{roomCode}/start`、`POST /rooms/{roomCode}/stop` | 分页、建房、详情、开播、下播 |
| 拍品 | `POST /goods`、`PUT /goods/{goodsId}`、`DELETE /goods/{goodsId}`、`GET /goods/{goodsId}`、`GET /goods?roomId=&status=`、`POST /goods/{goodsId}/start` | 增删改查、按直播间分页、开拍 |
| 竞拍 | `POST /goods/{goodsId}/bid`、`GET /goods/{goodsId}/rank`、`GET /goods/{goodsId}/live` | 出价、排行榜、竞拍实时快照；文档 `GET /v3/api-docs`、`/swagger-ui.html` |
| 订单 | `GET /orders`、`GET /orders/{orderId}`、`POST /orders/{orderId}/pay`、`POST /orders/{orderId}/cancel` | 我的订单分页、详情、支付、取消 |
| 平台 | `POST /platform/callbacks/simulated`、`GET /platform/simulated/rooms/{roomCode}`、`GET /platform/simulated/goods/{goodsId}/result` | 模拟平台回调（HMAC 验签，白名单）、诊断查询（需登录） |
| 文件 | `POST /files/upload`、`GET /uploads/**` | 上传图片/媒体，返回站内相对 URL；静态访问上传产物 |
| WebSocket | `ws://localhost:8080/ws/rooms/{roomId}` | 房间事件推送（连接确认 / 出价 / 落锤，含心跳 `ping`/`pong` 与时钟校准） |
| 内部 | `/internal/**` | 仅服务间 Feign 调用（`X-Internal-Token`），网关不暴露 |

统一返回体：

```json
{ "code": 20000, "msg": "操作成功", "data": ... }
```

`code` 为 5 位业务码，前 3 位与 HTTP 状态对齐（如 `40001` 参数错误、`40401` 资源不存在、`40400` 未知路径兜底）。

## 前端（Vue 3 + TypeScript）

```powershell
cd frontend
npm install
npm run dev      # http://localhost:5173，需网关 8080 已在运行
npm run build    # vue-tsc --noEmit && vite build
```

若 PowerShell 执行策略拦截 `npm.ps1`，改用 `npm.cmd install / run dev / run build`。

Vite dev server 代理：`/api/*` → `http://localhost:8080/*`（去掉 `/api` 前缀）、`/ws` → `ws://localhost:8080`（`ws: true`）、`/uploads/*` → `http://localhost:8080/uploads/*`。

## 部署（Docker Compose）

阶段 5-4：整套系统一键容器化交付（交付形态；本地 `_start.ps1` 开发形态保持不变。注意两套都占用 8080，切换前先停掉另一套）。

### 前置条件

- 宿主机已 `mvn package` 产出 8 个可执行 jar；前端已 `npm run build` 产出 `frontend/dist`（镜像直接 COPY 产物，不重复编译，离线可构建）
- 宿主机 MySQL 8 在跑（【节俭版】不另起 MySQL 容器，容器经 `host.docker.internal:3306` 访问），并建容器专用账号（只授权 `live_bid.*`，与本地开发 root 互不影响）：

```sql
CREATE USER IF NOT EXISTS 'livebid'@'%' IDENTIFIED BY '<DB_PASSWORD>';
GRANT ALL PRIVILEGES ON live_bid.* TO 'livebid'@'%';
FLUSH PRIVILEGES;
```

- 复制 `.env.example` 为 `.env` 并填真实凭证（`.env` 已被 `.gitignore` 忽略，真凭证不入库）

### 常用命令

```powershell
docker compose up -d --build             # 中间件(redis/nacos/rocketmq) + 8 服务 + 前端 Nginx
docker compose --profile observe up -d   # 追加观测栈 Prometheus/Grafana/Tempo/Loki（9090/3000/3200/3100）
docker compose --profile media up -d     # 追加 MediaMTX 直播流服务器（容器 livebid-mediamtx-compose，8889/8189udp/9997，可选）
docker compose down                      # 停并删容器/网络（命名卷保留）
```

- 后端镜像共用根 `Dockerfile`（`eclipse-temurin:21-jre` + Boot 4 `tools extract --layers` 分层，`JAR_FILE` 由 compose 的 build-args 传入，非 root 运行）；前端 `frontend/Dockerfile`（nginx:alpine + `frontend/nginx.conf` 反代）
- 入口：前端 `http://localhost/`（Nginx 静态页 + `/api`、`/ws`、`/uploads` 反代网关）；网关 `http://localhost:8080`。只有网关与前端 80 映射到宿主机，其余 7 个业务服务仅在 compose 网络内（Prometheus 按服务名抓取）
- 数据库：空库起 MySQL 时由 `livebid-user` 的 Flyway 自动建表；`livebid-user` 健康后其余服务才启动（compose `depends_on: condition: service_healthy`）
- profile：`SPRING_PROFILES_ACTIVE` 默认 `prod`——关 springdoc 文档（`/v3/api-docs` 404 属预期）、health 不透出组件详情、日志只打 stdout（`docker compose logs -f livebid-user` 查看；默认开发形态仍写 `logs\livebid-<svc>.log`）
- OTLP 开关：`OTLP_TRACING_ENABLED` / `OTLP_LOGS_ENABLED` 默认 false；起 observe profile 验证观测时在 shell 里置 true 再 `up`（compose 检测 env 变化会重建服务；端点固定指向 `http://tempo:4318/v1/traces` 与 `http://loki:3100/otlp/v1/logs`）
- 冒烟脚本对两种形态通用：全部打 `http://localhost:8080`；读取 Redis 的脚本自动探测容器名（`livebid-redis` / `my-redis`，可用 `LIVEBID_REDIS_CONTAINER` 覆盖）
- 观测配置差异：`infra/observe/prometheus/prometheus.yml` 的 8 个 target 已改为 compose 服务名（如 `livebid-user:8081`），由 observe profile 内的 Prometheus 抓取；本地 `_start.ps1` 形态不再使用这份 target（本地做观测验证可临时改回 `host.docker.internal:<端口>`）
- 内存（节俭版）：每服务 `-Xmx` 160m~192m + `mem_limit` 384m/448m；中间件 Nacos 1024m / RocketMQ Broker 768m / NameServer 448m / Redis 128m；MySQL 用宿主进程不占容器内存
- 停止时注意：`docker compose down` 默认只删默认 profile 的容器，带 `--profile observe/media` 启过的需 `docker compose --profile observe --profile media down` 才会全部清理

## 可观测性（指标、链路追踪与日志）

阶段 5-1：8 个服务均接入 Micrometer + Prometheus 端点（`/actuator/prometheus`）。Prometheus 直抓各服务端口（网关仅放行匿名 `GET /actuator/prometheus`，其余 `/actuator/**` 仍要求运营角色）。

- 出价：`livebid_bid_requests_total{result=accepted|rejected, reason=...}`、`livebid_bid_duration_seconds`（直方图）
- 落锤：`livebid_settle_total{result=sold|unsold}`、`livebid_settle_lag_seconds`（直方图，调度滞后）
- WebSocket：`livebid_ws_sessions`（在线连接数）、`livebid_ws_rooms`（活跃房间数）
- MQ：`livebid_mq_publish_total{topic,result}`、`livebid_mq_publish_duration_seconds`、`livebid_mq_consume_total{topic,group,result}`、`livebid_mq_consumer_lag{topic,group}`（消费堆积）
- HTTP / Feign：`http_server_requests_seconds`、`http_client_requests_seconds{clientName,...}`（`feign-micrometer`），以及 JVM / HikariCP 默认指标
- 观测配置：`infra/observe/prometheus/prometheus.yml`（8 个 target）、`infra/observe/grafana/provisioning/`（数据源）、`infra/observe/grafana/dashboards/livebid-overview.json`（23 面板总览，含 Tempo 最近链路表）

阶段 5-2：接入 Micrometer Tracing + OpenTelemetry 桥，OTLP HTTP 导出到 Tempo（`infra/observe/tempo/tempo.yml`），Grafana Tempo 数据源 uid=`tempo`。

- 跨服务传播：Gateway 自动透传 W3C `traceparent` → Feign `RequestInterceptor` 注入请求头（auction → user/room 等）→ RocketMQ 消息属性携带 trace 上下文（`<topic> publish` 与 `<topic> process` span 父子相接，覆盖 room/auction → platform）
- 日志关联：每行日志自动带 `[traceId-spanId]`（Boot 4 `%correlationId`，读 MDC），日志中 traceId 与 Tempo 里同一 trace 一一对应
- 开关（节俭版）：本地观测栈不常驻，**默认关闭 OTLP 导出**（`OTLP_TRACING_ENABLED=false`，避免无 Tempo 时 error 日志刷 `Connection refused`）；验证链路或 5-4 compose 部署时设 `OTLP_TRACING_ENABLED=true`。`OTLP_TRACES_ENDPOINT` 默认 `http://localhost:4318/v1/traces`；`TRACING_SAMPLING_PROBABILITY` 默认 1.0（全量采样）。关闭导出不影响日志里的 traceId/spanId 与 traceparent 传播
- 观测配置：`infra/observe/tempo/tempo.yml`（Tempo 3.0 单进程 + 本地存储 + OTLP HTTP 4318/查询 3200）、`infra/observe/grafana/provisioning/datasources/tempo.yml`（uid=`tempo`，含 tracesToMetrics 联动 Prometheus）

阶段 5-3：集中日志——Boot 4 OTLP 日志直推 Loki（`/otlp/v1/logs`），**不引 Promtail/Alloy**（节俭版只加 Loki 一个容器，observe profile 按需启）；Grafana Loki 数据源 uid=`loki`。

- 直推链路：`OtlpLoggingConfig`（web-support 7 个服务共用 + gateway 各一份）在 `OTLP_LOGS_ENABLED=true` 时程序化给 root logger 挂 `OpenTelemetryAppender` 并 `install(OpenTelemetry)`；默认关（false）不挂 appender，零开销、无 Loki 时不会刷导出错误
- Loki 侧映射（Loki 3.x 默认，无需配）：资源属性 `service.name` → 索引标签 `service_name`（按服务过滤 `{service_name="livebid-auction"}`）；`trace_id`/`span_id`/`severity_text` 等 → 结构化元数据（`| trace_id="..."` 跨服务检索、`| severity_text="WARN"` 按级别过滤，不增加流基数）
- Grafana 双向联动：Loki 数据源 `derivedFields`（label 取 `trace_id` → 一键跳 Tempo 看同一条链路）；Tempo `tracesToLogsV2`（span 详情按 trace_id 查 Loki）；注意 provisioning 里 `${__value.raw}` 要写 `$${__value.raw}`（`$` 会被当环境变量吃掉）
- 开关：`OTLP_LOGS_ENABLED` 默认 false（与 5-2 追踪同策略）；`OTLP_LOGS_ENDPOINT` 默认 `http://localhost:3100/otlp/v1/logs`
- 观测配置：`infra/observe/loki/loki.yml`（Loki 3.x 单进程 + 文件系统存储 + `allow_structured_metadata: true`）、`infra/observe/grafana/provisioning/datasources/loki.yml`（uid=`loki`，含 derivedFields）

## 开发进度

- [x] 阶段 0：多模块骨架、统一返回体与全局异常处理、Flyway 接入、配置守卫、可观测性与接口文档
- [x] 阶段 1：核心业务——注册登录与 JWT 鉴权、直播间生命周期、拍品管理、出价主链路（Redis + Lua 原子出价）、排行榜、WebSocket 实时推送、防绝杀与落锤结算调度、订单生成与状态机、Vue 3 前端
- [x] 阶段 2：模拟器与并发压测（出价并发、排名并发、WebSocket 扇出与探测工具）
- [x] 阶段 3：真实直播平台对接——统一时钟对齐（后端 + 前端）、`LivePlatformGateway` 防腐层（抖音适配器插槽）、模拟平台适配器（状态驱动 / HMAC 回调验签防重放幂等 / 直播竞拍联动）
- [x] 阶段 4：微服务拆分——8 服务独立进程（Nacos 注册发现）、Gateway 统一鉴权与路由、OpenFeign 内部接口（`/internal/**` + 内部令牌）、RocketMQ 平台同步事件（`LIVEBID_PLATFORM_SYNC`）、25/25 冒烟脚本全绿
- [x] 阶段 5：可观测性与交付（5-1 指标接入、5-2 链路追踪、5-3 集中日志、5-4 容器化与 Docker Compose 交付）
- [ ] 阶段 5 计划内收尾待做：5-5 告警 provisioning、5-6 门禁（后端 `mvn test` + 前端 `npm run build` + BOM 检查 + 冒烟回归）

## 项目约定

- 分层职责：controller 只做参数接收与结果封装，service 承载业务规则与事务，mapper 只做数据访问
- 金额一律 `BigDecimal`，比较用 `compareTo`
- 构造器注入 + `final` 字段，不使用字段注入
- 已执行的 Flyway 脚本不可修改，变更只能追加新版本
- 跨服务契约只放在 `livebid-api`；业务服务之间不直接互相依赖

## License

个人学习项目，暂未指定开源协议。
