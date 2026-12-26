package com.chaos.livebid.auction.mapper;

import com.chaos.livebid.auction.dto.AuctionGoodsPageQuery;
import com.chaos.livebid.auction.entity.AuctionGoods;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 拍品数据访问。
 * <p>
 * 为什么从注解 SQL 改成 XML：
 * 注解里写不下动态 SQL（出价流水的筛选、拍品列表的多条件分页、按房间+状态的组合查询），
 * 而字符串拼接的注解 SQL 既是可读性问题也是注入风险来源。
 * 更实际的考量是：XML 里的 SQL 可以整段复制到客户端执行来复现慢查询，
 * 注解里的拼接串做不到 —— 排查性能时这个差别很大。
 */
@Mapper
public interface AuctionGoodsMapper {

    /**
     * 新增拍品。返回影响行数而非 void：
     * void 会让"一条都没插入"和"插入成功"在调用处不可区分，
     * 而 batch/条件写场景下这个区分是必需的。
     * 主键通过 useGeneratedKeys 回填进入参对象的 goodsId 字段（见 XML）。
     */
    int insert(AuctionGoods auctionGoods);

    /**
     * 运营下架：删除任何未开始的拍品，<b>不限归属</b>（平台审核权，1-1/d 定的权限矩阵）。
     * <p>
     * 方法名为什么是 deleteAnyIfNotStarted 而不是 deleteById：
     * 如果叫 deleteById，签名看起来是无条件删除，调用者会以为它总能删掉；
     * 而 SQL 里偷加了 status 条件后，"返回 0" 变成一种调用者不会注意到的失败。
     * <b>方法名必须说清它承诺了什么</b>：Any 表明不限卖家，IfNotStarted 表明仍受状态守卫。
     * 返回影响行数而不是 void 也服务于此。
     * <p>
     * 为什么把状态守卫写进 WHERE，而不是先在 service 里查一次再判状态：
     * 后者是 check-then-act，两步之间这个拍品可能已被开拍，
     * 于是会误删一个正在竞拍的拍品。单条带条件的 DELETE 由 MySQL 行锁保证原子。
     * <b>“用一条语句同时完成判定与动作”</b> —— 这一原则在阶段1-3 的 Redis Lua
     * 出价上是同一个思想在另一个尺度上的应用，区别只是行锁换成了单线程串行。
     */
    int deleteAnyIfNotStarted(Long goodsId);

    /**
     * 商家删除：仅删除<b>属于自己</b>且未开始的拍品。
     * <p>
     * 与 deleteAnyIfNotStarted 分成两个方法，而不是一个方法用 sellerId=null 兼职表达"任意"：
     * null 若被误传，商家就能删别人的拍品 —— 失败方向必须是"多拦"而不是"漏放"。
     * 显式的两个方法名让归属意图在调用处一目了然，service 按角色选择其一。
     * seller_id 与 status 同写 WHERE，判定与动作处于同一行锁临界区。
     */
    int deleteOwnIfNotStarted(@Param("goodsId") Long goodsId, @Param("sellerId") Long sellerId);

    /**
     * 编辑自己拍品的可编辑列，带乐观锁与归属守卫。
     * <p>
     * 注意方法名里的 bySeller，它有两层含义：
     * 1. SET 子句<b>刻意不包含</b> status / current_price / top_user_id ——
     *    竞拍引擎写这些列，商家不能写（字段白名单）；
     * 2. WHERE 子句带 seller_id（1-1/d 补）—— 只能改自己的拍品，
     *    商家 A 改商家 B 的拍品会命中 0 行，由 service 翻译成 403。
     *    运营也不例外：改内容只认自己，运营的特权仅在删除（下架）一侧。
     * <b>接口的字段白名单 + 归属守卫是第一道防线，而不是前端不给输入框。</b>
     */
    int updateEditableBySeller(AuctionGoods auctionGoods);

    AuctionGoods selectById(Long goodsId);

