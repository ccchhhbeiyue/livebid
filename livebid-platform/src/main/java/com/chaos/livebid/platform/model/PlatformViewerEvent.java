package com.chaos.livebid.platform.model;

/**
 * 归一化后的平台观众事件（评论 / 进房 / 点赞 / 礼物）。
 * <p>
 * 【为什么时间只有本地时钟时刻 occurredAtMillis】
 * 平台回调里带的是平台时钟的时间戳，与本地 Clock 存在未知偏差。
 * 入站适配器翻译时经 {@code PlatformClockAligner} 换算为本地时钟时刻（并记录偏差），
 * 平台原始时间戳不进入领域模型 —— 与 3-1「应用侧唯一时间源」同一条纪律。
 * <p>
 * 【为什么昵称 / 内容缺失时归一化为空串而不是 null】
 * 平台事件里没有内容的类型（进房、点赞）远比有内容的多，
 * 若允许 null，下游每个消费方都要写判空；这里在构造入口一次归一化，下游只认非空串。
 *
 * @param type             归一化事件类型
 * @param room             事件所属直播间
 * @param viewerId         平台侧观众 ID
 * @param viewerNickname   观众昵称（缺失归一化为空串）
 * @param content          评论内容 / 礼物名称等文本（无内容的类型归一化为空串）
 * @param occurredAtMillis 本地统一时钟下的事件发生时刻（epoch 毫秒，> 0）
 */
public record PlatformViewerEvent(PlatformViewerEventType type,
                                  PlatformRoom room,
                                  String viewerId,
                                  String viewerNickname,
                                  String content,
                                  long occurredAtMillis) {

    public PlatformViewerEvent {
        if (type == null) {
            throw new IllegalArgumentException("type 不能为空");
        }
        if (room == null) {
            throw new IllegalArgumentException("room 不能为空");
        }
        if (viewerId == null || viewerId.isBlank()) {
            throw new IllegalArgumentException("viewerId 不能为空");
        }
        viewerNickname = viewerNickname == null ? "" : viewerNickname;
        content = content == null ? "" : content;
        if (occurredAtMillis <= 0) {
            throw new IllegalArgumentException("occurredAtMillis 必须是正的本地时钟毫秒时刻");
        }
    }
}
