package com.chaos.livebid.api;

/**
 * 平台同步消息（RocketMQ topic {@code LIVEBID_PLATFORM_SYNC} 的消息体，阶段4 新增）。
 * <p>
 * 【为什么有它】
 * 拆分前 room / auction 调 {@link PlatformSyncApi} 是同进程方法调用；
 * 拆分后 platform 是独立服务，契约的实现换成「发 MQ 消息」：
 * 生产方（room / auction）发 {@link PlatformSyncMessage}，消费方（platform）反序列化后
 * 调回原来的 {@code PlatformSyncServiceImpl} 四个方法 —— 业务语义零变化。
 * <p>
 * 【为什么是"一条消息一种类型 + 可空载荷"而不是四个 record】
 * 四个方法的参数形状完全不同（roomCode vs roomId+goodsId vs 完整命令对象），
 * 拆成四个 record 就变成四个序列化/反序列化分支；收拢成一条消息 + type 判别，
 * 消费侧 switch 一处读全，新增同步事件只加一个常量与工厂方法。
 * 无关键用包装类型，反序列化时缺字段为 null 而不是 0。
 * <p>
 * 【为什么不带 traceId / 时间戳等字段】
 * RocketMQ 消息自带 msgId / bornTimestamp 等元数据，再塞一份只是重复；
 * 平台同步是"尽力送达"，消费侧不依赖消息里的时间做业务判断。
 *
 * @param type     消息类型，取值见本类 {@code TYPE_*} 常量
 * @param roomCode 对外房间号：仅 ROOM_LIVE_STARTED / ROOM_LIVE_STOPPED 使用
 * @param roomId   房间内部主键：仅 GOODS_AUCTION_STARTED 使用（落锤的 roomId 在 command 里）
 * @param goodsId  拍品 ID：仅 GOODS_AUCTION_STARTED 使用
 * @param command  落锤结果命令：仅 GOODS_AUCTION_SETTLED 使用
 */
public record PlatformSyncMessage(String type,
                                  String roomCode,
                                  Long roomId,
                                  Long goodsId,
                                  PlatformBidResultCommand command) {

    /** 直播间开播：载荷为 roomCode */
    public static final String TYPE_ROOM_LIVE_STARTED = "ROOM_LIVE_STARTED";

    /** 直播间下播：载荷为 roomCode */
    public static final String TYPE_ROOM_LIVE_STOPPED = "ROOM_LIVE_STOPPED";

    /** 拍品开拍：载荷为 roomId + goodsId */
    public static final String TYPE_GOODS_AUCTION_STARTED = "GOODS_AUCTION_STARTED";

    /** 拍品落锤：载荷为 {@link PlatformBidResultCommand} */
    public static final String TYPE_GOODS_AUCTION_SETTLED = "GOODS_AUCTION_SETTLED";

    public static PlatformSyncMessage roomLiveStarted(String roomCode) {
        return new PlatformSyncMessage(TYPE_ROOM_LIVE_STARTED, roomCode, null, null, null);
    }

    public static PlatformSyncMessage roomLiveStopped(String roomCode) {
        return new PlatformSyncMessage(TYPE_ROOM_LIVE_STOPPED, roomCode, null, null, null);
    }

    public static PlatformSyncMessage goodsAuctionStarted(long roomId, long goodsId) {
        return new PlatformSyncMessage(TYPE_GOODS_AUCTION_STARTED, null, roomId, goodsId, null);
    }

    public static PlatformSyncMessage goodsAuctionSettled(PlatformBidResultCommand command) {
        return new PlatformSyncMessage(TYPE_GOODS_AUCTION_SETTLED, null, null, null, command);
    }
}
