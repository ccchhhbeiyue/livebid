package com.chaos.livebid.order.service;

import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.order.dto.AuctionOrderPageQuery;
import com.chaos.livebid.order.entity.AuctionOrder;

/**
 * 订单查询服务（1-7/c）。
 * <p>
 * 【为什么查询单独成服务，而不并进落锤侧的类】
 * 写侧（OrderCommandApiImpl）与读侧的调用者、权限模型、变化原因完全不同：
 * 写侧由落锤在事务内驱动、无用户上下文；读侧由 HTTP 驱动、每步都要鉴权。
 * 拆开让"订单读接口加一个筛选条件"不会碰到成交事务的代码。
 * <p>
 * 【为什么没有跨域查询契约（如 OrderQueryApi）】
 * 当前没有任何其他业务域需要读订单。api 模块的铁律是"只放跨域才需要的东西"，
 * 等真的出现第一个外部调用方（比如阶段的榜单/风控）再抽，不预先造接口。
 */
public interface AuctionOrderQueryService {

    /**
     * 分页查"我的订单"。视角（买/卖）与状态筛选来自查询对象，
     * "我是谁"由实现从令牌取 —— 从不来自请求参数。
     */
    PageResult<AuctionOrder> pageMine(AuctionOrderPageQuery query);

    /**
     * 订单详情。只有交易参与方（买家/卖家本人）与运营可读，
     * 其余用户一律按"不存在"处理（不泄露订单是否真实存在）。
     */
    AuctionOrder getDetail(Long orderId);
}
