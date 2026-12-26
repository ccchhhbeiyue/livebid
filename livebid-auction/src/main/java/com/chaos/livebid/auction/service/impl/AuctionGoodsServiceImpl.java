package com.chaos.livebid.auction.service.impl;

import com.chaos.livebid.api.CurrentUser;
import com.chaos.livebid.api.CurrentUserApi;
import com.chaos.livebid.api.PlatformSyncApi;
import com.chaos.livebid.api.RoomCommandApi;
import com.chaos.livebid.api.RoomQueryApi;
import com.chaos.livebid.auction.api.AuctionResultCode;
import com.chaos.livebid.auction.config .AuctionRuleProperties;
import com.chaos.livebid.auction.dto.AuctionGoodsPageQuery;
import com.chaos.livebid.auction.dto.AuctionGoodsSaveRequest;
import com.chaos.livebid.auction.entity.AuctionGoods;
import com.chaos.livebid.auction.mapper.AuctionGoodsMapper;
import com.chaos.livebid.auction.redis.BidHotStateStore;
import com.chaos.livebid.auction.service.AuctionGoodsService;
import com.chaos.livebid.auction.util.MoneyUtils;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;

/**
 * 拍品服务实现。
 * <p>
 * 【为什么用构造器注入而不是 @Autowired 字段注入】四条理由，按重要性排：
 * 1. 不可变：字段能声明 final，依赖一旦装配就不会被改，也不会出现"运行到一半才发现没注入"；
 * 2. 可测试：单元测试里 new AuctionGoodsServiceImpl(mockMapper, mockCurrentUserApi) 即可，
 *    字段注入必须拉起 Spring 容器或反射塞值，测试成本差一个量级；
 * 3. 依赖超限可见：构造器参数列表长到难看，是"这个类职责过重"的最早信号，
 *    字段注入会把同样的信号藏起来，直到类膨胀到一千行；
 * 4. 失败提前：循环依赖在构造期就会抛 BeanCurrentlyInCreationException 明确指出问题，
 *    字段注入靠 Spring 的三级缓存把循环悄悄兜住，把设计缺陷留到运行期慢慢发作。
 * <p>
 * 【归属与权限：1-1/d 已修】
 * sellerId 不再取自请求体，而由 CurrentUserApi 从当前登录人取 —— IDOR 缺口已堵死。
 * 写操作权限矩阵：观众(role0)一律 403；商家(role1)增删改只认自己；
 * 运营(role2)可下架任何拍品（删除侧），但改内容仍只认自己。
 * 归属守卫写进 SQL 的 WHERE（seller_id），与状态守卫同处一个行锁临界区，
 * 命中 0 行再由点查归因翻译成精确业务码 —— 沿用本文件"先写后查"的一贯模式。
 * <p>
 * 【roomId 存在性校验：1-2/r4 已接】
 * 本库刻意不建外键，参照完整性由应用层兜底：add/update 都经 RoomQueryApi
 * （契约在 api、实现在 room 域）验证房间存在，不存在则 40001 +
 * "所属直播间不存在"—— 孤儿拍品的缺口已堵（详见 validateRoomExists）。
 * <p>
 * 【开拍：1-2/r5】start() 是第一个跨域"写"协作 —— RoomQueryApi.isLiving 读房间状态、
 * RoomCommandApi.updateCurrentGoods 回写当前拍品，两个写（拍品状态 + 房间当前拍品）
 * 由 @Transactional 包成一个本地事务；开拍只认卖家本人、房间须直播中、同房互斥
 * （三个语义均用户拍板，详见 start 注释）。
 */
@Slf4j
@Service
public class AuctionGoodsServiceImpl implements AuctionGoodsService {

    /** 未开始。本阶段唯一的合法初始状态，也是唯一允许编辑/删除的状态 */
    private static final int STATUS_NOT_STARTED = 0;

    private final AuctionGoodsMapper auctionGoodsMapper;
    private final CurrentUserApi currentUserApi;
    private final RoomQueryApi roomQueryApi;
    private final RoomCommandApi roomCommandApi;
    private final BidHotStateStore bidHotStateStore;
    private final AuctionRuleProperties ruleProperties;
    private final Clock clock;
    private final PlatformSyncApi platformSyncApi;

