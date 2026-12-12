package com.chaos.livebid.auction.service;

import com.chaos.livebid.auction.entity.AuctionGoods;

/**
 * 落锤结算（1-6）。
 * <p>
 * 【为什么与 {@link BidService} 分开】
 * 出价是观众侧的高频写、强绑 Redis Lua；落锤是定时任务触发的低频写、要跨 Redis 与 MySQL 两边收口。
 * 两者的触发方式、失败语义、鉴权口径（落锤没有"当前用户"）都不同，
 * 放在一个接口里会让"这个方法要不要令牌""能不能重试"这类问题没有统一答案。
 * <p>
 * 【为什么入参是整行拍品而不是 goodsId】
 * 调度器扫出来的行已经带着 status，落锤要按它分支（竞拍中走第一段、结算中走第二段）。
 * 只传 ID 会逼实现再查一次库 —— 而这次查询恰恰是最不该发生的：
 * 扫描与处理之间状态可能已经变了，用扫描时的快照分支才是"我看到什么就按什么处理"。
 * <p>
 * 【幂等由实现保证，调用方可以放心重试】
 * 同一件拍品被重复交给本方法（多实例同时扫到、恢复扫描反复扫到）不会产生第二次成交：
 * Redis 侧只有一次能拿到结算快照，DB 侧有 status 守卫。
 */
public interface AuctionSettleService {

    /**
     * 推进一件拍品的落锤流程。
     * <p>
     * 竞拍中（status=1）：交由 Redis 落锤函数判定，到期则原子冻结并回写结算快照（进入结算中）；
     * 结算中（status=2）：把冻结时拿到的结果落到最终态。
     * <p>
     * 实现必须自己保证幂等，并且不得因单件失败而影响调用方的其它拍品 ——
     * 调用方（调度器）只负责隔离异常，不负责判断"这件该不该再试一次"。
     *
     * @param goods 扫描到的拍品行
     */
    void settle(AuctionGoods goods);
}
