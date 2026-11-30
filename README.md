# livebid · 直播竞拍系统

一个基于 **Spring Boot 4 + Java 21** 的直播竞拍后端，采用**模块化单体**（Modular Monolith）架构：按业务域拆分 Maven 模块、模块间边界清晰，但只部署一个进程。等业务量真正需要时，模块可以低成本拆成独立服务。

## 技术栈

| 类别 | 选型 |
| --- | --- |
| 语言 / 运行时 | Java 21 |
| 框架 | Spring Boot 4.0.6 |
| 持久层 | MyBatis（XML Mapper）+ MySQL 8 |
| 数据库迁移 | Flyway |
| 缓存 / 竞拍主链路 | Redis（Lettuce） |
| 连接池 | HikariCP |
| 构建 | Maven（多模块 Reactor） |
| 其他 | Lombok、Jakarta Validation |

## 模块结构

```
livebid
├── livebid-common    公共基础：统一返回体 Result、业务异常、配置守卫
├── livebid-api       模块间共享的 API 契约（预留）
├── livebid-user      用户域
├── livebid-room      直播间域
├── livebid-auction   竞拍域：拍品管理、出价记录（当前主要业务模块）
├── livebid-order     订单域
├── livebid-notify    通知域（预留）
└── livebid-app       启动模块：聚合以上模块，唯一产出可执行 fat jar
```

依赖规则：业务模块只依赖 `common` / `api`，互相之间不直接依赖；`app` 负责组装。Flyway 脚本、`application.yml` 全部收敛在 `app` 中。

## 快速开始

### 前置条件

- JDK 21+
- Maven 3.9+（也可直接用仓库自带的 `mvnw`）
- MySQL 8，创建数据库：

```sql
CREATE DATABASE live_bid DEFAULT CHARACTER SET utf8mb4;
```

- Redis（默认 `localhost:6379`，出价链路会用到）

### 配置环境变量

数据库凭证**不进代码仓**，全部通过环境变量注入（fail-fast：没设就启动失败，不会静默连错库）：

```powershell
# PowerShell（设置后需重启 IDE 才能读到）
[Environment]::SetEnvironmentVariable('DB_USERNAME','root','User')
[Environment]::SetEnvironmentVariable('DB_PASSWORD','<你的密码>','User')
```

可选变量：`DB_HOST`（默认 localhost）、`DB_PORT`（默认 3306）、`DB_NAME`（默认 live_bid）、`REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD`。

### 构建与启动

```powershell
.\mvnw clean install -DskipTests
.\mvnw spring-boot:run -pl livebid-app
```

启动后 Flyway 会自动执行 `livebid-app/src/main/resources/db/migration` 下的建表脚本。服务默认监听 `8080`。

## 当前接口（拍品管理）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/goods` | 新增拍品，返回 goodsId |
| PUT | `/goods/{goodsId}` | 编辑拍品 |
| DELETE | `/goods/{goodsId}` | 删除拍品（仅未开始状态可删） |
| GET | `/goods/{goodsId}` | 拍品详情 |
| GET | `/goods?roomId=&status=` | 按直播间查拍品列表，status 可选 |

统一返回体：

```json
{ "code": 20000, "msg": "操作成功", "data": ... }
```

`code` 为 5 位业务码，前 3 位与 HTTP 状态对齐（如 `40001` 参数错误、`40401` 资源不存在）。

## 开发进度

- [x] 阶段 0：多模块骨架、统一返回体与全局异常处理、Flyway 接入、配置守卫
- [x] 拍品管理 CRUD（含参数校验、状态机约束）
- [ ] 阶段 1：直播间管理、出价主链路（Redis + Lua 原子出价）
- [ ] 阶段 2：订单生成与结算
- [ ] 阶段 3：实时通知（WebSocket 推送）

## 项目约定

- 分层职责：controller 只做参数接收与结果封装，service 承载业务规则与事务，mapper 只做数据访问
- 金额一律 `BigDecimal`，比较用 `compareTo`
- 构造器注入 + `final` 字段，不使用字段注入
- 已执行的 Flyway 脚本不可修改，变更只能追加新版本

## License

个人学习项目，暂未指定开源协议。
