package com.chaos.livebid.auction.service.impl;

import com.chaos.livebid.api.CurrentUser;
import com.chaos.livebid.api.CurrentUserApi;
import com.chaos.livebid.api.RankDiff;
import com.chaos.livebid.api.RoomEvent;
import com.chaos.livebid.api.RoomEventPublisher;
import com.chaos.livebid.auction.api.AuctionResultCode;
import com.chaos.livebid.auction.config.AuctionRuleProperties;
import com.chaos.livebid.auction.dto.BidRequest;
import com.chaos.livebid.auction.dto.BidResultVO;
import com.chaos.livebid.auction.dto.GoodsLiveVO;
import com.chaos.livebid.auction.entity.AuctionGoods;
import com.chaos.livebid.auction.entity.BidRecord;
import com.chaos.livebid.auction.entity.BidRejectReason;
import com.chaos.livebid.auction.mapper.AuctionGoodsMapper;
import com.chaos.livebid.auction.mapper.BidRecordMapper;
import com.chaos.livebid.auction.redis.BidHotStateStore;
import com.chaos.livebid.auction.redis.BidIdempotencyGuard;
import com.chaos.livebid.auction.redis.BidOutcome;
import com.chaos.livebid.auction.redis.BidRedisKeys;
import com.chaos.livebid.auction.redis.GoodsHotSnapshot;
import com.chaos.livebid.auction.service.BidRankService;
import com.chaos.livebid.auction.service.BidService;
import com.chaos.livebid.auction.util.MoneyUtils;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

/**
 * 出价编排实现（b2~b6）。
 * <p>
 * 【一次出价的完整链路，以及每一步"为什么"】
 * 1. 资格：只有观众能出价（用户拍板）。商家是卖方、运营是监管方，下场竞拍会破坏公平。
 * 2. 查 MySQL 只为拿 roomId（流水的冗余列，NOT NULL）；<b>价格与状态一律不读 MySQL</b>——
 *    竞拍中 auction_goods.current_price 是冷快照、不更新，权威热态在 Redis。
 * 3. 元转分，进 Redis 边界（见 MoneyUtils）。
 * 4. 幂等第一道防线（快）：SETNX 标记 requestId，命中重复即秒拒——<b>必须在 FCALL 之前</b>，
 *    否则重复请求会先把价格/次数错误推进，再被拦下就已脏了热态。
 * 5. 一次 FCALL 原子完成"竞拍中?→未过期?→加价够?→推进热态并重置结束时刻（2-1 新规则）"。并发出价在 Redis 单线程内
 *    串行化，不会双写最高价——这是整个竞拍系统正确性的基石，比"读改写+乐观锁重试"少两次往返。
 *    重置在同一个原子操作里完成：先判过期、再判加价、最后才重置，顺序反了会让已结束的拍品
 *    被迟到的出价"复活"；每手有效出价把结束时刻重置为 now + 静默窗口 + 确认窗口（默认 10s），
 *    原防绝杀顺延（b6）已整体取消。
 * 6. 被拒（40905/40906/40907）→ 也落一条 status=0 的流水，写明 reject_reason（b4）。它是分析数据、
 *    非权威数据，写失败只告警、绝不影响「拒绝」这个结论；403/404/40908 不落库（理由见 recordRejected）。
 * 7. 被接受 → 立即写有效流水。bid_record 是"绝不能丢"的真相源：Redis 挂了按它重放重建热态，
 *    落锤成交也以它（而非可能失真的缓存）为最终裁决。prev_price 用 Lua 原子返回的旧价，是链校验锚点。
 *    <b>重放与校验必须沿 prev→bid 链走，不能按 server_time 排序</b>：server_time 由 DB 生成、是 insert 时刻，
 *    并发下落库顺序 ≠ Redis 执行顺序（b5 压测实测：按时间排序会断链，沿链校验则零违例）。
 *    插入时捕获 uk_request_id 冲突，是幂等的第二道防线（可靠）：兜住 SETNX 因主从切换丢 key
 *    或 TTL 过期而漏掉的重复。<b>缓存提供性能，数据库唯一索引提供正确性。</b>
 * <p>
 * 【为什么 bid 方法不加 @Transactional】
 * 核心写是 Redis（FCALL）+ 一条 MySQL insert，两者本就无分布式事务。加 @Transactional 只会
 * 让这条 insert 挂在一个空事务里、白占连接，且给人"Redis 与 MySQL 原子"的错觉。真相是：
 * 先推进 Redis 再写流水，写失败靠重试+告警+重放对账兜底（一致性模型见 12-09 日志）。b2 先不引入事务。
 */
