package com.chaos.livebid.auction.service.impl;

import com.chaos.livebid.api.OrderCommandApi;
import com.chaos.livebid.api.OrderCreateCommand;
import com.chaos.livebid.api.PlatformBidResultCommand;
import com.chaos.livebid.api.PlatformSyncApi;
import com.chaos.livebid.api.RankDiff;
import com.chaos.livebid.api.RankEntry;
import com.chaos.livebid.api.RoomCommandApi;
import com.chaos.livebid.api.RoomEvent;
import com.chaos.livebid.api.RoomEventPublisher;
import com.chaos.livebid.auction.config.SettleProperties;
import com.chaos.livebid.auction.entity.AuctionGoods;
import com.chaos.livebid.auction.entity.BidRecord;
import com.chaos.livebid.auction.mapper.AuctionGoodsMapper;
import com.chaos.livebid.auction.mapper.BidRecordMapper;
import com.chaos.livebid.auction.redis.BidHotStateStore;
import com.chaos.livebid.auction.redis.SettleOutcome;
import com.chaos.livebid.auction.service.AuctionSettleService;
import com.chaos.livebid.auction.service.BidRankService;
import com.chaos.livebid.auction.util.MoneyUtils;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * 落锤结算实现（1-6）。
 * <p>
 * 【两段式为什么要拆开，而不是"冻结 + 写成交"一次做完】
 * 冻结发生在 Redis（Lua 原子操作），成交要写 MySQL，两者之间没有分布式事务。
 * 合成一步的话，中间任何一个环节失败都会留下"热态没了、DB 还是竞拍中"的悬空状态，
 * 而这种状态没有任何一方会主动去收拾它。
 * 拆成两段后，第一段把"已停止接受出价、结果已确定"这个事实写进 DB（status=2），
 * 第二段只做状态收尾 —— 它失败也没关系，恢复扫描会把 status=2 的行再捞出来重试。
 * <b>中间态写进数据本身，而不是靠代码里的隐式 if</b>，与 V1 引入 SETTLING 的初衷一致。
 * <p>
 * 【第二段为什么只读 DB】
 * 第一段回写的 current_price / top_user_id / top_bid_time / bid_count / extend_count
 * 此刻就是权威值。第二段是纯 DB 操作，天然可重入：失败了下轮扫描再捞出来重试即可，
 * 不需要再碰 Redis —— 少一次对"可能已经不存在的东西"的依赖。
 * <p>
 * 【为什么第二段用 TransactionTemplate 而不是 @Transactional】
 * 第一段与第二段在同一个类里互相调用，而 Spring 的事务代理不拦截同类内部调用 ——
 * 在 finalizeSettle 上标 @Transactional 会<b>静默失效</b>（注解还在、事务没有），
 * 这类故障只在"两个写本该同生共死却各自提交"时才暴露。
 * 编程式事务还让"状态推进、订单创建与房间清理在同一个事务里"在代码里显式可见（1-7/b 把建单并入）。
 */
@Slf4j
@Service
public class AuctionSettleServiceImpl implements AuctionSettleService {

    /** 竞拍中 */
    private static final int STATUS_BIDDING = 1;

    /** 结算中：已冻结，只差把结果写完 */
    private static final int STATUS_SETTLING = 2;

    /** 已成交：有人出价，最高出价人即买受人 */
    private static final int STATUS_SOLD = 3;

    /** 已流拍：无人出价 */
    private static final int STATUS_UNSOLD = 4;

    /**
     * 落锤事件里附带的榜单条数（1-6）。
     * 与出价事件推送的 top 一致：前端只展示前 10 名，落锤是全场注意力最集中的时刻，
     * 但带 100 名依然是纯浪费。
     */
    private static final int PUSH_RANK_TOP = 10;

