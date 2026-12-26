package com.chaos.livebid.order.service.impl;

import com.chaos.livebid.api.OrderCommandApi;
import com.chaos.livebid.api.OrderCreateCommand;
import com.chaos.livebid.order.config.OrderProperties;
import com.chaos.livebid.order.entity.AuctionOrder;
import com.chaos.livebid.order.id.OrderIdGenerator;
import com.chaos.livebid.order.mapper.AuctionOrderMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/**
 * {@link OrderCommandApi} 的订单域实现（1-7/b）。
 * <p>
 * 与 {@code RoomCommandApiImpl} 同一个装配模式：契约在 api、实现在数据主人这里、
 * 运行期由 app 组件扫描装配进落锤服务的构造器。auction 编译期看不见本类。
 * <p>
 * 【刻意不加 @Transactional】
 * 调用方（落锤第二段）已在 TransactionTemplate 里，默认传播 REQUIRED 让这里的
 * insert 加入同一个本地事务 —— 拍品成交状态与订单要么都成、要么都滚。
 * 若标 REQUIRES_NEW，会开出独立事务，"拍品已成交但订单没建"的窗口就回来了，
 * 而这个窗口没有任何一方会主动收拾。与 RoomCommandApiImpl 的结论完全一致。
 * <p>
 * 【幂等为什么必须做在命令这一侧】
 * 落锤第二段天然会重跑：状态停在 SETTLING 的拍品每轮扫描都会被捞出来重试
 * （热态丢失兜底、进程重启、多实例并发）。命令的容错方向必须是"重放安全"，
 * 否则每次重试都是一次新的资损风险。uk_goods 是最终防线，本类把它翻译成
 * "返回已存在订单号"而不是错误 —— 让重试在业务上等价于什么都没发生。
 */
@Slf4j
@Component
public class OrderCommandApiImpl implements OrderCommandApi {

    /** 订单初始状态：待支付 */
    private static final int STATUS_PENDING_PAYMENT = 0;

    private final AuctionOrderMapper auctionOrderMapper;
    private final OrderIdGenerator orderIdGenerator;
    private final OrderProperties orderProperties;

    public OrderCommandApiImpl(AuctionOrderMapper auctionOrderMapper,
                               OrderIdGenerator orderIdGenerator,
                               OrderProperties orderProperties) {
        this.auctionOrderMapper = auctionOrderMapper;
        this.orderIdGenerator = orderIdGenerator;
        this.orderProperties = orderProperties;
    }

    @Override
    public Long createForSoldGoods(OrderCreateCommand command) {
        AuctionOrder order = buildPendingOrder(command);
        try {
            auctionOrderMapper.insert(order);
        } catch (DuplicateKeyException e) {
            // uk_goods 冲突：这件拍品已经建过单（重试窗口或阶段4 的重复消息）。
            // 为什么 catch 之后能继续查：MySQL/InnoDB 的语句级唯一键错误不会中止
            // 整个事务，连接仍可复用（PostgreSQL 的事务会进入 aborted 状态，那套下
            // 本模式不成立 —— 阶段4 若换库，这里要改成先查后插）。
            // 为什么原样查一次而不是 trust 异常信息：要拿到已存在的订单号返回给调用方，
            // 命令的返回值语义是"这件拍品对应的订单号"，与是否首次创建无关。
            AuctionOrder existing = auctionOrderMapper.selectByGoodsId(command.goodsId());
            if (existing == null) {
                // 撞了 uk_goods 却查不到行：只可能是读到了与 insert 不同的数据库/事务隔离
                // 级别的脏景象。数据不可能态，必须炸出来让落锤事务回滚、下轮重试，
                // 绝不能返回 null 让调用方把"没有订单号"当成成功。
                throw new IllegalStateException(
                        "撞 uk_goods 但查不到已存在的订单，数据不可能态 goodsId=" + command.goodsId(), e);
            }
            log.info("成交订单重复创建命中幂等（uk_goods 守卫），返回存量订单号 orderId={}, goodsId={}",
                    existing.getOrderId(), command.goodsId());
            return existing.getOrderId();
        }
        // 日志只打业务标识与金额，不打整个实体（实体里将来越长越多，日志不是 dump）。
        // 这条 INFO 是 1-7/b 冒烟验证"落锤建单"的黑盒观察点之一。
        log.info("成交订单已创建 orderId={}, goodsId={}, 成交价={}元, 买受人={}, 支付截止={}",
                order.getOrderId(), order.getGoodsId(), order.getDealPrice(),
                order.getBuyerId(), order.getPayExpireTime());
        return order.getOrderId();
    }

    /**
     * 把成交事实组装成一条待支付订单。
     * <p>
     * 【为什么 settleTime 必填、finalBidId 可空】
     * settleTime 来自落锤第一段回写的 actual_end_time（DB 的 NOW(3)，两条来路都必定有值），
     * 它是计算支付截止的基准 —— 缺了就无法建出合法的 NOT NULL 列。
     * finalBidId 来自对 bid_record 的回查，存在"最高流水尚未落库"的极窄窗口
     * （详见 auction 侧 resolveFinalBidId 的注释），那个场景下宁可记空也不能写一笔错的流水号。
     */
    private AuctionOrder buildPendingOrder(OrderCreateCommand command) {
        Long goodsId = require(command.goodsId(), "goodsId");
        Long roomId = require(command.roomId(), "roomId");
        Long buyerId = require(command.buyerId(), "buyerId");
        Long sellerId = require(command.sellerId(), "sellerId");
        String goodsName = require(command.goodsName(), "goodsName");
        var dealPrice = require(command.dealPrice(), "dealPrice");
        var settleTime = require(command.settleTime(), "settleTime");

        AuctionOrder order = new AuctionOrder();
        order.setOrderId(orderIdGenerator.nextId());
        order.setGoodsId(goodsId);
        order.setRoomId(roomId);
        order.setBuyerId(buyerId);
        order.setSellerId(sellerId);
        order.setGoodsName(goodsName);
        order.setDealPrice(dealPrice);
        order.setStatus(STATUS_PENDING_PAYMENT);
        order.setFinalBidId(command.finalBidId());
        order.setSettleTime(settleTime);
        // 支付截止 = 落锤时刻 + 配置窗口。用"落锤时刻"而不是 now()：
        // 第二段若因重试而延迟执行，窗口不能跟着后移 —— 否则重试本身会
        // 给买家"续"时间，同一件拍品的支付截止在多次重试间不可复现。
        order.setPayExpireTime(settleTime.plus(orderProperties.payTimeout()));
        return order;
    }

    /**
     * 必填字段守卫。这些值全部来自落锤事务内的权威行，任何一项为 null 都说明
     * 调用方代码有 bug（不是用户输入错误），因此抛 {@link IllegalArgumentException}
     * 让事务回滚、拍品留在结算中，下一轮扫描重试并再次暴露问题 ——
     * 失败方向是"炸出来"，不是"建一条字段残缺的订单"。
     */
    private static <T> T require(T value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(
                    "建单命令缺少必填字段 " + field + "（数据不可能态，落锤事务将回滚重试）");
        }
        return value;
    }
}
