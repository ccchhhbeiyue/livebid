package com.chaos.livebid.order.service.impl;

import com.chaos.livebid.api.CurrentUser;
import com.chaos.livebid.api.CurrentUserApi;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.order.api.OrderResultCode;
import com.chaos.livebid.order.entity.AuctionOrder;
import com.chaos.livebid.order.mapper.AuctionOrderMapper;
import com.chaos.livebid.order.service.AuctionOrderStateService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 订单状态机实现（1-7/d）。
 * <p>
 * 【本类所有写操作遵循同一个模式：先 CAS 推进，命中 0 行才点查归因】
 * <pre>
 *   1. UPDATE ... WHERE 旧状态守卫 AND 归属守卫   （判定与动作同一行锁临界区）
 *   2. 命中 1 行 -> 成功路径，回查整行返回
 *   3. 命中 0 行 -> 点查归因：不存在/非本人 -> 404；
 *                   已达目标状态 -> 幂等返回；
 *                   其余状态 -> 409 状态冲突
 * </pre>
 * 反过来"先查再判再更新"会被并发窗口击穿：查到待支付、更新前被取消，
 * 于是一笔"通过的支付"落在了一张已关闭的订单上。CAS 把这扇窗焊死。
 * <p>
 * 【为什么不开 @Transactional】
 * 每个方法只有一条写语句 + 若干读，单语句本身就是原子的；
 * 加事务不会让"多实例并发"消失（那是 DB 行锁的职责，已经用上了），
 * 只会让一个 5ms 的操作占着连接等提交。
 * <p>
 * 【为什么归因时要区分"404 还是 409"而不是统一报错】
 * 404 是"这单不存在（或与你无关）"，409 是"单是你的，但状态晚了"——
 * 前端对两者的引导完全不同（前者无操作，后者提示已关闭/已支付）。
 * 非本人一律 404，不泄露存在性，口径与 1-7/c 的详情接口完全一致。
 */
@Slf4j
@Service
public class AuctionOrderStateServiceImpl implements AuctionOrderStateService {

    /**
     * close_reason 的取值放常量而不是散落成字面量：
     * 该列将来要在列表/详情/对账里按原因聚合，拼错一个字的脏数据
     * 会永远留在历史订单里，而且没有任何报错提醒你。
     */
    public static final String CLOSE_REASON_BUYER_CANCEL = "买家取消";
    public static final String CLOSE_REASON_PAY_TIMEOUT = "支付超时";

    private final AuctionOrderMapper auctionOrderMapper;
    private final CurrentUserApi currentUserApi;

    public AuctionOrderStateServiceImpl(AuctionOrderMapper auctionOrderMapper,
                                        CurrentUserApi currentUserApi) {
        this.auctionOrderMapper = auctionOrderMapper;
        this.currentUserApi = currentUserApi;
    }

