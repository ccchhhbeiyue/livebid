package com.chaos.livebid.api;

/**
 * 归一化后的平台观众事件消息（入站分发用，3-3）。
 * <p>
 * platform 域完成验签 / 防重放 / 幂等 / 时间戳换算后，把内部模型翻译成本消息、
 * 经 {@link PlatformViewerEventListener} 送达业务域（如 room 的进房计数）。
 * <p>
 * 【为什么 type 用 String 而不是枚举】
 * 枚举定义在 platform 模块内部，api 不能依赖它；在 api 再定义一份同名枚举，
 * 两处枚举值的同步就靠人记得改。用字符串 + 本类常量表达取值集合，
 * 对枚举不了解的消费方也能按常量比较，且新增类型不需要 api 发版改枚举。
 *
 * @param type             事件类型，取值见本类 TYPE_* 常量（ENTER / COMMENT / LIKE / GIFT）
 * @param roomCode         事件所属直播间的对外房间号
 * @param viewerId         平台侧观众 ID（非空）
 * @param viewerNickname   观众昵称（缺失为空串）
 * @param content          评论内容 / 礼物名称等文本（无内容的类型为空串）
 * @param occurredAtMillis 事件发生时刻（本地统一时钟 epoch 毫秒）
 */
public record PlatformViewerEventMessage(String type,
                                         String roomCode,
                                         String viewerId,
                                         String viewerNickname,
                                         String content,
                                         long occurredAtMillis) {

    /** 观众进入直播间 */
    public static final String TYPE_ENTER = "ENTER";

    /** 观众发表评论 */
    public static final String TYPE_COMMENT = "COMMENT";

    /** 观众点赞 */
    public static final String TYPE_LIKE = "LIKE";

    /** 观众赠送礼物 */
    public static final String TYPE_GIFT = "GIFT";
}