    private final BidHotStateStore bidHotStateStore;
    private final AuctionGoodsMapper auctionGoodsMapper;
    private final BidRecordMapper bidRecordMapper;
    private final BidRankService bidRankService;
    private final RoomCommandApi roomCommandApi;
    private final OrderCommandApi orderCommandApi;
    private final RoomEventPublisher roomEventPublisher;
    private final SettleProperties settleProperties;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final PlatformSyncApi platformSyncApi;
    private final MeterRegistry meterRegistry;

    public AuctionSettleServiceImpl(BidHotStateStore bidHotStateStore,
                                    AuctionGoodsMapper auctionGoodsMapper,
                                    BidRecordMapper bidRecordMapper,
                                    BidRankService bidRankService,
                                    RoomCommandApi roomCommandApi,
                                    OrderCommandApi orderCommandApi,
                                    RoomEventPublisher roomEventPublisher,
                                    SettleProperties settleProperties,
                                    TransactionTemplate transactionTemplate,
                                    Clock clock,
                                    PlatformSyncApi platformSyncApi,
                                    MeterRegistry meterRegistry) {
        this.bidHotStateStore = bidHotStateStore;
        this.auctionGoodsMapper = auctionGoodsMapper;
        this.bidRecordMapper = bidRecordMapper;
        this.bidRankService = bidRankService;
        this.roomCommandApi = roomCommandApi;
        this.orderCommandApi = orderCommandApi;
        this.roomEventPublisher = roomEventPublisher;
        this.settleProperties = settleProperties;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.platformSyncApi = platformSyncApi;
        this.meterRegistry = meterRegistry;
    }

    /**
     * {@inheritDoc}
     * <p>
     * 【为什么判定时刻用应用时钟】
     * 出价与落锤都取自注入的统一 {@code Clock}（3-1 ClockConfig），必须同源：
     * 两个判定若一个看应用时钟、一个看 DB 时钟，边界上就会出现
     * "出价认为还没过期、落锤认为已到期"的错位。Redis 的 endMillis 由 DB 时钟在开拍时写下，
     * 这个偏差只影响"实际结束时刻比计划早或晚几秒"，不影响一货不卖两人 ——
     * 互斥由 Lua 的单线程串行化保证，与时钟无关。
     */
    @Override
    public void settle(AuctionGoods goods) {
        Long goodsId = goods.getGoodsId();
        Integer status = goods.getStatus();
        if (status != null && status == STATUS_SETTLING) {
            // 恢复扫描：冻结已完成，只差第二段。
            finalizeSettle(goodsId);
            return;
        }
        if (status == null || status != STATUS_BIDDING) {
            // 扫描只会给出 1 和 2，走到这里说明调用方传了不该传的行（比如手工改过状态的脏数据）。
            // 宁可跳过也不能对它调 settle —— 冻结一件不在竞拍的拍品会抹掉它的热态。
            log.warn("拍品状态既非竞拍中也非结算中，跳过落锤 goodsId={}, status={}", goodsId, status);
            return;
        }
        if (!freeze(goods)) {
            return;
        }
        // 第一段成功就立刻接第二段，不等下一轮扫描：落锤是全场注意力最集中的时刻，
        // 多等一个扫描周期会让"成交"这条推送晚一拍。
        finalizeSettle(goodsId);
    }

