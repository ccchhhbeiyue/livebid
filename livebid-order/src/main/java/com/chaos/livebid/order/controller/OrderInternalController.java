package com.chaos.livebid.order.controller;

import com.chaos.livebid.api.OrderCommandApi;
import com.chaos.livebid.api.OrderCreateCommand;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * order 服务的内部接口控制器（阶段4 新增）：Feign 调用入口，只暴露 /internal/orders/**。
 * <p>
 * 【为什么落锤建单保持同步 Feign，而不是 MQ 异步】
 * 落锤第二段要求「成交即建单」：建单失败（即使幂等保护下极少见）必须让落锤事务回滚重试，
 * 而不是留下一件"成交了但永远没有订单"的拍品。同步调用让失败可见、可重试；
 * 幂等由 order 侧 uk_goods 唯一索引兜底（重复调用返回存量订单号）。
 * <p>
 * 【安全兜底】
 * 网关无 /internal 路由；直连 8084 也过不了 InternalTokenFilter 的 X-Internal-Token 校验。
 */
@RestController
@RequestMapping("/internal/orders")
public class OrderInternalController {

    private final OrderCommandApi orderCommandApi;

    public OrderInternalController(OrderCommandApi orderCommandApi) {
        this.orderCommandApi = orderCommandApi;
    }

    /** 为落锤成交的拍品创建订单（POST /internal/orders/sold），返回订单号 */
    @PostMapping(value = "/sold", produces = MediaType.APPLICATION_JSON_VALUE)
    public Long sold(@RequestBody OrderCreateCommand command) {
        return orderCommandApi.createForSoldGoods(command);
    }
}
