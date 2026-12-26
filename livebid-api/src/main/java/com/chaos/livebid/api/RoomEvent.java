package com.chaos.livebid.api;

import java.math.BigDecimal;

/**
 * 房间级实时事件（1-5）。notify 域负责把它送到该房间的每一条 WebSocket 连接上。
 * <p>
 * 【为什么是房间级而不是拍品级】
 * 直播间同一时刻只有一个拍品在竞拍，观众关注的是房间；
 * 落锤后换下一个拍品时，房间级连接不必断开重建，
 * 拍品级连接却要逼所有观众重连一次 —— 而那恰好是全场注意力最集中的时刻。
 * <p>
 * 【为什么时间用 epoch 毫秒而不是格式化字符串】
 * REST 接口沿用已验收的 {@code yyyy-MM-dd HH:mm:ss.SSS} 契约（见开发日志的决策记录），
 * 但推送路径另有一套考量：毫秒时间戳更省字节（洪峰期每秒几百条）、
 * 没有时区歧义（格式化串依赖服务端时区）、前端可以直接喂给倒计时而不必再解析。
 * 两条出口的形状不同是刻意的，不是没对齐。
 * <p>
 * 【为什么字段大多不可空】
 * 事件一旦发出就是"事实"，用可空字段表达"这次可能没这个值"会让前端
 * 每个字段都要判空。出价事件的字段全部有值；
 * 落锤事件复用同一结构，由 type 区分语义 —— 它有两处刻意的"空"：
 * 流拍时 bidderId 为 0（没有买受人）、rankDiff 为 null（没有榜单）。
 * 用 0 而不是 null 表达"无人"，是为了让前端不必对 long 做可空判断。
 *
 * @param type         事件类型：{@link #TYPE_BID} 或 {@link #TYPE_SETTLE}
 * @param roomId       房间内部主键
 * @param goodsId      拍品 ID
 * @param bidderId     出价事件：本次出价人；落锤事件：买受人（流拍时为 0）
 * @param currentPrice 出价事件：出价后的当前最高价；落锤事件：成交价（流拍时为起拍价），单位元
 * @param bidCount     出价事件：出价后的累计次数；落锤事件：全程有效出价次数
 * @param endTimeMillis 出价事件：本手出价重置后的结束时刻（2-1 起每手重置为 now+静默+确认）；
 *                      落锤事件：实际落锤时刻（epoch 毫秒）
 * @param rankDiff     出价事件：本次导致的排名变化区间；落锤事件：最终榜单（流拍时为 null）
 */
public record RoomEvent(String type,
                        long roomId,
                        long goodsId,
                        long bidderId,
                        BigDecimal currentPrice,
                        int bidCount,
                        long endTimeMillis,
                        RankDiff rankDiff) {

    /** 出价事件：有人出了一手被接受的价。 */
    public static final String TYPE_BID = "bid";

    /**
     * 落锤事件（1-6）：拍品已结束，结果为成交或流拍。
     * <p>
     * 落锤是全场注意力最集中的时刻，所以这条事件自带最终榜单（rankDiff 从 1 到 N），
     * 前端不必再发一次请求去拉。区分成交与流拍看 bidderId：0 即流拍。
     */
    public static final String TYPE_SETTLE = "settle";
}