    /**
     * 第一段：到期判定与冻结在 Redis 里一次原子完成，再把快照回写 DB。
     *
     * @return true 表示已进入结算中（无论是本次冻结还是被别处冻结），可以接第二段
     */
    private boolean freeze(AuctionGoods goods) {
        Long goodsId = goods.getGoodsId();
        // 未到期时 Lua 不动热态（2-1 起扫描器每轮扫全部竞拍中拍品，未到期的都回 NOT_DUE）。
        SettleOutcome outcome = bidHotStateStore.settle(goodsId, clock.millis(),
                settleProperties.rankTtlSeconds());
        if (outcome.isNotDue()) {
            log.debug("拍品尚未到期（首手窗口或重置周期未走完）goodsId={}, 结束时刻epochMillis={}", goodsId, outcome.endMillis());
            return false;
        }
        if (outcome.isNotFound()) {
            return recoverWhenHotStateMissing(goods);
        }

        BigDecimal dealPrice = MoneyUtils.toYuan(outcome.priceFen());
        int rows = auctionGoodsMapper.markSettling(goodsId, dealPrice, outcome.topUserId(),
                toLocalDateTime(outcome.topBidTimeMillis()), outcome.bidCount(), outcome.extendCount());
        if (rows == 0) {
            // 热态已被我方冻结，DB 却已不是竞拍中 —— 只能是被别处改了状态（运营取消等）。
            // 这是需要人工介入的不一致，必须 ERROR 而不是 WARN。
            log.error("拍品已冻结但结算快照回写失败（DB 状态已不是竞拍中）goodsId={}, 快照status={}, 成交价={}",
                    goodsId, goods.getStatus(), dealPrice);
            return false;
        }
        log.info("拍品落锤冻结 goodsId={}, 成交价={}元, 最高出价人={}, 出价次数={}, 顺延次数={}（2-1 起恒 0）",
                goodsId, dealPrice, outcome.topUserId(), outcome.bidCount(), outcome.extendCount());
        return true;
    }

    /**
     * 热态不存在时的兜底（1-6）。
     * <p>
     * NOT_FOUND 有两种可能，必须重查 DB 区分：
     * 1. DB 已是 status=2 —— 别的实例已经冻结并回写了（多实例并发落锤的正常情形），直接接第二段；
     * 2. DB 仍是 status=1 —— 热态真的丢了（Redis 重启、键被逐出、开拍时播种失败）。
     * <p>
     * 【为什么热态丢了绝不能直接判流拍】
     * 明明有人出了价、只是缓存没了，却说"无人出价、流拍"，这是资损方向的错误。
     * bid_record 是不可丢的真相源，按它重建快照才是正确姿势（与出价链路的灾难恢复同源）。
     * <p>
     * 【顺延次数为什么只能记 0】
     * 2-1 取消防绝杀顺延后，正常路径也恒为 0；本路径同样记 0。
     * 即使将来恢复顺延，顺延只发生在 Redis 里、流水不记录它，
     * 任何事后推算都会把"到顶未顺延"与"顺延了"混为一谈 —— 不应伪造一个看起来正常的数值。
     *
     * @return true 表示 DB 现在处于结算中，可以接第二段
     */
    private boolean recoverWhenHotStateMissing(AuctionGoods goods) {
        Long goodsId = goods.getGoodsId();
        AuctionGoods latest = auctionGoodsMapper.selectById(goodsId);
        if (latest == null) {
            log.warn("拍品热态不存在，DB 里也查不到该拍品，跳过落锤 goodsId={}", goodsId);
            return false;
        }
        if (latest.getStatus() != null && latest.getStatus() == STATUS_SETTLING) {
            log.debug("热态已不存在但 DB 已是结算中（别处已冻结），交给第二段 goodsId={}", goodsId);
            return true;
        }
        if (latest.getStatus() == null || latest.getStatus() != STATUS_BIDDING) {
            log.warn("热态不存在且 DB 状态非竞拍中，跳过落锤 goodsId={}, status={}", goodsId, latest.getStatus());
            return false;
        }

        BidRecord top = bidRecordMapper.selectTopValidByGoodsId(goodsId);
        long validCount = bidRecordMapper.countValidByGoodsId(goodsId);
        BigDecimal dealPrice = top != null ? top.getBidPrice() : latest.getStartPrice();
        Long topUserId = top != null ? top.getUserId() : null;
        LocalDateTime topBidTime = top != null ? top.getServerTime() : null;
        int bidCount = (int) validCount;
        log.warn("拍品热态丢失，按 bid_record 重建结算快照 goodsId={}, 有效出价={}次, 最高出价人={}, 成交价={}元；顺延次数记 0",
                goodsId, bidCount, topUserId, dealPrice);

        int rows = auctionGoodsMapper.markSettling(goodsId, dealPrice, topUserId, topBidTime, bidCount, 0);
        if (rows == 0) {
            log.error("热态丢失重建快照回写失败（DB 状态已不是竞拍中）goodsId={}, status={}", goodsId, latest.getStatus());
            return false;
        }
        return true;
    }

