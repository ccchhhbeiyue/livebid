package com.chaos.livebid.order.controller;

import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.order.dto.AuctionOrderPageQuery;
import com.chaos.livebid.order.entity.AuctionOrder;
import com.chaos.livebid.order.service.AuctionOrderQueryService;
import com.chaos.livebid.order.service.AuctionOrderStateService;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单接口（1-7/c 查询，1-7/d 状态机）。
 * <p>
 * 【这些接口为什么自动要求登录】
 * JwtAuthFilter 是白名单制（默认拒绝），白名单里只有 {@code GET /goods/**}、
 * {@code GET /rooms/**} 等公开读。{@code /orders/**} 不在其中，
 * 所以未携带令牌会直接 401 —— 订单是私有数据，"匿名可读"必须是显式授予的例外，
 * 而不是"忘了挡"的默认结果。
 * <p>
 * 【★ 查询条件里没有任何“我是谁”的入口】
 * 列表的视角切换（role=buyer/seller）只决定查 buyer_id 还是 seller_id，
 * 而“我”这个值由 service 从令牌取；详情的可见性与支付/取消的归属判定同理。
 * 所以即使有人往 URL 里塞 {@code ?userId=} 或 {@code ?buyerId=}，
 * 也不会绑定到任何字段（查询对象里根本没有），请求仍按令牌身份处理。
 */
@Slf4j
@RestController
@RequestMapping("/orders")
public class AuctionOrderController {

    private final AuctionOrderQueryService auctionOrderQueryService;
    private final AuctionOrderStateService auctionOrderStateService;

    public AuctionOrderController(AuctionOrderQueryService auctionOrderQueryService,
                                  AuctionOrderStateService auctionOrderStateService) {
        this.auctionOrderQueryService = auctionOrderQueryService;
        this.auctionOrderStateService = auctionOrderStateService;
    }

    /**
     * 我的订单列表。
     * <pre>{@code GET /orders?role=seller&status=1&pageNum=1&pageSize=20}</pre>
     * 不分角色开放：观众（role=0）查看"我买到的拍品"是核心场景，
     * 商家查看"我卖出的"用 role=seller。角色闸门在写操作侧，不在读自己的数据侧。
     * <p>
     * {@code @ParameterObject} 是分页接口的标配（理由见 AuctionGoodsController#pageByRoom）：
     * 把查询对象的字段展开成独立 URL 参数写进文档，而不是当成一个不可传的对象。
     * <p>
     * 刻意不打日志，理由见 service 实现。
     */
    @GetMapping
    public Result<PageResult<AuctionOrder>> pageMine(@Valid @ParameterObject AuctionOrderPageQuery query) {
        return Result.success(auctionOrderQueryService.pageMine(query));
    }

    /**
     * 订单详情。买家本人、卖家本人、运营可读；其余用户与"订单不存在"同样返回 404。
     * 无意的越权访问进不了日志（返回 404 的不一定是越权），
     * 但对真实订单的越权尝试会记 WARN —— 见 service 实现。
     */
    @GetMapping("/{orderId}")
    public Result<AuctionOrder> getDetail(@PathVariable Long orderId) {
        return Result.success(auctionOrderQueryService.getDetail(orderId));
    }

    /**
     * 买家支付。
     * <pre>{@code POST /orders/{orderId}/pay}</pre>
     * <p>
     * 无请求体："付哪一单"在路径里，"我是谁"在令牌里 —— 支付金额、买家身份
     * 这两个最容易伪造的东西都不从 body 读，前端无从篡改。真实支付网关的回调
     * 是后续切片（对接后仍是网关验签后落状态，本端点的状态推进逻辑不变）。
     * <p>
     * 幂等语义见 service：重复支付返回当前订单；已取消/已关闭回 409。
     */
    @PostMapping("/{orderId}/pay")
    public Result<AuctionOrder> pay(@PathVariable Long orderId) {
        return Result.success(auctionOrderStateService.pay(orderId));
    }

    /**
     * 买家取消。
     * <pre>{@code POST /orders/{orderId}/cancel}</pre>
     * <p>
     * 仅待支付订单可取消；重复取消幂等返回；已支付/已超时关闭回 409。
     * 归属判定（只有买家本人）在 service 的 CAS 守卫里，非本人一律 404。
     */
    @PostMapping("/{orderId}/cancel")
    public Result<AuctionOrder> cancel(@PathVariable Long orderId) {
        return Result.success(auctionOrderStateService.cancel(orderId));
    }
}