@Slf4j
@Service
public class BidServiceImpl implements BidService {

    /** bid_record.status：1 有效 */
    private static final int RECORD_STATUS_VALID = 1;
    /** bid_record.status：0 被拒。被拒也落库，供洪峰特征分析与攻击识别（b4） */
    private static final int RECORD_STATUS_REJECTED = 0;

    /** auction_goods.status：竞拍中 */
    private static final int GOODS_STATUS_BIDDING = 1;

    /** auction_goods.status：结算中（已冻结，只差把结果写完） */
    private static final int GOODS_STATUS_SETTLING = 2;

    /** auction_goods.status：已成交 */
    private static final int GOODS_STATUS_SOLD = 3;

    /** auction_goods.status：已流拍 */
    private static final int GOODS_STATUS_UNSOLD = 4;

    /**
     * 推送里附带的榜单条数（1-5）。
     * 与 REST 排行榜的默认 top 一致：前端只展示前 10 名，推送里带 100 名是纯浪费。
     */
    private static final int PUSH_RANK_TOP = 10;

    private final AuctionGoodsMapper auctionGoodsMapper;
    private final CurrentUserApi currentUserApi;
    private final BidIdempotencyGuard bidIdempotencyGuard;
    private final BidHotStateStore bidHotStateStore;
    private final BidRecordMapper bidRecordMapper;
    private final BidRankService bidRankService;
    private final RoomEventPublisher roomEventPublisher;
    private final AuctionRuleProperties ruleProperties;
    private final Clock clock;
    private final MeterRegistry meterRegistry;
    private final Timer bidDurationTimer;

    public BidServiceImpl(AuctionGoodsMapper auctionGoodsMapper,
                          CurrentUserApi currentUserApi,
                          BidIdempotencyGuard bidIdempotencyGuard,
                          BidHotStateStore bidHotStateStore,
                          BidRecordMapper bidRecordMapper,
                          BidRankService bidRankService,
                          RoomEventPublisher roomEventPublisher,
                          AuctionRuleProperties ruleProperties,
                          Clock clock,
                          MeterRegistry meterRegistry) {
        this.auctionGoodsMapper = auctionGoodsMapper;
        this.currentUserApi = currentUserApi;
        this.bidIdempotencyGuard = bidIdempotencyGuard;
        this.bidHotStateStore = bidHotStateStore;
        this.bidRecordMapper = bidRecordMapper;
        this.bidRankService = bidRankService;
        this.roomEventPublisher = roomEventPublisher;
        this.ruleProperties = ruleProperties;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
        this.bidDurationTimer = Timer.builder("livebid.bid.duration")
                .description("出价处理耗时（从进入 service 到落库/拒绝返回）")
                .register(meterRegistry);
    }

    @Override
    public BidResultVO bid(Long goodsId, BidRequest request) {
        long startNanos = System.nanoTime();
        if (goodsId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "goodsId 不能为空");
        }
        CurrentUser user = currentUserApi.require();
        // 出价资格：只有观众（role0）。商家/运营一律 403，与拍品写操作"观众一律 403"正好相反——
        // 那边是"经营动作排除观众"，这边是"竞拍动作只允许观众"。
        if (!user.isAudience()) {
            throw new BusinessException(CommonResultCode.FORBIDDEN, "只有观众可以出价");
        }

        // 只取 roomId 这个静态归属；不读 current_price（冷快照，竞拍中不更新）。
        AuctionGoods goods = auctionGoodsMapper.selectById(goodsId);
        if (goods == null) {
            throw new BusinessException(AuctionResultCode.GOODS_NOT_FOUND);
        }