    /**
     * 第二段：结算中 → 已成交/已流拍，并清掉房间的"当前拍品"，最后推一条落锤事件。
     * <p>
     * 【为什么先重查一次 DB】
     * 两条来路都需要最新行：恢复扫描给的是扫描时的快照（actual_end_time 可能还没写），
     * 刚冻结的那条更是 status=1 的旧行。第二段的判定（有没有最高出价人）与事件内容
     * （落锤时刻、成交价）都只能取自冻结之后的那一行。
     * <p>
     * 【为什么状态推进与房间清理必须同事务】
     * 一旦 status 变成 3/4，恢复扫描就不再捞它了 —— 房间清理若失败就再也没人收拾，
     * 留下一间"当前拍品指向已落锤拍品"的房间。同事务后，失败即回滚，
     * 拍品仍停在 status=2，下一轮被重新捞出来重试。
     * <p>
     * 【为什么订单也在本事务内创建（1-7/b）】
     * 成交状态与订单必须同生共死：若订单在事务外创建，状态已提交而建单失败，
     * 拍品就成了"已成交但没有订单"的悬空事实 —— 恢复扫描不会再捞它（status 已是 3），
     * 没有任何一方会补建。放进事务后，建单失败即回滚，拍品留在 status=2 下轮重试；
     * 上次尝试生成的订单号随回滚消失，重试重新生成，无残留、无需补偿。
     * 流拍不建单 —— order 域只对"成交事实"负责，流拍判定留在拍卖侧。
     * <p>
     * 【为什么房间清理命中 0 行不算失败】
     * 第二段可能因重试而延迟执行，那时主播可能已经开了下一件拍品；
     * 房间也可能已下播。这两种"没命中"都是正常结果，不能据此回滚成交。
     */
    private void finalizeSettle(Long goodsId) {
        AuctionGoods latest = auctionGoodsMapper.selectById(goodsId);
        if (latest == null || latest.getStatus() == null || latest.getStatus() != STATUS_SETTLING) {
            log.debug("第二段跳过：拍品不在结算中（已被别处推完，或第一段尚未成功）goodsId={}, status={}",
                    goodsId, latest == null ? null : latest.getStatus());
            return;
        }

        // 成交还是流拍只看有没有最高出价人：快照在第一段已回写，这里不再查 Redis 或流水。
        int finalStatus = latest.getTopUserId() != null ? STATUS_SOLD : STATUS_UNSOLD;
        Long roomId = latest.getRoomId();

        Integer rows = transactionTemplate.execute(tx -> {
            int advanced = auctionGoodsMapper.finishSettle(goodsId, finalStatus);
            if (advanced == 0) {
                return 0;
            }
            if (finalStatus == STATUS_SOLD) {
                // 建单加入本事务（理由见方法头注释）。重跑时撞 uk_goods，
                // 由 order 域做幂等返回，不会产生第二张订单。
                orderCommandApi.createForSoldGoods(buildOrderCommand(latest));
            }
            int roomRows = roomCommandApi.clearCurrentGoods(roomId, goodsId);
            if (roomRows == 0) {
                log.debug("房间当前拍品已不是本拍品（主播已开下一件或房间已下播），无需清理 goodsId={}, roomId={}",
                        goodsId, roomId);
            }
            return advanced;
        });
        if (rows == null || rows == 0) {
            // 并发下别的实例已推完：不是错误，记 DEBUG 即可（每轮扫描都可能遇到）。
            log.debug("第二段未推进：状态守卫未命中 goodsId={}", goodsId);
            return;
        }

        log.info("拍品落锤完成 goodsId={}, roomId={}, 终态={}, 成交价={}元, 买受人={}, 出价次数={}",
                goodsId, roomId, finalStatus == STATUS_SOLD ? "已成交" : "已流拍",
                latest.getCurrentPrice(), latest.getTopUserId(), latest.getBidCount());
        // 阶段5-1 指标：落锤次数（成交/流拍）+ 调度滞后（实际落锤时刻 - 计划结束时刻）
        String settleResult = finalStatus == STATUS_SOLD ? "sold" : "unsold";
        meterRegistry.counter("livebid.settle", "result", settleResult).increment();
        if (latest.getActualEndTime() != null) {
            long endMillis = latest.getActualEndTime().atZone(clock.getZone()).toInstant().toEpochMilli();
            long lagMillis = Math.max(0L, clock.millis() - endMillis);
            Timer.builder("livebid.settle.lag").tag("result", settleResult)
                    .register(meterRegistry)
                    .record(lagMillis, TimeUnit.MILLISECONDS);
        }
        // 推送放在事务提交之后（execute 返回即已提交）：推送是尽力送达，
        // 绝不能因为它失败而回滚一件已经成交的拍品。
        publishSettleEvent(latest);
        // 3-3 平台联动：同样在提交之后，异步执行且吞异常 —— 平台不可用绝不能回滚成交结果
        notifyPlatformSettle(latest);
    }