    /**
     * 统计满足查询条件的总行数，供分页结果的 total 与 pages 使用。
     * <p>
     * 返回 long 而不是 int：COUNT(*) 在 JDBC 里天然是 BIGINT，
     * 与 {@code PageResult.total} 的类型对齐，避开一次"将来可能要改"的窄化转换。
     * <p>
     * 【为什么单独一条 count，而不是让 PageHelper 之类的插件自动生成】
     * 插件靠拦截器改写 SQL，好处是少写一条语句，代价是"最终执行的 SQL 是什么"
     * 变得不确定 —— 排查慢查询时无法把语句整段复制到客户端 EXPLAIN。
     * 本项目在出价链路上追求完全可控，持久层不引入字节码增强是同一取向的延续。
     * 另外插件普遍靠 ThreadLocal 传递分页参数，阶段2 的虚拟线程高并发下
     * 一旦出现异步切换就可能串页，那类故障几乎无法复现。
     */
    long countByQuery(AuctionGoodsPageQuery query);

    /**
     * 按查询条件取一页拍品。
     * <p>
     * 入参是对象而不是多个 @Param 参数：{@link AuctionGoodsPageQuery} 继承了
     * {@code PageQuery}，所以 XML 里 #{roomId}、#{status}、#{offset}、#{pageSize}
     * 全部平级可取（MyBatis 用反射沿继承链找 getter，父类的 getOffset() 一样能拿到）。
     * <p>
     * 与 countByQuery 必须共用同一份 WHERE 条件，否则 total 与 list 会对不上 ——
     * 前端显示"共 42 条"却翻不出第 3 页。落地手段是 XML 里抽出的 pageWhere 片段。
     */
    List<AuctionGoods> selectPage(AuctionGoodsPageQuery query);

    /**
     * 开拍：0未开始 → 1竞拍中，一次性写全开拍时刻的字段（r5，2-1 规则重构）。
     * <p>
     * 归属（seller_id）与状态（status=0）守卫都写进 WHERE，与 update/delete 同款：
     * 并发双击开拍只有一个命中，另一个 rows=0 走归因。current_price 重置为 start_price
     * （创建时已相等，但开拍是计价的权威起点，显式重置表达业务语义）。
     * 三个时间全用 DB 的 NOW(3)：时钟权威只有一个，不在 Java 侧 now()
     * （理由见 r2 的 startByAnchor）。
     * <p>
     * 【2-1 起 planned_end_time 的语义变了】
     * 商品不再自带 duration_seconds，写入的是"首手窗口截止"= 开拍 + auction.rule.first-bid-window：
     * 这么久内无人出价即到期流拍。有人出价后结束时刻改由 Redis 热态 endMillis 表达
     * （每手出价重置为 now + quiet + confirm），本列不再回写，退化为审计字段。
     *
     * @param windowSeconds 首手窗口秒数（来自平台配置 auction.rule.first-bid-window，不接受调用方传参）
     */
    int startBySeller(@Param("goodsId") Long goodsId,
                      @Param("sellerId") Long sellerId,
                      @Param("windowSeconds") long windowSeconds);

    /**
     * 统计某房间"竞拍中"（status=1）的拍品数，供开拍的互斥校验（r5）。
     * 走 idx_room_status (room_id, status)：两个等值条件正好是索引前两列。
     */
    long countBiddingByRoom(@Param("roomId") Long roomId);

