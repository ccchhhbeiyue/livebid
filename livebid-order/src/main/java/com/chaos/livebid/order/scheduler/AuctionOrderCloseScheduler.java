package com.chaos.livebid.order.scheduler;

import com.chaos.livebid.order.config.OrderProperties;
import com.chaos.livebid.order.entity.AuctionOrder;
import com.chaos.livebid.order.mapper.AuctionOrderMapper;
import com.chaos.livebid.order.service.AuctionOrderStateService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 超时关单调度器（1-7/d）。
 * <p>
 * 【为什么是"扫库 + CAS"而不是延时消息/延时队列】
 * 与落锤调度器（AuctionSettleScheduler）同一条理由链：V1 已为它备好索引
 * idx_status_expire (status, pay_expire_time)，DB 本身就是真相源；
 * 延时队列要维护一份与 DB 各自漂移的"待关集合"，丢 key 还要重建。
 * 多付的代价只是每 5 秒一次索引范围查询，在订单量级下可以忽略。
 * （也正因如此，这条常驻 SQL 已在 application.yml 登记日志压制。）
 * <p>
 * 【为什么 fixedDelay 而不是 fixedRate】
 * fixedDelay 是"上一轮结束后再等一个间隔"，积压时不会叠加执行；
 * 关单是写操作，晚几秒无害，堆积执行才是事故。
 * <p>
 * 【为什么不加分布式锁】
 * 多实例同时扫到同一批是常态：每条关单都是 CAS（WHERE status=0 AND 已过期），
 * 只有一个实例能命中 1 行，其余命中 0 行并记 DEBUG。分布式锁是用更重的机制
 * 解决已经被行锁解决的问题，还多一种"锁失效"的失败模式。
 * <p>
 * 【整轮与单条都要 try/catch —— 本类最要紧的一行】
 * @Scheduled 底层是 scheduleWithFixedDelay：任务抛异常会被永久取消且不再重新入队，
 * 之后的表现是"订单过期了却永远没人关"而没有任何报错。
 * 外层兜住整轮（保命），内层兜住单条（一单脏数据不能卡住整批）。
 * 失败的那单状态没变，下一轮会被重新扫到 —— "下一轮再来"就是最可靠的重试。
 */
@Slf4j
@Component
public class AuctionOrderCloseScheduler {

    private final AuctionOrderMapper auctionOrderMapper;
    private final AuctionOrderStateService auctionOrderStateService;
    private final OrderProperties orderProperties;

    public AuctionOrderCloseScheduler(AuctionOrderMapper auctionOrderMapper,
                                      AuctionOrderStateService auctionOrderStateService,
                                      OrderProperties orderProperties) {
        this.auctionOrderMapper = auctionOrderMapper;
        this.auctionOrderStateService = auctionOrderStateService;
        this.orderProperties = orderProperties;
    }

    /**
     * 扫一轮：到期候选逐单交给状态服务关单。
     * <p>
     * 占位符刻意不写默认值：配置缺失时启动直接失败并指出缺了哪一项
     * （校验由 OrderProperties 的构造器兜住），好过用默认值悄悄跑起来。
     * 首轮延迟取同一个间隔，避开启动瞬间连接池与缓存预热。
     */
    @Scheduled(initialDelayString = "${livebid.order.close-scan-interval-ms}",
            fixedDelayString = "${livebid.order.close-scan-interval-ms}")
    public void scan() {
        try {
            List<AuctionOrder> expired = auctionOrderMapper.selectExpired(orderProperties.closeBatchSize());
            if (expired.isEmpty()) {
                // 没有候选时直接返回、不打日志：扫描每 5 秒一次，一条空日志会把有用的日志冲走。
                return;
            }
            int closed = 0;
            for (AuctionOrder order : expired) {
                try {
                    if (auctionOrderStateService.closeIfExpired(order)) {
                        closed++;
                    }
                } catch (Exception e) {
                    // 单条隔离：这一单下一轮还在候选里，不需要在这里重试。
                    log.error("超时关单处理失败（不影响其它订单，下一轮会重试）orderId={}",
                            order.getOrderId(), e);
                }
            }
            // 汇总用 DEBUG：正常空转会直接 return，走到这里有实际候选，不算噪音。
            log.debug("超时关单扫描完成：候选 {} 单、本实例关闭 {} 单", expired.size(), closed);
        } catch (Exception e) {
            // 这里绝不能往外抛：抛出去这个调度任务就被取消，之后再也不会执行。
            log.error("超时关单扫描异常（下一轮继续）", e);
        }
    }
}