    /**
     * 组装建单命令（1-7/b）。
     * <p>
     * 快照字段（商品名、成交价、买卖双方、落锤时刻）全部取自 latest ——
     * 第一段回写后的权威行，不再回查拍品或 Redis。唯一需要回查的是
     * finalBidId（决定成交的那笔出价流水 ID）：auction_goods 没有这一列，
     * 只能按"有效出价里价格最高的那条"取（理由见 BidRecordMapper 的注释），
     * 且必须校验它与结算快照一致才敢用 —— 见 resolveFinalBidId。
     */
    private OrderCreateCommand buildOrderCommand(AuctionGoods goods) {
        BidRecord top = bidRecordMapper.selectTopValidByGoodsId(goods.getGoodsId());
        return new OrderCreateCommand(
                goods.getGoodsId(),
                goods.getRoomId(),
                goods.getTopUserId(),
                goods.getSellerId(),
                goods.getGoodsName(),
                goods.getCurrentPrice(),
                resolveFinalBidId(goods, top),
                goods.getActualEndTime());
    }

    /**
     * 从最高有效流水解析 finalBidId，与结算快照不符时宁缺毋滥（1-7/b）。
     * <p>
     * 【为什么不能无脑取最高流水的 record_id】
     * 出价链路是"Lua 接受 → 同步落库"，两者之间有毫秒级窗口：若最后一笔出价刚被
     * Lua 接受、流水还没插入 bid_record 时恰好被本段冻结，DB 里"价格最高的流水"
     * 就是<b>上一笔</b>。此时取它等于给订单记一个错的溯源依据 —— 对账时把成交
     * 归因到错误的出价人，比缺一个流水号麻烦得多。
     * 只有价格与买受人都一致才使用，不一致记 null 并留 WARN：
     * 订单没有 finalBidId 只是"溯源链断了一节"，写错则是"溯源链指向错误事实"。
     */
    private Long resolveFinalBidId(AuctionGoods goods, BidRecord top) {
        if (top == null) {
            // 正常路径下快照有 topUserId 就必然有流水（同步落库）；恢复路径更是从流水重建的快照。
            // 走到这里只可能是落库窗口的极端形态，如实记空。
            log.warn("成交拍品查不到有效出价流水，finalBidId 记空 goodsId={}, 买受人={}",
                    goods.getGoodsId(), goods.getTopUserId());
            return null;
        }
        boolean samePrice = top.getBidPrice() != null && goods.getCurrentPrice() != null
                && top.getBidPrice().compareTo(goods.getCurrentPrice()) == 0;
        boolean sameUser = Objects.equals(top.getUserId(), goods.getTopUserId());
        if (!samePrice || !sameUser) {
            log.warn("最高有效流水与结算快照不一致，finalBidId 记空 goodsId={}, 快照价={}, 快照买受人={}, 流水价={}, 流水出价人={}",
                    goods.getGoodsId(), goods.getCurrentPrice(), goods.getTopUserId(),
                    top.getBidPrice(), top.getUserId());
            return null;
        }
        return top.getRecordId();
    }

