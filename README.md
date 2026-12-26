# livebid · 直播竞拍系统

一个基于 **Spring Boot 4 + Java 21** 的直播竞拍后端，**微服务架构**（阶段 4）：Spring Cloud Gateway 统一入口，Nacos 注册发现，OpenFeign 服务间调用，RocketMQ 平台同步事件；8 个可独立启动的服务进程。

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

- 除白名单（注册/登录、只读 `GET /goods` / `GET /rooms`、`/actuator/health`、`/ws/**`、`/v3/api-docs/**`、`/users/v3/api-docs`、`GET /uploads/**`、`POST /platform/callbacks/**` 等）外，一律需要 `Authorization: Bearer <JWT>`。
- 网关验签后注入 `X-User-Id` / `X-User-Role` 转发给业务服务；进入网关时先剥离客户端伪造的同名可信头。
- `/actuator/**`（health 除外）需运营角色（role=2）。
- 服务间 Feign 调用走 `/internal/**`，须带 `X-Internal-Token`（服务侧 `InternalTokenFilter` 校验）。

## 快速开始

### 前置条件

- JDK 21+
- Maven 3.9+（也可直接用仓库自带的 `mvnw`）
- MySQL 8，创建数据库：

```sql
CREATE DATABASE live_bid DEFAULT CHARACTER SET utf8mb4;
```

- 基础设施容器（Docker）：Nacos（8848/9848）、RocketMQ NameServer（9876）与 Broker（10909/10911）、Redis（6379）、MediaMTX（8889，可选）
  - RocketMQ 需要存在 topic `LIVEBID_PLATFORM_SYNC`（读写队列数均为 1）
  - 本机容器名：`my-nacos`、`my-rocketmq-namesrv`、`my-rocketmq-broker`、`my-redis`、`livebid-mediamtx`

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
.\mvnw clean install -DskipTests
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
| WebSocket | `ws://localhost:8080/ws?roomId={roomId}` | 房间事件推送（连接确认 / 出价 / 落锤，含心跳 `ping`/`pong`） |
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

Vite dev server 代理：`/api/*` → `http://localhost:8080/*`（去掉 `/api` 前缀）、`/ws` → `ws://localhost:8080`（`ws: true`）、`/uploads/*` → `http://localhost:8080/uploads/*`。

## 开发进度

- [x] 阶段 0：多模块骨架、统一返回体与全局异常处理、Flyway 接入、配置守卫、可观测性与接口文档
- [x] 阶段 1：核心业务——注册登录与 JWT 鉴权、直播间生命周期、拍品管理、出价主链路（Redis + Lua 原子出价）、排行榜、WebSocket 实时推送、防绝杀与落锤结算调度、订单生成与状态机、Vue 3 前端
- [x] 阶段 2：模拟器与并发压测（出价并发、排名并发、WebSocket 扇出与探测工具）
- [x] 阶段 3：真实直播平台对接——统一时钟对齐（后端 + 前端）、`LivePlatformGateway` 防腐层（抖音适配器插槽）、模拟平台适配器（状态驱动 / HMAC 回调验签防重放幂等 / 直播竞拍联动）
- [x] 阶段 4：微服务拆分——8 服务独立进程（Nacos 注册发现）、Gateway 统一鉴权与路由、OpenFeign 内部接口（`/internal/**` + 内部令牌）、RocketMQ 平台同步事件（`LIVEBID_PLATFORM_SYNC`）、25/25 冒烟脚本全绿
- [ ] 阶段 5：可观测性与交付

## 项目约定

- 分层职责：controller 只做参数接收与结果封装，service 承载业务规则与事务，mapper 只做数据访问
- 金额一律 `BigDecimal`，比较用 `compareTo`
- 构造器注入 + `final` 字段，不使用字段注入
- 已执行的 Flyway 脚本不可修改，变更只能追加新版本
- 跨服务契约只放在 `livebid-api`；业务服务之间不直接互相依赖

## License

个人学习项目，暂未指定开源协议。