        long bidFen = MoneyUtils.toFen(request.getBidPrice());
        // 3-1 时钟对齐：判定时刻取自统一 Clock（与落锤同一来源，不再直接读系统时钟）
        long nowMillis = clock.millis();

        // 幂等第一道防线（快）：SETNX 秒拒重复 requestId，必须在 FCALL 推进热态之前——
        // 否则重复请求会先把价格/次数错误抬高，再被 DB 唯一键拦下时热态已脏。
        if (!bidIdempotencyGuard.tryAcquire(request.getRequestId())) {
            countRejected("DUPLICATE");
            throw new BusinessException(AuctionResultCode.BID_DUPLICATE);
        }

        // 核心：一次 FCALL 原子校验并推进。
        BidOutcome outcome = bidHotStateStore.bid(goodsId, bidFen, user.userId(), nowMillis);
        if (!outcome.isOk()) {
            // 被拒也落库（b4）：先写 status=0 的流水供分析，再抛业务拒绝异常。
            // 被拒流水只是分析数据，写失败不影响「拒绝」这个结论（见 recordRejected）。
            RejectDecision decision = decideReject(outcome, goodsId);
            // 阶段5-1 指标：被拒计数按归因原因打标（PRICE_TOO_LOW / STATUS_NOT_ALLOW / ENDED）
            countRejected(BidRejectReason.fromLuaCode(decision.code()).name());
            bidDurationTimer.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
            recordRejected(goodsId, goods.getRoomId(), user.userId(), request, decision);
            throw rejectException(decision.code(), outcome);
        }

        // 出价被接受 → 立即写有效流水（不可丢的真相源）。
        BidRecord record = new BidRecord();
        record.setRequestId(request.getRequestId());
        record.setGoodsId(goodsId);
        record.setRoomId(goods.getRoomId());
        record.setUserId(user.userId());
        record.setBidPrice(request.getBidPrice());
        record.setPrevPrice(MoneyUtils.toYuan(outcome.prevPriceFen()));
        record.setStatus(RECORD_STATUS_VALID);
        record.setClientTime(toLocalDateTime(request.getClientTime()));
        // server_time / create_time 由 DB 生成（时钟权威单一，见 BidRecordMapper.xml）
        try {
            bidRecordMapper.insert(record);
        } catch (DuplicateKeyException e) {
            // 幂等第二道防线（可靠）：SETNX 漏了（Redis 主从切换丢 key，或 300s TTL 过期后迟到的重复），
            // uk_request_id 兜底。走到这里说明这条重复请求已通过 FCALL 推进了热态——属极端路径：
            // 正常重复会先被 Lua 的加价校验拒成 40907（价格已被首次出价抬到重复值，再出同价必然不够）。
            // 记 WARN 供对账，被误抬的热态可由 bid_record 重放校正（见 BidRecord.prevPrice 注释）。
            log.warn("出价幂等 DB 兜底命中：requestId={} 已存在，拒绝重复出价 goodsId={}, userId={}",
                    request.getRequestId(), goodsId, user.userId());
            countRejected("DUPLICATE");
            throw new BusinessException(AuctionResultCode.BID_DUPLICATE);
        }

