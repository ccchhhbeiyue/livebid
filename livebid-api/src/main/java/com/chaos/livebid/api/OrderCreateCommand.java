package com.chaos.livebid.api;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 跨域命令：为落锤成交的拍品创建订单（1-7/b）。auction 组装，order 落库。
 * <p>
 * 【为什么是"命令载荷"而不是直接把 auction 的实体传过去】
 * 与 CurrentUser 同一个纪律：跨域传递的必须是契约层自己的类型。
 * 传 auction 的实体等于让 order 域在编译期依赖 auction 的字段定义 ——
 * 业务模块之间互不依赖，阶段 4 拆服务时这个载荷一对一换成 RPC 的请求体。
 * <p>
 * 【为什么字段是"拍品快照"而不是只给 goodsId】
 * 订单必须能独立成立（见 AuctionOrder 实体的注释）：goods_name、deal_price
 * 是落锤那一刻的事实快照，不能等建单时再回查拍品表 —— 那时商家可能已经改过名字，
 * 甚至拍品记录已被清理。快照由 auction 在落锤事务内从自己的权威行上读取后传入。
 * <p>
 * 【为什么金额用 BigDecimal 元而不是 long 分】
 * 落锤第二段读的是 DB 里 DECIMAL(12,2) 的 current_price 快照（Redis 的"分"世界
 * 已在第一段回写时换算完毕），本命令不触碰 Lua，不需要整数分表示。
 * <p>
 * 【为什么时间用 LocalDateTime 而不是 epoch 毫秒】
 * 与 RoomEvent 刻意不同：RoomEvent 走 JSON 推到浏览器、跨时区消费者多，用 epoch 无歧义；
 * 本命令目前是 JVM 内跨域调用（阶段 4 才跨网络，且 Feign 的 JSON 对 ISO-8601 支持良好），
 * LocalDateTime 直接对应 DB 的 DATETIME(3)，少一次时区换算就少一处歧义。
 *
 * @param goodsId    拍品 ID（auction_order.uk_goods 防二次成交的依据）
 * @param roomId     直播间 ID
 * @param buyerId    买受人，即落锤那一刻的最高出价人
 * @param sellerId   卖家，来自拍品行
 * @param goodsName  商品名快照
 * @param dealPrice  成交价（元），来自落锤第一段回写的 current_price
 * @param finalBidId 决定成交的那笔出价流水 ID（bid_record.record_id），供订单追溯到具体一次出价
 * @param settleTime 落锤时刻（拍品行的 actual_end_time，DB 时钟产物），订单据此计算支付截止
 */
public record OrderCreateCommand(Long goodsId,
                                 Long roomId,
                                 Long buyerId,
                                 Long sellerId,
                                 String goodsName,
                                 BigDecimal dealPrice,
                                 Long finalBidId,
                                 LocalDateTime settleTime) {
}
