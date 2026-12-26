package com.chaos.livebid.api;

import java.math.BigDecimal;

/**
 * 落锤结果同步命令（{@link PlatformSyncApi#onGoodsAuctionSettled} 的参数，3-3）。
 * <p>
 * 【为什么是独立命令记录，而不是直接复用 auction 的实体或 platform 的模型】
 * auction 的实体出不了 auction 域，platform 的模型出不了 platform 域；
 * 两边能共同看见的只有 api。字段语义与 {@code RoomEvent} 的落锤事件一致：
 * 成交 / 流拍用 boolean {@code sold} 表达，流拍时 {@code winnerUserId = 0}、
 * {@code finalPrice} 为起拍价（与 platform 侧 PlatformBidResult 的不变量对齐）。
 *
 * @param roomId          拍品所属直播间内部主键
 * @param goodsId         拍品 ID（> 0）
 * @param sold            是否成交（true 成交 / false 流拍）
 * @param winnerUserId    买受人用户 ID；流拍为 0
 * @param finalPrice      成交价（流拍时为起拍价），单位元
 * @param bidCount        全程有效出价次数
 * @param settledAtMillis 落锤时刻（本地统一时钟 epoch 毫秒，> 0）
 */
public record PlatformBidResultCommand(long roomId,
                                       long goodsId,
                                       boolean sold,
                                       long winnerUserId,
                                       BigDecimal finalPrice,
                                       int bidCount,
                                       long settledAtMillis) {
}
