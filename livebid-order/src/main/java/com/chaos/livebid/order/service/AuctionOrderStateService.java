package com.chaos.livebid.order.service;

import com.chaos.livebid.order.entity.AuctionOrder;

/**
 * 订单状态机（1-7/d）：支付、买家取消、超时关单。
 * <p>
 * 【状态机只允许三类流转，全部从待支付出发】
 * <pre>
 *   0 待支付 --支付(买家)-->       1 已支付
 *   0 待支付 --取消(买家)-->       4 买家取消
 *   0 待支付 --关单(扫描器)-->     5 超时关闭
 * </pre>
 * 2/3（已发货/已完成）由后续发货流程驱动，本切片不涉及；
 * 已支付、已取消、已关闭都是"走不回去"的状态 —— 钱和责任的账不能倒退。
 * <p>
 * 【为什么单独成接口，而不塞进 AuctionOrderQueryService】
 * 读写分家：查询服务的每个方法都是纯读、无事务；状态服务的每个方法都是写、
 * 依赖 CAS 归因。混在一个接口里会让"这个方法要不要事务/锁"变成需要逐方法确认的问题，
 * 而接口名本该直接回答它。
 */
public interface AuctionOrderStateService {

    /**
     * 买家支付自己的订单：0 待支付 -> 1 已支付。
     * <p>
     * 幂等语义：已支付（或更靠后的 2/3）重复支付返回当前订单而不报错 ——
     * 用户重复点"支付"不该看到失败。已取消/已超时关闭的订单返回 409。
     *
     * @return 推进后的订单（幂等命中时为当前订单）
     */
    AuctionOrder pay(Long orderId);

    /**
     * 买家取消自己的订单：0 待支付 -> 4 买家取消。
     * <p>
     * 幂等语义：已取消重复取消返回当前订单；已支付（钱已付）与已超时关闭返回 409 ——
     * 取消是买家的权利，但它只存在于"还没付钱"这段窗口里。
     */
    AuctionOrder cancel(Long orderId);

    /**
     * 超时关单（调度器专用）：候选单若仍待支付且确已过期，推进 0 -> 5。
     * <p>
     * 【为什么接收整行而不是 orderId】
     * 调度器手里已有 selectExpired 的行；关单成功的 INFO 日志需要 buyerId、
     * payExpireTime 作为上下文（事后排查"这单为什么被关"的第一现场），
     * 再按 id 回查一次只为打日志不值得。
     *
     * @return true 表示本实例确实关闭了它；false 表示并发下已被
     *         支付/取消/另一实例抢先 —— 这是正常竞争，不是错误
     */
    boolean closeIfExpired(AuctionOrder order);
}