        // 阶段5-1 指标：被接受计数 + 处理耗时（拒绝/重复路径已分别在各自分支计数）。
        // 注意：与 countRejected 使用同一组标签键（result + reason），否则 Prometheus 注册表
        // 会因同名计数器标签集不一致而丢弃后者（reason 固定为 none）
        meterRegistry.counter("livebid.bid.requests", "result", "accepted", "reason", "none").increment();
        bidDurationTimer.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);

        log.info("出价成功 goodsId={}, userId={}, prev={}分, new={}分, 累计={}次",
                goodsId, user.userId(), outcome.prevPriceFen(), outcome.newPriceFen(), outcome.count());

        // 推送给房间里的所有连接（1-5）。放在写流水之后：流水是"绝不能丢"的真相源，
        // 推送只是锦上添花，顺序反了会让"流水写失败"与"已经通知出去了"同时发生。
        // 发布实现自己吞异常（见 RoomEventPublisher 契约），推送失败绝不影响出价结论。
        publishBidEvent(goodsId, goods.getRoomId(), user.userId(), outcome);

        return new BidResultVO(MoneyUtils.toYuan(outcome.newPriceFen()), (int) outcome.count(),
                toLocalDateTime(outcome.endMillis()));
    }

    /**
     * 竞拍热态快照（2-1）：中途进房/刷新者的对齐入口。
     * <p>
     * 【为什么只读 Redis 不查 DB】
     * 商品列表已经给了冷快照（状态、起拍价、加价幅度）；本接口只回答"现在竞拍跑到哪了"：
     * 当前价、领先者、真实结束时刻与阶段。热态键不在（未开拍/已落锤/热态丢失）就明确回 running=false，
     * 由前端按列表里的 status 展示静态信息 —— 在这里回查 DB 去区分三种不在的情形，
     * 只是把冷数据再复制一遍。
     * <p>
     * 【phase 判定与 Lua 的分工】
     * 规则参数（quietMillis/confirmMillis）在开拍时随热态播种，
     * 热态在则用它手里的真实参数（与 endMillis 同一来源），热态不在则回退到平台当前配置。
     * 确认期开始的判定：now >= endMillis - confirmMillis（即最后一手已过静默窗口）。
     */
    @Override
    public GoodsLiveVO live(Long goodsId) {
        if (goodsId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "goodsId 不能为空");
        }
        // 3-1 时钟对齐：phase 判定与快照下发的 serverTimeMillis 取同一时刻——
        // 前端拿它校准本机时钟偏移，确保本地推算的确认期与这里判定的基准一致。
        long nowMillis = clock.millis();
        GoodsHotSnapshot snapshot = bidHotStateStore.snapshot(goodsId);
        if (snapshot == null) {
            return new GoodsLiveVO(false, null, null, null, null, null,
                    ruleProperties.quietMillis(), ruleProperties.confirmMillis(), nowMillis);
        }
        String phase;
        if (snapshot.topUserId() == null) {
            phase = GoodsLiveVO.PHASE_WAITING_FIRST_BID;
        } else if (nowMillis >= snapshot.endMillis() - snapshot.confirmMillis()) {
            phase = GoodsLiveVO.PHASE_CLOSING;
        } else {
            phase = GoodsLiveVO.PHASE_QUIET;
        }
        return new GoodsLiveVO(true,
                MoneyUtils.toYuan(snapshot.priceFen()),
                snapshot.count(),
                snapshot.endMillis(),
                snapshot.topUserId(),
                phase,
                snapshot.quietMillis(),
                snapshot.confirmMillis(),
                nowMillis);
    }

    /** 阶段5-1 指标：被拒出价计数（result=rejected + reason 标签） */
    private void countRejected(String reason) {
        meterRegistry.counter("livebid.bid.requests", "result", "rejected", "reason", reason).increment();
    }

    /**
     * 组装并发布一次出价事件（1-5）。
     * <p>
     * 【为什么 diff 的两个名次直接用 Lua 返回的】
     * 它们与价格推进同处一个原子操作，是唯一可信的"出价前后名次"。
     * 这里再查一次 Redis 算名次的话，中间会被别的出价插队，算出的区间就会把不该动的人算进来。
     * <p>
     * 【为什么整体包在 try 里】
     * 与发布实现的"吞异常"是两道防线：那边保证 Redis/序列化失败不抛，
     * 这边保证算 diff 时出的任何意外（Redis 抖动、昵称查询超时）都不会把一次已成功的出价变成 500。
     */
    private void publishBidEvent(Long goodsId, Long roomId, Long userId, BidOutcome outcome) {
        try {
            RankDiff diff = bidRankService.diff(goodsId, outcome.prevRank(), outcome.newRank(), PUSH_RANK_TOP);
            roomEventPublisher.publish(new RoomEvent(
                    RoomEvent.TYPE_BID,
                    roomId,
                    goodsId,
                    userId,
                    MoneyUtils.toYuan(outcome.newPriceFen()),
                    (int) outcome.count(),
                    outcome.endMillis(),
                    diff));
        } catch (Exception e) {
            log.warn("出价事件推送失败（不影响出价结果）goodsId={}, roomId={}, 原因={}",
                    goodsId, roomId, e.getMessage());
        }
    }

    /**
     * 把拒绝码翻译成业务异常。用 switch 表达式穷举三个码，
     * default 抛 IllegalStateException —— 出现未知码是程序错误（Lua 与 Java 契约漂移），必须炸出来而非静默。
     *
     * @param code 最终拒绝码（可能已被 {@link #decideReject} 从 Lua 的原始码翻译过）
     */
    private BusinessException rejectException(int code, BidOutcome outcome) {
        return switch (code) {
            case BidRedisKeys.CODE_STATUS_NOT_ALLOW ->
                    new BusinessException(AuctionResultCode.BID_NOT_IN_PROGRESS);
            case BidRedisKeys.CODE_ENDED ->
                    new BusinessException(AuctionResultCode.BID_ENDED);
            case BidRedisKeys.CODE_PRICE_TOO_LOW ->
                    new BusinessException(AuctionResultCode.BID_PRICE_TOO_LOW,
                            "出价必须高于当前价（当前 " + MoneyUtils.toYuan(outcome.currentPriceFen())
                                    + " 元）至少一个加价幅度");
            default -> throw new IllegalStateException("未知的出价返回码：" + code);
        };
    }

    /**
     * 决定一次被拒出价的最终归因：拒绝码 + 落库的 prev_price（1-6）。
     * <p>
     * 【为什么热态不存在时还要回查 DB】
     * Lua 只看得到「热态 key 不在」，分不清<b>未开拍</b>与<b>已落锤</b>——两者都回 CODE_STATUS_NOT_ALLOW。
     * 1-6 之前这不是问题：过期拍品会一直停在竞拍中，由 Lua 的 CODE_ENDED 覆盖「已结束」。
     * 落锤调度上线后，过期拍品 1 秒内就被冻结并删掉热态，迟到的出价全部落进「不在竞拍中」，
     * 对用户说的是「还没开始」，与事实相反。DB 的 status 是唯一能区分这两者的权威，
     * 所以这一支必须回查；它是低频路径（只有热态不存在时才多一次主键查询），不值得为它改 Lua。
     * <p>
     * 【为什么不在 Lua 里判】
     * Lua 判不了 DB；把 status 复制进 Redis 又多一份会漂移的状态，两边不一致时更难查。
     * <p>
     * 【prev_price 为什么取 DB 的 current_price】
     * 落锤后 DB 的 current_price 就是成交价（流拍为起拍价），正是「被拒那一刻的当前价」；
     * 而 Lua 在热态不存在时只能回 0，记 0 元会被下游误读成「当时当前价是 0 元」。
     */
    private RejectDecision decideReject(BidOutcome outcome, Long goodsId) {
        if (outcome.code() != BidRedisKeys.CODE_STATUS_NOT_ALLOW) {
            return new RejectDecision(outcome.code(), rejectedPrevPrice(outcome));
        }
        AuctionGoods latest = auctionGoodsMapper.selectById(goodsId);
        Integer status = latest == null ? null : latest.getStatus();
        if (status != null && (status == GOODS_STATUS_SETTLING || status == GOODS_STATUS_SOLD
                || status == GOODS_STATUS_UNSOLD)) {
            return new RejectDecision(BidRedisKeys.CODE_ENDED, latest.getCurrentPrice());
        }
        if (status != null && status == GOODS_STATUS_BIDDING) {
            // 热态丢了（Redis 重启/逐出/播种失败），或正好卡在「Lua 已冻结、DB 尚未回写」的间隙。
            // 两种情况都不该放行出价，但都值得留痕：前者要靠落锤侧按 bid_record 重建快照。
            log.warn("拍品热态不存在但 DB 仍为竞拍中（热态丢失或正处落锤间隙），出价按「不在竞拍中」拒绝 goodsId={}", goodsId);
        }
        return new RejectDecision(outcome.code(), null);
    }

    /** 一次被拒出价的最终归因：拒绝码（落库与抛异常共用）+ 落库的 prev_price。 */
    private record RejectDecision(int code, BigDecimal prevPrice) {
    }

    /**
     * 被拒的出价也落库（b4）：status=0 + reject_reason，供洪峰特征分析与攻击识别。
     * <p>
     * 【落库范围为何只有这三种拒绝】
     * 只有「已通过资格与存在性校验、到达 FCALL 并被 Lua 拒绝」的出价才落库。403（商家/运营越权）
     * 不落——那是鉴权层事件，混进「出价流水」会污染表语义，应用日志已有 WARN；404（拍品不存在）
     * 不落——查不到拍品就拿不到 room_id（NOT NULL），物理上无法落库；40908（重复）不落——
     * 该 requestId 已被首次占用，再插会撞 uk_request_id，反而破坏幂等的 DB 防线。
     * <p>
     * 【写失败为何只告警（撞唯一键除外）】
     * 被拒流水是分析数据、非权威数据，写失败绝不能把一个本该被拒的出价变成 500，更不能因此误放行——
     * 失败方向要安全：拒绝这个结论必须照常生效。有效流水（status=1）才「绝不能丢」，写失败照旧抛。
     * <p>
     * 撞 DuplicateKeyException 则例外：说明该 requestId 已被占用（首次请求可能成功也可能被拒），
     * 即这是一次重复请求，与有效路径的 DB 兜底一致，判 40908 而非照原拒绝码返回。
     */
    private void recordRejected(Long goodsId, Long roomId, Long userId, BidRequest request, RejectDecision decision) {
        BidRecord record = new BidRecord();
        record.setRequestId(request.getRequestId());
        record.setGoodsId(goodsId);
        record.setRoomId(roomId);
        record.setUserId(userId);
        record.setBidPrice(request.getBidPrice());
        record.setPrevPrice(decision.prevPrice());
        record.setStatus(RECORD_STATUS_REJECTED);
        // fromLuaCode 对未知码会抛 IllegalStateException（契约漂移要炸出来），放在 try 外：
        // 它是「我们不知道该怎么记」，属程序错误，不能被当成「落库失败」吞掉。
        record.setRejectReason(BidRejectReason.fromLuaCode(decision.code()).name());
        record.setClientTime(toLocalDateTime(request.getClientTime()));
        try {
            bidRecordMapper.insert(record);
        } catch (DuplicateKeyException e) {
            log.warn("被拒出价撞 uk_request_id（SETNX 漏了），判为重复请求 goodsId={}, userId={}, requestId={}",
                    goodsId, userId, request.getRequestId());
            throw new BusinessException(AuctionResultCode.BID_DUPLICATE);
        } catch (Exception e) {
            log.warn("被拒出价落库失败（不影响拒绝结果）goodsId={}, userId={}, reason={}: {}",
                    goodsId, userId, record.getRejectReason(), e.getMessage());
        }
    }

    /**
     * 被拒行的 prev_price：记「被拒那一刻拍品的当前价」。它是个快照、<b>不构成链的一环</b>
     * ——链校验只走 status=1 的行（重放时逐条核对 prev 等于上一条 bid）。
     * <p>
     * STATUS_NOT_ALLOW（热态 key 不存在）时拍品压根没有当前价，Lua 只能回 0，此处记 null 而非 0 元：
     * 0 元会被下游误读成「当时当前价是 0 元」，与「没有当前价」是两回事。
     * 「热态已删但 DB 已落锤」的那一支不走这里：它由 decideReject 直接取 DB 的成交价。
     */
    private static BigDecimal rejectedPrevPrice(BidOutcome outcome) {
        if (outcome.code() == BidRedisKeys.CODE_STATUS_NOT_ALLOW) {
            return null;
        }
        return MoneyUtils.toYuan(outcome.currentPriceFen());
    }

    /** epoch 毫秒 → LocalDateTime（可空）。时区取自统一 Clock（Asia/Shanghai），与 DB 的 serverTimezone 一致。 */
    private LocalDateTime toLocalDateTime(Long epochMillis) {
        if (epochMillis == null) {
            return null;
        }
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), clock.getZone());
    }
}
