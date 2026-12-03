package com.chaos.livebid.auction.service.impl;

import com.chaos.livebid.auction.api.AuctionResultCode;
import com.chaos.livebid.auction.dto.AuctionGoodsPageQuery;
import com.chaos.livebid.auction.dto.AuctionGoodsSaveRequest;
import com.chaos.livebid.auction.entity.AuctionGoods;
import com.chaos.livebid.auction.mapper.AuctionGoodsMapper;
import com.chaos.livebid.auction.service.AuctionGoodsService;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 拍品服务实现。
 * <p>
 * 【为什么用构造器注入而不是 @Autowired 字段注入】四条理由，按重要性排：
 * 1. 不可变：字段能声明 final，依赖一旦装配就不会被改，也不会出现"运行到一半才发现没注入"；
 * 2. 可测试：单元测试里 new AuctionGoodsServiceImpl(mockMapper) 即可，
 *    字段注入必须拉起 Spring 容器或反射塞值，测试成本差一个量级；
 * 3. 依赖超限可见：构造器参数列表长到难看，是"这个类职责过重"的最早信号，
 *    字段注入会把同样的信号藏起来，直到类膨胀到一千行；
 * 4. 失败提前：循环依赖在构造期就会抛 BeanCurrentlyInCreationException 明确指出问题，
 *    字段注入靠 Spring 的三级缓存把循环悄悄兜住，把设计缺陷留到运行期慢慢发作。
 * <p>
 * 【本阶段刻意没做的事】
 * - sellerId 目前直接取自请求体。这意味着任何人都能往别人的房间挂拍品（IDOR，越权直接对象引用）。
 *   修复前提是"服务端知道调用者是谁"，即阶段1-1 的 JWT 鉴权。届时这里必须改成
 *   从 SecurityContext 取当前登录用户，并校验其对该 roomId 的所有权 —— 而不是信任 body。
 *   这是本文件当前唯一的已知安全缺口，注释留在这里是为了不让它被后续的改动淹没。
 * - roomId 的存在性没校验，而本库刻意不建外键，所以往不存在的房间挂拍品
 *   会静默产生一条孤儿数据（已知一致性缺口，详见 AuctionGoodsSaveRequest.roomId 的注释）。
 *   补它需要跨模块查 room 域，而业务模块之间禁止直接依赖，
 *   必须先经 livebid-api 定义接口，阶段1-2 建好 room 域后再接。
 */
@Slf4j
@Service
public class AuctionGoodsServiceImpl implements AuctionGoodsService {

    /** 未开始。本阶段唯一的合法初始状态，也是唯一允许编辑/删除的状态 */
    private static final int STATUS_NOT_STARTED = 0;

    private final AuctionGoodsMapper auctionGoodsMapper;

    public AuctionGoodsServiceImpl(AuctionGoodsMapper auctionGoodsMapper) {
        this.auctionGoodsMapper = auctionGoodsMapper;
    }

    @Override
    public Long add(AuctionGoodsSaveRequest request) {
        AuctionGoods goods = request.toEntity();
        validateCrossField(goods);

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
        int rows = auctionGoodsMapper.deleteIfNotStarted(goodsId);
        if (rows == 0) {
            throw auctionGoodsMapper.selectById(goodsId) == null
                    ? new BusinessException(AuctionResultCode.GOODS_NOT_FOUND)
                    : new BusinessException(AuctionResultCode.GOODS_ALREADY_STARTED);
        }
        log.info("拍品已删除 goodsId={}", goodsId);
    }

    @Override
    public void update(Long goodsId, AuctionGoodsSaveRequest request) {
        if (goodsId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "goodsId 不能为空");
        }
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
        validateCrossField(goods);

        int rows = auctionGoodsMapper.updateEditableBySeller(goods);
        if (rows == 0) {
            throw diagnoseUpdateFailure(goodsId);
        }
        log.info("拍品已更新 goodsId={}", goodsId);
    }

    /**
     * UPDATE 返回 0 行时的原因判定，把原先混叠的三种情况拆成三个不同的业务码。
     * <p>
     * 判定顺序即优先级：先判存在（最确定），再判状态（业务上不可逆），
     * 剩下的才归因于版本冲突。这个顺序不能颠倒 ——
     * 若先看版本，一个已开拍的拍品会同时满足"版本也变了"，
     * 于是给出"请刷新重试"的提示，而用户刷新多少次都不可能成功。
     * <p>
     * 与 {@link #delete} 同理，点查发生在写失败之后，不构成竞态窗口。
     */
    private BusinessException diagnoseUpdateFailure(Long goodsId) {
        AuctionGoods current = auctionGoodsMapper.selectById(goodsId);
        if (current == null) {
            return new BusinessException(AuctionResultCode.GOODS_NOT_FOUND);
        }
        if (current.getStatus() == null || current.getStatus() != STATUS_NOT_STARTED) {
            return new BusinessException(AuctionResultCode.GOODS_ALREADY_STARTED);
        }
        return new BusinessException(AuctionResultCode.GOODS_VERSION_CONFLICT);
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
}
