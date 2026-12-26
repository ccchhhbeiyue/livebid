package com.chaos.livebid.api;

/**
 * 跨域契约：向直播平台同步本系统状态（出站联动，3-3）。platform 域实现，room / auction 注入使用。
 * <p>
 * 【为什么挂在 api 而不是让 room/auction 直接依赖 platform 模块】
 * 业务模块互不依赖的铁律同样适用于 platform：room 不知道开通了哪家平台、
 * 更不该认识平台的协议与 DTO。room/auction 只表达"我开播了 / 我开拍了 / 我落锤了"，
 * platform 的实现把它翻译成对 {@code LivePlatformGateway} 的调用。
 * 阶段4 拆服务时这四个方法一对一换 Feign / MQ 消息，业务代码不动。
 * <p>
 * 【契约硬约束：实现必须异步 + 吞异常】
 * 平台不可用 / 限流 / 未接入，绝不能让直播间的开播、拍品的开拍与落锤失败 ——
 * 那些是本系统的核心事实，平台同步只是"通知外边"。实现方必须：
 * <ul>
 *   <li>在调用线程上只做提交（不等待平台响应），真正的调用放到独立线程；</li>
 *   <li>自身完成失败重试，最终失败只记日志，不向调用方抛任何异常。</li>
 * </ul>
 * 调用方因此不需要 try-catch，按普通方法调用即可。
 */
public interface PlatformSyncApi {

    /** 直播间开播成功（事务已提交）后调用：通知模拟平台状态变为在播 */
    void onRoomLiveStarted(String roomCode);

    /** 直播间下播成功（事务已提交）后调用：通知模拟平台状态变为下播 */
    void onRoomLiveStopped(String roomCode);

    /**
     * 拍品开拍成功（事务已提交）后调用：在平台侧绑定竞拍商品。
     * 参数是内部主键 roomId 而非 roomCode —— 与 RoomQueryApi 同一口径，
     * 内部跨域调用传主键，由实现方经 RoomQueryApi 反查对外房间号。
     */
    void onGoodsAuctionStarted(long roomId, long goodsId);

    /** 拍品落锤完成（事务已提交）后调用：向平台回传成交 / 流拍结果并解绑商品 */
    void onGoodsAuctionSettled(PlatformBidResultCommand command);
}