    public AuctionGoodsServiceImpl(AuctionGoodsMapper auctionGoodsMapper,
                                   CurrentUserApi currentUserApi,
                                   RoomQueryApi roomQueryApi,
                                   RoomCommandApi roomCommandApi,
                                   BidHotStateStore bidHotStateStore,
                                   AuctionRuleProperties ruleProperties,
                                   Clock clock,
                                   PlatformSyncApi platformSyncApi) {
        this.auctionGoodsMapper = auctionGoodsMapper;
        this.currentUserApi = currentUserApi;
        this.roomQueryApi = roomQueryApi;
        this.roomCommandApi = roomCommandApi;
        this.bidHotStateStore = bidHotStateStore;
        this.ruleProperties = ruleProperties;
        this.clock = clock;
        this.platformSyncApi = platformSyncApi;
    }

    @Override
    public Long add(AuctionGoodsSaveRequest request) {
        CurrentUser user = currentUserApi.require();
        requireNonAudience(user);

        AuctionGoods goods = request.toEntity();
        // sellerId 取自当前登录人，而非请求体 —— 这是 1-1/d 堵死 IDOR 的关键一行。
        goods.setSellerId(user.userId());
        validateCrossField(goods);
        validateRoomExists(goods.getRoomId());

        // 业务不变量：新建即未开始，当前价等于起拍价。
        // 注意这两行不再是"防御客户端传来的 status"—— DTO 里根本没有这个字段，
        // 注入在类型层面就不可表达。它们表达的是业务规则本身。
        goods.setStatus(STATUS_NOT_STARTED);
        goods.setCurrentPrice(goods.getStartPrice());

        // 这几个字段必须由数据库负责，入库前置 null 是为了让它自己生成：
        // goodsId 靠 AUTO_INCREMENT + useGeneratedKeys 回填；
        // version 靠 DDL 的 DEFAULT 0（insert 语句本来就不列它，这里置 null 只是为了
        // 清掉 toEntity 从请求体带进来的值，避免它被后续误用）；
        // create_time/update_time 靠 DDL 的 DEFAULT CURRENT_TIMESTAMP(3)。
        // 若在此处用 LocalDateTime.now() 赋值，就把"应用服务器时钟"写进了数据，
        // 应用机与数据库机时钟不一致时，同一批数据的排序会错乱 ——
        // 这个偏差在阶段1-3 的"同一毫秒内出价先后判定"上会直接造成资损。
        goods.setGoodsId(null);
        goods.setVersion(null);
        goods.setCreateTime(null);
        goods.setUpdateTime(null);

        auctionGoodsMapper.insert(goods);
        log.info("拍品创建成功 goodsId={}, roomId={}, sellerId={}",
                goods.getGoodsId(), goods.getRoomId(), goods.getSellerId());
        return goods.getGoodsId();
    }

    /**
     * 删除拍品。
     * <p>
     * 【rows == 0 时抛异常，而不是静默返回成功】
     * REST 语义上 DELETE 一个不存在的资源可以辩经为幂等成功（204），
     * 但这里返回成功会掩盖真正需要关心的失败："拍品已经在竞拍中，删不掉"。
     * 商家点了删除却看到成功提示，转身发现拍品还在，这是最坏的一种"成功"。
     * <p>
     * 【rows == 0 的原因判定：先写后查，而不是先查后写】
     * 顺序是本方法的关键。反过来写（先 SELECT 判断存在与状态，再 DELETE）会引入
     * check-then-act 竞态窗口：查的时候 status=0，删的时候已被别人开拍，照样删不掉。
     * 现在是先用带条件的单条 DELETE 把动作原子地完成，只有它返回 0 行（已经失败了，
     * 不再有任何副作用）才点查一次，纯粹为了给出准确的错误码。
     * 代价是失败路径多一次查询 —— 失败路径不是热点，这个代价可以忽略。
     */
    @Override
    public void delete(Long goodsId) {
        if (goodsId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "goodsId 不能为空");
        }
        CurrentUser user = currentUserApi.require();
        requireNonAudience(user);

