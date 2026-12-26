package com.chaos.livebid.auction.scheduler;

import com.chaos.livebid.auction.config.SettleProperties;
import com.chaos.livebid.auction.entity.AuctionGoods;
import com.chaos.livebid.auction.mapper.AuctionGoodsMapper;
import com.chaos.livebid.auction.service.AuctionSettleService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 延时落锤调度器（1-6）。
 * <p>
 * 【为什么是"扫库 + 判定"而不是延时队列】
 * V1 已经为它备好索引 idx_status_planned_end (status, planned_end_time)，
 * 注释就写着"延时落锤扫描待结算拍品"。延时队列（Redis ZSet / Redisson）要额外维护一份
 * "待落锤集合"，它与 DB 的 status 会各自漂移，丢 key 后还得重建；而 DB 本身就是真相源，
 * 扫描只是读它。代价是每秒一次索引范围查询，在竞拍场次量级下可以忽略。
 * <p>
 * 【为什么 fixedDelay 而不是 fixedRate】
 * fixedRate 按固定节奏触发，上一轮没跑完会叠加执行；fixedDelay 是"上一轮结束后再等一个间隔"，
 * 天然不会堆积。落锤是写操作，堆积比晚一点严重得多。
 * <p>
 * 【为什么整轮与单件都要 try/catch —— 这是本类最要紧的一行】
 * 固定延迟调度的底层是 {@code ScheduledExecutorService.scheduleWithFixedDelay}：
 * 任务抛出异常会被取消，且<b>不会</b>再重新入队。一次 DB 抖动就能让落锤永久停摆，
 * 而停摆之后没有任何报错 —— 只有"拍品到期了却一直不落锤"这个现象。
 * 所以外层必须兜住整轮（保命），内层必须兜住单件（一件脏数据不能卡住整批）。
 * <p>
 * 【为什么不加分布式锁】
 * 多实例同时扫到同一批是常态而非异常：Redis 单线程保证只有一个实例能拿到结算快照
 * （其余拿到 NOT_FOUND），DB 侧 status=1 的守卫再兜一层。
 * 引入分布式锁等于用更重的机制解决已经被解决两次的问题，还多一种"锁失效"的失败模式。
 * <p>
 * 【为什么首轮要延迟一个周期】
 * 调度器在 ContextRefreshedEvent 之后就开始跑，而 Lua 函数库由 BidFunctionLoader 在
 * ApplicationReadyEvent 才加载。不延迟的话，第一轮 settle 会因函数库尚未注册而失败。
 */
@Slf4j
@Component
public class AuctionSettleScheduler {

    private final AuctionGoodsMapper auctionGoodsMapper;
    private final AuctionSettleService auctionSettleService;
    private final SettleProperties settleProperties;

    public AuctionSettleScheduler(AuctionGoodsMapper auctionGoodsMapper,
                                  AuctionSettleService auctionSettleService,
                                  SettleProperties settleProperties) {
        this.auctionGoodsMapper = auctionGoodsMapper;
        this.auctionSettleService = auctionSettleService;
        this.settleProperties = settleProperties;
    }

    /**
     * 扫一轮：竞拍中候选 + 待恢复，逐件交给落锤服务。
     * <p>
     * 2-1 起候选是全部 status=1 的拍品（不再按 planned_end_time 过滤）：
     * 新规则每手出价都把真实结束时刻重置为 now+quiet+confirm，可能早于
     * 开拍时写下的 planned_end_time，按旧条件会漏锤。是否到期由 Lua 握
     * 着的 endMillis 判定，未到期的回 NOT_DUE，下一轮继续扫。
     * <p>
     * 占位符刻意不写默认值：配置缺失时让启动直接失败并指出缺了哪一项，
     * 好过"用默认值悄悄跑起来、而运维以为自己配过了"。
     */
    @Scheduled(initialDelayString = "${auction.settle.scan-interval-ms}",
            fixedDelayString = "${auction.settle.scan-interval-ms}")
    public void scan() {
        try {
            List<AuctionGoods> due = auctionGoodsMapper.selectBidding(settleProperties.batchSize());
            List<AuctionGoods> settling = auctionGoodsMapper.selectSettling(settleProperties.batchSize());
            if (due.isEmpty() && settling.isEmpty()) {
                // 没有候选时直接返回、不打日志：扫描每秒一次，一条空日志会把有用的日志冲走。
                return;
            }
            for (AuctionGoods goods : due) {
                dispatch(goods, "竞拍中候选");
            }
            for (AuctionGoods goods : settling) {
                dispatch(goods, "待恢复");
            }
            // 汇总用 DEBUG：未到期的竞拍中拍品每轮都会被扫到，INFO 会让它每秒刷一条。
            log.debug("落锤扫描完成：竞拍中候选 {} 件、待恢复 {} 件", due.size(), settling.size());
        } catch (Exception e) {
            // 这里绝不能往外抛：抛出去这个调度任务就被取消，之后再也不会执行。
            log.error("落锤扫描异常（下一轮继续）", e);
        }
    }

    /**
     * 单件隔离：一件失败不影响同批其它拍品。
     * <p>
     * 失败的那件会在下一轮被重新扫到（它的 status 没变），所以这里不需要重试逻辑 ——
     * "下一轮再来"就是最简单也最可靠的重试。
     */
    private void dispatch(AuctionGoods goods, String kind) {
        try {
            auctionSettleService.settle(goods);
        } catch (Exception e) {
            log.error("落锤处理失败（不影响其它拍品，下一轮会重试）kind={}, goodsId={}",
                    kind, goods.getGoodsId(), e);
        }
    }
}
