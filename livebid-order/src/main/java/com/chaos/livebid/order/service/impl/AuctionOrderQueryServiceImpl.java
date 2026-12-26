package com.chaos.livebid.order.service.impl;

import com.chaos.livebid.api.CurrentUser;
import com.chaos.livebid.api.CurrentUserApi;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.order.api.OrderResultCode;
import com.chaos.livebid.order.dto.AuctionOrderPageQuery;
import com.chaos.livebid.order.entity.AuctionOrder;
import com.chaos.livebid.order.mapper.AuctionOrderMapper;
import com.chaos.livebid.order.service.AuctionOrderQueryService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 订单查询实现（1-7/c）。
 * <p>
 * 【鉴权为什么全部发生在 service，而 Controller 只做透传】
 * Controller 层能看到的是"请求参数"，而订单可见性取决于"令牌里的人"——
 * 它由 CurrentUserApi 提供，属于 user 域的解读结果。把判定放在 service，
 * 意味着即使将来新增第二个入口（导出、消息中心），也不会绕过同一套规则；
 * 放在 Controller 则是"每个入口都要记得写一遍"的重复。
 * <p>
 * 【为什么两个方法都不开事务】
 * 纯读接口。列表的 count 与 select 之间有天然的一致性窗口（分页的固有特性，
 * 见 PageResult 与 AuctionGoodsServiceImpl.pageByRoom 的注释），
 * 用事务去换一个用户感知不到的精确度不值 —— 高频读接口占着连接才是真代价。
 */
@Slf4j
@Service
public class AuctionOrderQueryServiceImpl implements AuctionOrderQueryService {

    private final AuctionOrderMapper auctionOrderMapper;
    private final CurrentUserApi currentUserApi;

    public AuctionOrderQueryServiceImpl(AuctionOrderMapper auctionOrderMapper,
                                        CurrentUserApi currentUserApi) {
        this.auctionOrderMapper = auctionOrderMapper;
        this.currentUserApi = currentUserApi;
    }

    /**
     * {@inheritDoc}
     * <p>
     * 【userId 的来路】只从 currentUserApi.require() 取，作为独立参数传给 Mapper。
     * 查询对象（URL 绑定）里没有 userId 字段，所以 {@code ?userId=别人的ID} 在
     * 类型层面无法生效 —— 这是 IDOR 免疫，不是"记得过滤一下"。
     * <p>
     * 【count 为 0 短路】省掉一次必然返回空集的扫描 + 排序，与拍品分页同款。
     * 注意 pageNum 翻过头时 count 返回真实总数、走 of 分支，total/pages 照实返回。
     * <p>
     * 刻意不打日志：列表是高频读，每次一条 INFO 会把建单/落锤这些低频关键日志冲走。
     */
    @Override
    public PageResult<AuctionOrder> pageMine(AuctionOrderPageQuery query) {
        CurrentUser user = currentUserApi.require();
        long total = auctionOrderMapper.countMine(query, user.userId());
        if (total == 0) {
            return PageResult.empty(query);
        }
        return PageResult.of(auctionOrderMapper.selectPageMine(query, user.userId()), total, query);
    }

    /**
     * {@inheritDoc}
     * <p>
     * 【为什么"无权"也回 404 而不是 403】
     * 403 等于帮探测者确认"这个订单号是真的"。订单号是雪花 ID 猜不出来，
     * 但泄露存在性没有任何收益，而隐瞒它零成本 —— 两种失败对调用方的处理方式完全相同
     * （都是"看不到这单"），没必要在协议层区分。
     * <p>
     * 【为什么记 WARN】
     * 对真实订单的越权访问（而非随手输错一串数字）是值得审计的信号：
     * 拿到别人订单号的最常见途径是链接外传 —— 这条日志就是这类泄露的探测器。
     * 记录的是访问者与目标，不含订单内容。
     */
    @Override
    public AuctionOrder getDetail(Long orderId) {
        if (orderId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "orderId 不能为空");
        }
        CurrentUser user = currentUserApi.require();
        AuctionOrder order = auctionOrderMapper.selectByOrderId(orderId);
        if (order == null) {
            throw new BusinessException(OrderResultCode.ORDER_NOT_FOUND);
        }
        boolean participant = user.userId().equals(order.getBuyerId())
                || user.userId().equals(order.getSellerId());
        if (!participant && !user.isOperator()) {
            log.warn("越权访问订单被拒 userId={}, orderId={}", user.userId(), orderId);
            throw new BusinessException(OrderResultCode.ORDER_NOT_FOUND);
        }
        return order;
    }
}