    /**
     * {@inheritDoc}
     * <p>
     * 【支付为什么不判 pay_expire_time】
     * 关单扫描才是"关闭"的唯一权威，扫描没跑之前支付依然有效：两条 CAS
     * （0->1 支付、0->5 关单）互斥，谁先命中谁赢，不存在双写；
     * 而若支付自己加"未过期"条件，就会出现"刚过期、还没关、用户付了钱
     * 却被告知失败"的裂缝 —— 对买家不公平，对账也说不清。
     */
    @Override
    public AuctionOrder pay(Long orderId) {
        if (orderId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "orderId 不能为空");
        }
        CurrentUser user = currentUserApi.require();
        if (auctionOrderMapper.markPaid(orderId, user.userId()) == 1) {
            log.info("订单支付成功 orderId={}, buyerId={}", orderId, user.userId());
            return auctionOrderMapper.selectByOrderId(orderId);
        }
        AuctionOrder order = requireOwnOrder(orderId, user, "支付");
        int status = order.getStatus();
        if (status >= AuctionOrder.STATUS_PAID && status <= AuctionOrder.STATUS_FINISHED) {
            // 幂等：钱已经付过（或订单已在更靠后的阶段），重复点击不是错误。
            log.info("订单重复支付命中幂等 orderId={}, status={}", orderId, status);
            return order;
        }
        throw new BusinessException(OrderResultCode.ORDER_STATUS_CONFLICT, switch (status) {
            case AuctionOrder.STATUS_CANCELLED -> "订单已被买家取消，无法支付";
            case AuctionOrder.STATUS_CLOSED -> "订单已超时关闭，无法支付";
            default -> "订单当前状态不允许支付";
        });
    }

    /**
     * {@inheritDoc}
     * <p>
     * 取消只对"待支付"开放：钱付了再取消就是退款流程（独立业务，不在本切片）；
     * 已超时关闭的订单没有可取消的东西。两者都回 409，message 区分原因。
     */
    @Override
    public AuctionOrder cancel(Long orderId) {
        if (orderId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "orderId 不能为空");
        }
        CurrentUser user = currentUserApi.require();
        if (auctionOrderMapper.cancelByBuyer(orderId, user.userId(), CLOSE_REASON_BUYER_CANCEL) == 1) {
            log.info("订单买家取消 orderId={}, buyerId={}", orderId, user.userId());
            return auctionOrderMapper.selectByOrderId(orderId);
        }
        AuctionOrder order = requireOwnOrder(orderId, user, "取消");
        int status = order.getStatus();
        if (status == AuctionOrder.STATUS_CANCELLED) {
            // 幂等：重复取消不是错误，返回已取消的订单让前端直接刷新展示。
            log.info("订单重复取消命中幂等 orderId={}", orderId);
            return order;
        }
        throw new BusinessException(OrderResultCode.ORDER_STATUS_CONFLICT, switch (status) {
            case AuctionOrder.STATUS_CLOSED -> "订单已超时关闭，无法取消";
            case AuctionOrder.STATUS_PAID, AuctionOrder.STATUS_SHIPPED, AuctionOrder.STATUS_FINISHED ->
                    "订单已支付，无法取消";
            default -> "订单当前状态不允许取消";
        });
    }

    /**
     * {@inheritDoc}
     * <p>
     * 0 行是并发下的<b>正常</b>结果：买家最后一刻付了款、或另一实例先关了单，
     * 都意味着"这张单已有归宿"，本实例什么都不该做。记 DEBUG 供排查，
     * 不打 WARN —— 多人抢同一行的输家不是异常。
     */
    @Override
    public boolean closeIfExpired(AuctionOrder order) {
        if (auctionOrderMapper.closeExpired(order.getOrderId(), CLOSE_REASON_PAY_TIMEOUT) == 1) {
            log.info("订单超时关闭 orderId={}, buyerId={}, payExpireTime={}",
                    order.getOrderId(), order.getBuyerId(), order.getPayExpireTime());
            return true;
        }
        log.debug("超时关单未命中（已被支付/取消/另一实例抢先）orderId={}", order.getOrderId());
        return false;
    }

    /**
     * CAS 未命中后的归因：订单必须存在、且当前登录人必须是它的买家。
     * <p>
     * 非买家（含卖家、运营、路人）与"订单不存在"同样回 404；
     * 对真实存在的订单的越权尝试记 WARN 审计 —— 与详情接口的探测器同款，
     * 记录访问者与目标，不含订单内容。
     */
    private AuctionOrder requireOwnOrder(Long orderId, CurrentUser user, String op) {
        AuctionOrder order = auctionOrderMapper.selectByOrderId(orderId);
        if (order == null) {
            throw new BusinessException(OrderResultCode.ORDER_NOT_FOUND);
        }
        if (!user.userId().equals(order.getBuyerId())) {
            log.warn("越权操作订单被拒 userId={}, orderId={}, op={}", user.userId(), orderId, op);
            throw new BusinessException(OrderResultCode.ORDER_NOT_FOUND);
        }
        return order;
    }
}
