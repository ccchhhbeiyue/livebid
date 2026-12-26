package com.chaos.livebid.remote.adapter;

import com.chaos.livebid.api.OrderCommandApi;
import com.chaos.livebid.api.OrderCreateCommand;
import com.chaos.livebid.remote.client.OrderInternalClient;
import org.springframework.stereotype.Component;

/**
 * {@link OrderCommandApi} 的远程适配器：Feign 调用 livebid-order 的成交建单接口（阶段4）。
 * <p>
 * 【幂等语义由 order 侧保证】
 * 落锤第二段重试时会重复调到这里；order 侧靠 uk_goods 唯一索引把重复调用
 * 翻译成"返回存量订单号"，所以本适配器不需要（也不应该）在本地做去重缓存。
 * <p>
 * 【为什么 add 没做空/参数校验】
 * 命令的必填字段守卫在 order 侧（OrderCommandApiImpl.require），
 * 缺失时那边抛 IllegalArgumentException 触发落锤事务回滚重试 —— 校验只该有一个主人。
 */
@Component
public class OrderCommandApiFeignAdapter implements OrderCommandApi {

    private final OrderInternalClient client;

    public OrderCommandApiFeignAdapter(OrderInternalClient client) {
        this.client = client;
    }

    @Override
    public Long createForSoldGoods(OrderCreateCommand command) {
        return client.createForSoldGoods(command);
    }
}
