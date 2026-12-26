/**
 * 直播平台适配域：用 LivePlatformGateway 防腐层把外部直播平台挡在领域之外（3-2）。
 * <p>
 * 【防腐层（ACL）要防什么】
 * 真实平台（抖音开放平台等）的协议字段、嵌套 DTO、错误码、平台时钟时间戳，
 * 一律止步于 adapter 包 —— 不允许任何外部类型出现在领域模型、端口签名或业务模块里。
 * 适配器负责把它翻译成本地的东西：
 * <ul>
 *   <li>模型 → {@code model} 包里的不可变领域记录（PlatformRoom / PlatformStreamInfo / PlatformBidResult ...）</li>
 *   <li>错误 → 本地业务码 {@code PlatformResultCode}（经 BusinessException 抛出），上层不解析平台错误码</li>
 *   <li>时间 → 本地统一 Clock（3-1）；{@code PlatformClockAligner} 负责把平台时间戳换算成本地时刻并记录偏差</li>
 * </ul>
 * <p>
 * 【两个方向两个端口，互不掺杂】
 * 出站（本系统 → 平台）：{@code gateway.LivePlatformGateway}（查状态 / 取流 / 绑商品 / 解绑 / 回传结果）；
 * 入站（平台 → 本系统）：{@code gateway.LivePlatformInbound}（平台回调 / 观众事件经独立适配入口进入）。
 * 入站不是出站接口上的方法：两者的调用方、故障方向、安全要求（验签 / 防重放）完全不同。
 * <p>
 * 【provider 与插槽】
 * {@code livebid.platform.provider=simulated|douyin} 在 PlatformConfig 里显式 switch 出唯一 Bean：
 * simulated 是本地模拟适配器（3-3 完整实现：状态驱动 + 回调 + 联动）；
 * douyin 只留适配器插槽（类骨架，调用即明确报未接入），真实凭证走环境变量且缺失时启动期 fail-fast。
 * <p>
 * 【3-3 补齐的三块】
 * <ul>
 *   <li>状态驱动：SimulatedPlatformAdapter 的直播状态由内存表驱动（默认 OFFLINE），
 *       经可选能力口 {@code PlatformLiveStateDriver} 由出站同步切换；</li>
 *   <li>出站联动：{@code sync.PlatformSyncServiceImpl} 实现 api 的 PlatformSyncApi，
 *       独立单线程异步 + 重试 + 吞异常，绝不阻塞或打爆业务主链路；
 *       阶段4 拆分后其在 platform 服务内作为 MQ 消费的业务入口 ——
 *       {@code sync.PlatformSyncMqConsumer} 订阅 LIVEBID_PLATFORM_SYNC 并翻译回四个方法调用；</li>
 *   <li>入站回调：{@code web.PlatformCallbackController} + {@code inbound.SimulatedCallbackService}
 *       负责验签（HMAC-SHA256）/ 时间窗防重放 / nonce 与 eventId 幂等，
 *       翻译成 PlatformViewerEvent 后经 {@code inbound.PlatformInboundDispatcher}
 *       以 Feign 转发到 room 服务的 /internal/rooms/viewer-events（进房计数）。</li>
 * </ul>
 * <p>
 * 【模块边界】
 * 本模块依赖 common 与 api（跨域契约），仍不依赖任何业务模块（room / auction / notify）。
 */
package com.chaos.livebid.platform;