    /**
     * 落锤候选（1-6，2-1 改为扫全部竞拍中）：status=1 的所有拍品。
     * <p>
     * 【为什么不再带 planned_end_time <= NOW(3) 条件 —— 这是 2-1 最关键的修正】
     * 新规则下每手出价都会把真实结束时刻重置为 now + quiet + confirm（约 10 秒），
     * 往往早于开拍时写下的 planned_end_time（首手窗口 30 秒）。
     * 若仍按 "planned_end_time <= NOW()" 捞候选，最后一次出价后真实已到期、
     * 但 planned_end_time 还在未来的拍品会被漏扫 —— 落锤迟到 20 秒以上。
     * 反过来，按老条件先扫到的"首手窗口已过但刚有人出价"的拍品会被 Lua 回 NOT_DUE，
     * 只是平白多扫一轮。到期判定权彻底交给 Lua（它手里才有 endMillis），
     * MySQL 只回答"哪些还在竞拍中"这个状态问题。
     * <p>
     * 【为什么绝不早扫会漏】
     * 未到期的会每轮被扫到并回 NOT_DUE，直到真到期那一轮成功落锤；
     * 批量上限须覆盖"同时在竞拍中的全部拍品"这一实际规模（settle.batch-size）。
     * <p>
     * 走 idx_status_planned_end 的 status 前缀；ORDER BY planned_end_time 保留，
     * 让等待最久的优先被处理（积压时语义仍是先来先落）。
     *
     * @param limit 单轮最多取几件
     */
    List<AuctionGoods> selectBidding(@Param("limit") int limit);

    /**
     * 待恢复（1-6）：已冻结但第二段（成交/流拍）尚未完成的拍品，status=2。
     * <p>
     * 不带时间条件：结算中是"已经到期、只差把结果写完"的中间态，
     * 它本来就不该有时间窗口 —— 卡在这一步的拍品必须被尽快推完。
     * 同样走 idx_status_planned_end 的 status 前缀。
     *
     * @param limit 单轮最多取几件
     */
    List<AuctionGoods> selectSettling(@Param("limit") int limit);

    /**
     * 落锤第一段（1-6）：竞拍中 → 结算中，并回写 Lua 给出的结算快照。
     * <p>
     * 【为什么守卫 status=1 写进 WHERE】
     * 多实例同时扫到同一件拍品时，Lua 侧只有一个能拿到快照（其余 NOT_FOUND），
     * 这里再兜一层：命中 0 行说明 DB 状态已不是竞拍中，本次回写作废。
     * 判定与动作同处一个行锁临界区，与本 Mapper 其余写操作同款。
     * <p>
     * actual_end_time 用 NOW(3)：落锤时刻的时钟权威仍然是 DB，与开拍一致。
     *
     * @param currentPrice 成交价（无人出价时为起拍价）
     * @param topUserId    最高出价人，无人出价时为 null
     * @param topBidTime   最新有效出价时刻，无人出价时为 null
     * @param bidCount     有效出价次数
     * @param extendCount  顺延次数（2-1 起恒为 0，返回位保留以维持列与解析契约）
     * @return 影响行数；0 表示状态守卫未命中
     */
    int markSettling(@Param("goodsId") Long goodsId,
                     @Param("currentPrice") BigDecimal currentPrice,
                     @Param("topUserId") Long topUserId,
                     @Param("topBidTime") LocalDateTime topBidTime,
                     @Param("bidCount") Integer bidCount,
                     @Param("extendCount") Integer extendCount);

    /**
     * 落锤第二段（1-6）：结算中 → 已成交/已流拍。
     * <p>
     * 【为什么守卫是 status=2 而不是 status=1】
     * 第二段只能从结算中出发。命中 0 行说明别的实例已经把它推完了（并发下的正常情形），
     * 或者是第一段还没成功 —— 两种都不该报错，由调用方记 DEBUG 跳过。
     * <p>
     * 【为什么 SQL 里还要限 finalStatus 只能取 3 或 4】
     * 终态写错等于把拍品推进一个不存在的状态，而这种错误在业务层很难被拦住
     * （参数是个 int）。把取值范围写进 WHERE，失败方向就是"命中 0 行"而不是"写脏数据"。
     *
     * @param goodsId     拍品
     * @param finalStatus 终态：3 已成交 / 4 已流拍
     * @return 影响行数；0 表示状态守卫未命中（已被别处推完）
     */
    int finishSettle(@Param("goodsId") Long goodsId, @Param("finalStatus") int finalStatus);
}
