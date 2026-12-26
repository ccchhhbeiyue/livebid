package com.chaos.livebid.auction.redis;

/**
 * 落锤函数 {@code settle} 的返回（1-6）。
 * <p>
 * 【为什么是 record 而不是直接用 Map 或数组】
 * 与 {@link BidOutcome} 同理：Lua 返回的是位置数组，下标语义只在解析处出现一次，
 * 业务层拿到的是有名字的字段。落锤快照要写进 {@code auction_goods} 的六个列，
 * 让调用方去记「第 3 个下标是出价次数」是事故的种子。
 * <p>
 * 【为什么三种情形共用一个类型】
 * 三种情形互斥且必须由调用方分支处理（到期落库 / 未到期跳过 / 走兜底），
 * 拆成三个类型反而逼调用方先判断"该用哪个类型"，而它手里只有一份返回值。
 * 用 {@link #isSettled()} 等三个谓词表达分支，类型只有一个、语义一眼可辨。
 *
 * @param code             落锤返回码，见 {@link BidRedisKeys} 的 CODE_SETTLE_*
 * @param priceFen         成交价（分）。仅 {@code isSettled()} 时有意义
 * @param topUserId        最高出价人；无人出价时为 null。仅 {@code isSettled()} 时有意义
 * @param bidCount         有效出价次数。仅 {@code isSettled()} 时有意义
 * @param topBidTimeMillis 最新有效出价时刻（epoch 毫秒），0 表示无。仅 {@code isSettled()} 时有意义
 * @param extendCount      顺延次数（2-1 起恒为 0，返回位保留以维持解析契约）。仅 {@code isSettled()} 时有意义
 * @param endMillis        当前结束时刻。仅 {@code isNotDue()} 时有意义
 */
public record SettleOutcome(int code,
                            long priceFen,
                            Long topUserId,
                            int bidCount,
                            long topBidTimeMillis,
                            int extendCount,
                            long endMillis) {

    /** 已到期并冻结：热态键已被 Lua 删除，本快照是成交事实的唯一来源。 */
    public boolean isSettled() {
        return code == BidRedisKeys.CODE_SETTLE_OK;
    }

    /**
     * 还没到期。2-1 起表示"首手窗口未到"或"出价后的重置周期未走完"——
     * DB 的 planned_end_time 不回写，新规则下扫描器每轮都会扫到它，所以必须有这个分支。
     */
    public boolean isNotDue() {
        return code == BidRedisKeys.CODE_SETTLE_NOT_DUE;
    }

    /**
     * 热态不存在或字段残缺。两种可能：已被别处结算（多实例并发落锤的正常情形），
     * 或从未开拍 / 热态意外丢失（需要走 bid_record 兜底）。调用方必须先查 DB 状态区分。
     */
    public boolean isNotFound() {
        return code == BidRedisKeys.CODE_SETTLE_NOT_FOUND;
    }

    /** 无人出价：落锤后应判为流拍而不是成交。 */
    public boolean hasBidder() {
        return topUserId != null;
    }
}