    /**
     * 组装并发布落锤事件（1-6）。
     * <p>
     * 【为什么整体包在 try 里】
     * 与发布实现的"吞异常"是两道防线：那边保证 Redis/序列化失败不抛，
     * 这边保证查最终榜单时出的任何意外（Redis 抖动、昵称查询超时）都不会
     * 把一件已经成交的拍品变成一条 ERROR。
     * <p>
     * 【流拍时 rankDiff 为什么是 null】
     * 没人出价就没有榜单。前端按 type 分支处理：成交展示最终榜单，流拍展示"本场流拍"。
     */
    private void publishSettleEvent(AuctionGoods goods) {
        try {
            List<RankEntry> top = bidRankService.top(goods.getGoodsId(), PUSH_RANK_TOP);
            RankDiff finalRank = top.isEmpty() ? null : new RankDiff(1, top.size(), top);
            long endMillis = goods.getActualEndTime() == null ? 0L
                    : goods.getActualEndTime().atZone(clock.getZone()).toInstant().toEpochMilli();
            roomEventPublisher.publish(new RoomEvent(
                    RoomEvent.TYPE_SETTLE,
                    goods.getRoomId(),
                    goods.getGoodsId(),
                    goods.getTopUserId() == null ? 0L : goods.getTopUserId(),
                    goods.getCurrentPrice(),
                    goods.getBidCount() == null ? 0 : goods.getBidCount(),
                    endMillis,
                    finalRank));
        } catch (Exception e) {
            log.warn("落锤事件推送失败（不影响成交结果）goodsId={}, roomId={}, 原因={}",
                    goods.getGoodsId(), goods.getRoomId(), e.getMessage());
        }
    }

    /**
     * 向平台同步落锤结果（3-3 出站联动）。
     * <p>
     * 【为什么在提交之后且不再 try-catch】
     * 与 publishSettleEvent 同一个位置纪律：事务已提交，同步失败绝不能把成交变回未结算。
     * 异常防护在 PlatformSyncApi 实现的契约里（异步入队 + 任务壳吞异常），这里按普通调用即可。
     * <p>
     * 【settledAtMillis 的取法】
     * 优先用落锤时刻 actual_end_time（快照字段，DB 写入时按统一 Clock 换算过），
     * 为空（理论上只有脏数据）时退回当前钟点 —— 不能传 0，平台模型要求正的本地时钟时刻。
     */
    private void notifyPlatformSettle(AuctionGoods goods) {
        long settledAtMillis = goods.getActualEndTime() == null ? clock.millis()
                : goods.getActualEndTime().atZone(clock.getZone()).toInstant().toEpochMilli();
        platformSyncApi.onGoodsAuctionSettled(new PlatformBidResultCommand(
                goods.getRoomId(),
                goods.getGoodsId(),
                goods.getTopUserId() != null,
                goods.getTopUserId() == null ? 0L : goods.getTopUserId(),
                goods.getCurrentPrice(),
                goods.getBidCount() == null ? 0 : goods.getBidCount(),
                settledAtMillis));
    }

    /**
     * epoch 毫秒 → LocalDateTime（可空）。
     * <p>
     * 无人出价时 Lua 回 0，0 不是有效时刻而应当是"没有" —— 传 0 会让 DB 里出现 1970 年的 top_bid_time，
     * 与"从未有人出价"混为一谈。时区取自统一 Clock（Asia/Shanghai），与开拍时换算 endMillis 一致。
     */
    private LocalDateTime toLocalDateTime(long epochMillis) {
        if (epochMillis <= 0) {
            return null;
        }
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), clock.getZone());
    }
}