        // 运营可下架任何拍品（不限归属），商家只能删自己的。两条显式 SQL，按角色选其一。
        int rows = user.isOperator()
                ? auctionGoodsMapper.deleteAnyIfNotStarted(goodsId)
                : auctionGoodsMapper.deleteOwnIfNotStarted(goodsId, user.userId());
        if (rows == 0) {
            throw diagnoseDeleteFailure(goodsId, user);
        }
        log.info("拍品已删除 goodsId={}, byUserId={}", goodsId, user.userId());
    }

    @Override
    public void update(Long goodsId, AuctionGoodsSaveRequest request) {
        if (goodsId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "goodsId 不能为空");
        }
        CurrentUser user = currentUserApi.require();
        requireNonAudience(user);

        // 乐观锁版本号缺失必须在这里拦住，不能放进 SQL。
        // 因为 "WHERE version = NULL" 在 SQL 里恒不成立（NULL 上的比较结果是 UNKNOWN 而非 TRUE），
        // 传了 null 会得到 rows=0，然后被下面的分支误报成"版本冲突"，
        // 把调用方引向完全错误的方向 —— 真实原因是它压根没参与乐观锁。
        // 契约是：乐观锁要求"你基于哪个版本读到的，就要带着哪个版本来改"，
        // 所以 version 是 PUT 的必填字段，由 GET 的返回值原样带回。
        if (request.getVersion() == null) {
            throw new BusinessException(AuctionResultCode.GOODS_VERSION_REQUIRED);
        }

        AuctionGoods goods = request.toEntity();
        // ID 只取自路径参数。DTO 里没有 goodsId 字段，body 无法参与这个决定
        goods.setGoodsId(goodsId);
        // 归属守卫：seller_id 取自登录人，写进 UPDATE 的 WHERE。改内容只认自己，
        // 运营也不例外（运营特权仅在删除侧）。
        goods.setSellerId(user.userId());
        validateCrossField(goods);
        validateRoomExists(goods.getRoomId());

        int rows = auctionGoodsMapper.updateEditableBySeller(goods);
        if (rows == 0) {
            throw diagnoseUpdateFailure(goodsId, user);
        }
        log.info("拍品已更新 goodsId={}", goodsId);
    }

    /**
     * 开拍（r5）。用户拍板的三个语义全部落在这里：
     * 房间必须直播中、同房互斥（一次只拍一个）、开拍只认卖家本人（运营也 403）。
     * <p>
     * 【为什么这里先查拍品，而 delete/update 是先写后查】
     * delete/update 的守卫（seller_id + status）能整条写进 WHERE，不需要先读。
     * 但开拍要拿 roomId 去做两件跨域/跨表的前置校验 —— 房间是否直播中（问 room 域）、
     * 同房是否已有竞拍中拍品（查本域另一批行）。这两个校验必须在改状态<b>之前</b>完成，
     * 否则改完才发现房间没开播就得回滚。所以先 selectById 拿到 roomId 与归属/状态，
     * 校验通过后再用带守卫的 UPDATE 落地 —— 状态守卫仍在 WHERE 里，
     * 先查后写的并发窗口由它兜住（两个并发开拍只有一个能命中 status=0）。
     * <p>
     * 【@Transactional 的范围】从第一个写到最后一个写：改拍品状态 + 回写房间当前拍品。
     * 前面的只读校验（selectById / isLiving / countBiddingByRoom）也在事务内，
     * 但它们是快照读，不影响正确性；真正需要原子的是末尾两个写。
     */
    @Override
    @Transactional
    public void start(Long goodsId) {
        if (goodsId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "goodsId 不能为空");
        }
        CurrentUser user = currentUserApi.require();
        requireNonAudience(user);

        // 1. 先查拍品：拿 roomId，并做存在/归属/状态归因（顺序即优先级：存在→归属→状态）
        AuctionGoods goods = auctionGoodsMapper.selectById(goodsId);
        if (goods == null) {
            throw new BusinessException(AuctionResultCode.GOODS_NOT_FOUND);
        }
        // 开拍只认卖家本人，运营也不例外（经营决策，与 r2 开播同源）
        if (!goods.getSellerId().equals(user.userId())) {
            throw new BusinessException(CommonResultCode.FORBIDDEN, "无权开拍他人的拍品");
        }
        if (goods.getStatus() == null || goods.getStatus() != STATUS_NOT_STARTED) {
            throw new BusinessException(AuctionResultCode.GOODS_ALREADY_STARTED);
        }

        // 2. 跨域前置：房间必须直播中（不存在也归到这里，契约层 isLiving 已合并两种情形）
        Long roomId = goods.getRoomId();
        if (!roomQueryApi.isLiving(roomId)) {
            throw new BusinessException(AuctionResultCode.GOODS_ROOM_NOT_LIVING);
        }
        // 3. 域内互斥：同房不能有两个竞拍中（current_goods_id 单值语义）
        if (auctionGoodsMapper.countBiddingByRoom(roomId) > 0) {
            throw new BusinessException(AuctionResultCode.GOODS_ROOM_BUSY);
        }

        // 4. 带守卫写：并发双击只一个命中。rows=0 只可能是先查后写窗口内被抢先开拍。
        //    首手窗口（默认 30s）随 UPDATE 写进 planned_end_time：开拍后这么久无人出价即到期流拍。
        int rows = auctionGoodsMapper.startBySeller(goodsId, user.userId(),
                ruleProperties.firstBidWindowSeconds());
        if (rows == 0) {
            throw new BusinessException(AuctionResultCode.GOODS_ALREADY_STARTED);
        }

        // 5. 回写房间当前拍品（跨域命令，带 status=1 守卫做并发兜底）。
        //    命中 0 行说明校验后房间被并发下播 —— 抛异常让 @Transactional 回滚第 4 步的开拍。
        int roomRows = roomCommandApi.updateCurrentGoods(roomId, goodsId);
        if (roomRows == 0) {
            throw new BusinessException(AuctionResultCode.GOODS_ROOM_NOT_LIVING);
        }

        // 6. 播种 Redis 竞拍热态（2-1 新规则）。endMillis 用 DB 算出的 planned_end_time（= 开拍时刻 +
        //    首手窗口）—— 时钟权威只有 DB，不在 Java 侧 now()+窗口（多实例时钟漂移会让出价窗口
        //    判定与落锤判定对不上）。startBySeller 用 NOW(3) 写的时间 Java 侧拿不到，故重查一次。
        //    （LocalDateTime 转 epoch 的时区取自统一 Clock（3-1，Asia/Shanghai），与 DB serverTimezone 一致。）
        AuctionGoods started = auctionGoodsMapper.selectById(goodsId);
        long startPriceFen = MoneyUtils.toFen(started.getStartPrice());
        long stepPriceFen = MoneyUtils.toFen(started.getStepPrice());
        long endMillis = started.getPlannedEndTime()
                .atZone(clock.getZone()).toInstant().toEpochMilli();
        // 静默/确认两段规则时长随热态一起播种：Lua 只能读 Redis、读不到应用配置，
        // 且它们属于平台规则、绝不能由调用方传入（能传就能无限续命）。
        long quietMillis = ruleProperties.quietMillis();
        long confirmMillis = ruleProperties.confirmMillis();

        // 事务提交后再播种：回滚就不播，避免留下一件"竞拍中热态"却对应一个没开拍的拍品。
        // afterCommit 里 seed 自身吞异常（见 BidHotStateStore），不会因 Redis 抖动影响开拍响应。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                bidHotStateStore.seed(goodsId, startPriceFen, stepPriceFen, endMillis,
                        quietMillis, confirmMillis);
                // 3-3 平台联动同在提交后触发：实现异步执行并吞异常，不影响开拍响应（契约见 PlatformSyncApi）
                platformSyncApi.onGoodsAuctionStarted(roomId, goodsId);
            }
        });

        log.info("拍品开拍 goodsId={}, roomId={}, sellerId={}, 首手窗口截止epochMillis={}",
                goodsId, roomId, user.userId(), endMillis);
    }

    /**
     * UPDATE 返回 0 行时的原因判定，把混叠的四种情况拆成不同的业务码。
     * <p>
     * 判定顺序即优先级：存在 → 归属 → 状态 → 版本冲突。
     * 归属插在状态之前：不是你的拍品，就不该让你知道它开拍没、版本几何（避免信息泄露）。
     * 状态在版本之前：一个已开拍的拍品往往"版本也变了"，若先看版本会误报"请刷新重试"，
     * 而用户刷新多少次都不可能成功。
     * <p>
     * 与 {@link #delete} 同理，点查发生在写失败之后，不构成竞态窗口。
     */
    private BusinessException diagnoseUpdateFailure(Long goodsId, CurrentUser user) {
        AuctionGoods current = auctionGoodsMapper.selectById(goodsId);
        if (current == null) {
            return new BusinessException(AuctionResultCode.GOODS_NOT_FOUND);
        }
        if (!current.getSellerId().equals(user.userId())) {
            return new BusinessException(CommonResultCode.FORBIDDEN, "无权修改他人的拍品");
        }
        if (current.getStatus() == null || current.getStatus() != STATUS_NOT_STARTED) {
            return new BusinessException(AuctionResultCode.GOODS_ALREADY_STARTED);
        }
        return new BusinessException(AuctionResultCode.GOODS_VERSION_CONFLICT);
    }

    /**
     * DELETE 返回 0 行时的原因判定。判定顺序：存在 → 归属（运营跳过）→ 已开拍。
     * 运营下架不限归属，所以它的 0 行只可能是"不存在"或"已开拍"；
     * 商家则多一种"不是你的"。与 update 同理，点查在写失败之后，不构成竞态。
     */
    private BusinessException diagnoseDeleteFailure(Long goodsId, CurrentUser user) {
        AuctionGoods current = auctionGoodsMapper.selectById(goodsId);
        if (current == null) {
            return new BusinessException(AuctionResultCode.GOODS_NOT_FOUND);
        }
        if (!user.isOperator() && !current.getSellerId().equals(user.userId())) {
            return new BusinessException(CommonResultCode.FORBIDDEN, "无权删除他人的拍品");
        }
        return new BusinessException(AuctionResultCode.GOODS_ALREADY_STARTED);
    }

    /**
     * 写操作的统一角色闸门：观众（含角色缺失）一律 403。
     * 商家与运营都放行，更细的归属校验由各写操作自己做。
     */
    private void requireNonAudience(CurrentUser user) {
        if (user.isAudience()) {
            throw new BusinessException(CommonResultCode.FORBIDDEN, "观众无权操作拍品");
        }
    }

    @Override
    public AuctionGoods getById(Long goodsId) {
        if (goodsId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "goodsId 不能为空");
        }
        AuctionGoods goods = auctionGoodsMapper.selectById(goodsId);
        if (goods == null) {
            throw new BusinessException(AuctionResultCode.GOODS_NOT_FOUND);
        }
        return goods;
    }

    /**
     * 分页查拍品列表。
     * <p>
     * 【为什么不再校验 roomId == null】
     * 旧实现里那三行已经删了。不是因为不重要，而是因为它<b>搬了家</b>：
     * 规则现在以 {@code @NotNull} 的形式写在 {@link AuctionGoodsPageQuery#roomId} 上，
     * 由 Controller 的 {@code @Valid} 在进方法前拦下。在 service 里再写一遍
     * 就是两份会各自漂移的规则（与 {@link #validateCrossField} 的注释同理）。
     * 兜底在于失败方向是安全的：即使有人绕过 Controller 传了 null，
     * SQL 拼成 {@code room_id = NULL} 在三值逻辑里恒为 UNKNOWN，结果是空集而不是全表。
     * <p>
     * 【count 为 0 就短路，不执行第二条 SQL】
     * 空条件下的 ORDER BY + LIMIT 依然要走一遍索引扫描，这一次往返是纯浪费。
     * 注意区分两种"空"：total == 0 是"该条件下根本没数据"，走 empty；
     * 而 pageNum 超出总页数（共 3 页却请求第 99 页）时 count 返回的是真实总数，
     * 必须走 of 分支，让 list 为空但 total/pages 照实返回 ——
     * 前端需要知道"数据还在，只是你翻过头了"。
     * <p>
     * 【两条 SQL 之间的一致性窗口，以及为什么接受它】
     * count 与 select 不在同一个事务里，中间若有插入/删除，
     * total 与实际能翻出的条数就会差一两条。这是分页的固有特性，不是 bug。
     * 想消除它得用 REPEATABLE READ 事务把两条查询包起来，代价是：
     * 列表请求是高频读，长事务会占着连接池不放，还会拖长 undo log 的保留时间。
     * 拿连接池压力去换一个用户根本感知不到的总数精确度，不值。
     * （真正需要快照一致的是订单、支付这类场景，那里本来就该开事务。）
     * <p>
     * 刻意不打日志：列表是高频读接口，每次请求一条 INFO 会把真正有用的
     * 创建/编辑/删除日志冲走。SQL 本身已由 mybatis 的 log-impl 在开发期输出。
     */
    @Override
    public PageResult<AuctionGoods> pageByRoom(AuctionGoodsPageQuery query) {
        long total = auctionGoodsMapper.countByQuery(query);
        if (total == 0) {
            return PageResult.empty(query);
        }
        return PageResult.of(auctionGoodsMapper.selectPage(query), total, query);
    }

    /**
     * 跨字段校验：只保留 Bean Validation 注解表达不了的那一类规则。
     * <p>
     * 【为什么单字段校验不在这里再写一遍】
     * 非空、长度、取值范围已经全部以注解形式写在 {@link AuctionGoodsSaveRequest} 上，
     * 由 controller 的 {@code @Valid} 在进方法前就拦下。在 service 里再写一遍不是"双保险"，
     * 而是两份会各自漂移的规则：改了注解忘了改手写校验（或反之），
     * 两个入口的行为就开始不一致 —— 而这种不一致通常到线上才被发现。
     * 一条规则只能有一个权威定义处。
     * <p>
     * 【那为什么跨字段规则不也写成注解】
     * 可以，代价是新增两个文件（自定义约束注解 + ConstraintValidator）。
     * 目前只有一条跨字段规则、只在一处使用，为此引入一套校验器基础设施不划算。
     * 出现第二条时再抽 —— 到那时才能看清它们真正的共同形状。
     * <p>
     * 【金额比较为什么用 compareTo 而不是 equals】
     * {@code equals} 会比较 scale：{@code new BigDecimal("1.0").equals(new BigDecimal("1.00"))}
     * 返回 false。用 equals 判断金额相等是 Java 里最经典的陷阱之一。
     */
    private void validateCrossField(AuctionGoods goods) {
        // 一口价可选：null 表示不支持一口价。不能用 0 表示，0 是合法金额
        if (goods.getFixedPrice() != null
                && goods.getFixedPrice().compareTo(goods.getStartPrice()) < 0) {
            throw new BusinessException(AuctionResultCode.GOODS_PARAM_INVALID,
                    "一口价不得低于起拍价");
        }
    }

    /**
     * 房间存在性校验（1-2/r4）：堵住"往不存在的房间挂拍品"的孤儿数据缺口。
     * <p>
     * 【为什么经 RoomQueryApi 而不是直查 live_room 表】
     * 本库刻意不建外键（理由见 V1 头注），参照完整性改由应用层兜底；
     * 而 auction 直接查 room 的表等于绕过域边界焊死存储细节，
     * 拆服务时这条 SQL 会变成跨库直连 —— 走 api 契约，阶段4 一对一换 Feign。
     * <p>
     * 【为什么用 40001 而不是 404】
     * 不存在的是被引用的房间，不是拍品本身 —— 本质是"你提交的参数引用了
     * 不存在的东西"，400 比 404 诚实。不引 RoomResultCode.ROOM_NOT_FOUND：
     * 那在 room 模块里，引了就破业务模块互不依赖的铁律。
     * 先例是跨字段校验（一口价低于起拍价）同样用 GOODS_PARAM_INVALID + 具体 msg。
     * <p>
     * 【校验顺序】本地规则（validateCrossField，零成本）先于跨域查询（一次点查），
     * 代价递进；失败方向安全：查不到就当不存在，400 拦住而非静默放行。
     */
    private void validateRoomExists(Long roomId) {
        if (!roomQueryApi.existsById(roomId)) {
            throw new BusinessException(AuctionResultCode.GOODS_PARAM_INVALID,
                    "所属直播间不存在");
        }
    }
}
