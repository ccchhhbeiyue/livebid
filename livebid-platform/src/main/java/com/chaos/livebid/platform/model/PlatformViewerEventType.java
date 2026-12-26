package com.chaos.livebid.platform.model;

/**
 * 归一化观众事件类型（平台事件在适配层统一成这四类）。
 * <p>
 * 各平台的回调类型名、字段结构各不相同（如抖音的直播间消息、进房、点赞、礼物各有自己的消息类型），
 * 领域只认这四种语义；未知/不关心的事件类型在入站适配器处丢弃，不进入领域。
 */
public enum PlatformViewerEventType {

    /** 观众进入直播间 */
    ENTER,

    /** 观众发表评论 */
    COMMENT,

    /** 观众点赞 */
    LIKE,

    /** 观众赠送礼物 */
    GIFT
}
