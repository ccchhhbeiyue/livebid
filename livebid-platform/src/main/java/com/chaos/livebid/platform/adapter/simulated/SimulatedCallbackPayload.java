package com.chaos.livebid.platform.adapter.simulated;

/**
 * 模拟平台回调载荷（POST /platform/callbacks/simulated 的 JSON 请求体，3-3）。
 * <p>
 * 【为什么它是 adapter 包里的独立记录，而不是复用 PlatformViewerEvent】
 * 防腐层纪律：外部报文的字段结构（这里是模拟平台的协议字段）止步于适配器边界，
 * 不能被内部领域模型"顺便"接住 —— 真实平台字段名 / 结构完全不同，
 * 若让领域模型对着一份外部 JSON 的形状设计，换平台时领域就得跟着动。
 * 本记录只负责承载反序列化结果，字段合法性校验与翻译由 SimulatedCallbackService 完成。
 * <p>
 * 注意 {@code occurredAtMillis} 是<b>平台时钟</b>的毫秒值（与签名头时间戳同一时间源），
 * 入站服务会用 PlatformClockAligner 把它换算成本地统一时钟时刻后再构造领域事件。
 *
 * @param eventId          平台事件唯一 ID（幂等键，重复投递保持同一值）
 * @param type             事件类型：ENTER / COMMENT / LIKE / GIFT（大小写不敏感）
 * @param roomCode         事件所属直播间的对外房间号
 * @param viewerId         平台侧观众 ID
 * @param viewerNickname   观众昵称（可空）
 * @param content          评论内容 / 礼物名称等文本（可空）
 * @param occurredAtMillis 平台侧事件发生时刻（平台时钟 epoch 毫秒，> 0）
 */
public record SimulatedCallbackPayload(String eventId,
                                       String type,
                                       String roomCode,
                                       String viewerId,
                                       String viewerNickname,
                                       String content,
                                       long occurredAtMillis) {
}
