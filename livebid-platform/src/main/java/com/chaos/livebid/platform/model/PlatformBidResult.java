package com.chaos.livebid.platform.model;

import java.math.BigDecimal;

/**
 * 竞拍结果回传（落锤后通知平台：成交或流拍）。
 * <p>
 * 【为什么成交/流拍用 boolean sold + winnerUserId=0 的约定】
 * 与 api 层 RoomEvent 的落锤事件同一约定：不引入可空外键或第三态。
 * 流拍时 winnerUserId 固定为 0、finalPrice 为起拍价（成交时为买受人 / 成交价），
 * 平台侧按 sold 分支处理；构造器把两条不变量（成交必须有买受人、流拍必须为 0）钉死，
 * 避免出现"卖出了却没有买受人"或"流拍却带着买受人"这种自相矛盾的回传数据。
 * <p>
 * 【为什么带 settledAtMillis】
 * 平台侧有成交时间展示/对账需求；它是本地统一 Clock 下的落锤时刻（3-1），
 * 不是平台时间戳，也不由平台时钟换算而来。
 *
 * @param room            拍品所属直播间
 * @param product         绑定后的平台商品引用
 * @param goodsId         本系统拍品 ID（> 0）
 * @param sold            是否成交（true 成交 / false 流拍）
 * @param winnerUserId    买受人的本地用户 ID；流拍为 0
 * @param finalPrice      成交价（流拍时为起拍价），单位元，非负
 * @param bidCount        全程有效出价次数，非负
 * @param settledAtMillis 落锤时刻（本地统一时钟 epoch 毫秒，> 0）
 */
public record PlatformBidResult(PlatformRoom room,
                                PlatformProductRef product,
                                long goodsId,
                                boolean sold,
                                long winnerUserId,
                                BigDecimal finalPrice,
                                int bidCount,
                                long settledAtMillis) {

    public PlatformBidResult {
        if (room == null) {
            throw new IllegalArgumentException("room 不能为空");
        }
        if (product == null) {
            throw new IllegalArgumentException("product 不能为空");
        }
        if (goodsId <= 0) {
            throw new IllegalArgumentException("goodsId 必须为正数");
        }
        if (finalPrice == null || finalPrice.signum() < 0) {
            throw new IllegalArgumentException("finalPrice 不能为空且不能为负数");
        }
        if (bidCount < 0) {
            throw new IllegalArgumentException("bidCount 不能为负数");
        }
        if (settledAtMillis <= 0) {
            throw new IllegalArgumentException("settledAtMillis 必须是正的本地时钟毫秒时刻");
        }
        if (sold && winnerUserId <= 0) {
            throw new IllegalArgumentException("成交结果必须带买受人（winnerUserId > 0）");
        }
        if (!sold && winnerUserId != 0) {
            throw new IllegalArgumentException("流拍结果的 winnerUserId 必须为 0");
        }
    }
}
