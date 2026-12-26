package com.chaos.livebid.remote.client;

import com.chaos.livebid.api.OrderCreateCommand;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * order 服务的内部接口 Feign 客户端（阶段4 新增）：落锤成交建单。
 * <p>
 * 对应 {@code OrderCommandApi.createForSoldGoods}：落锤第二段在事务里同步调用，
 * order 侧靠 uk_goods 唯一索引保证重放安全（幂等，重复调用返回存量订单号）。
 */
@FeignClient(name = "livebid-order", contextId = "orderInternalClient", path = "/internal/orders")
public interface OrderInternalClient {

    /** 为已落锤成交的拍品创建订单，返回订单号（重复调用返回已存在订单号） */
    @PostMapping(value = "/sold", produces = MediaType.APPLICATION_JSON_VALUE)
    Long createForSoldGoods(@RequestBody OrderCreateCommand command);
}
