package com.chaos.livebid.order.mapper;

import com.chaos.livebid.order.dto.AuctionOrderPageQuery;
import com.chaos.livebid.order.entity.AuctionOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 成交订单数据访问（1-7/b 建单，1-7/c 补查询，1-7/d 补状态机）。
 * <p>
 * 【语句为什么是分批长出来的】
 * 遵循"Mapper 跟着调用方写"：1-7/b 只有落锤建单，所以只有 insert + 撞 uk_goods 后的
 * selectByGoodsId；1-7/c 出现订单列表与详情，才补 countMine / selectPageMine / selectByOrderId；
 * 1-7/d 出现状态机，才补 markPaid / cancelByBuyer / closeExpired / selectExpired。
 * 预先猜的查询参数十有八九要返工。
 * <p>
 * 【一个贯穿本接口的安全约定】
 * "查谁的订单"永远由调用方（service 从令牌取登录人）以独立 @Param 传入，
 * 不放在查询对象里、不做成"传 null 查全部"的兼职语义 —— 前者能被 URL 注入，
 * 后者会有一个"忘传就泄露全量"的失败方向。
 * <p>
 * 【状态机写操作为什么全部是"带条件单语句"】
 * check-then-act 存在窗口：先查 status=0 再更新，两步之间别人可能已经支付。
 * 把旧状态与归属写进 WHERE，判定与动作同处一个行锁临界区（与 auction 的
 * markSettling / finishSettle 同款）；命中 0 行不报错，由 service 点查归因。
 */
@Mapper
public interface AuctionOrderMapper {

    /**
     * 插入一条成交订单。order_id 由应用侧雪花生成器赋值（建表即无自增），
     * 因此没有 useGeneratedKeys；返回影响行数，让调用方确认确实落了一行。
     * <p>
     * 【为什么不用 INSERT IGNORE / ON DUPLICATE KEY UPDATE 处理重复建单】
     * 那会把"重复建单"从可见异常变成静默 0 行，且拼错的其他唯一键冲突也会被一起吞掉。
     * 让唯一键异常原样冒出、由调用方只对 uk_goods 翻译成"幂等命中"，才分得清
     * "这件拍品确实建过单"与"别的什么约束炸了"。可容忍的只有明确知道的那一个冲突。
     */
    int insert(AuctionOrder order);

    /**
     * 按拍品取订单，供撞 uk_goods 后的幂等兜底（1-7/b）。
     * 走 uk_goods 唯一索引，等值查询，代价固定。
     * <p>
     * 返回整行而不是只返回 order_id：撞键后调用方还要打日志说明命中详情，
     * 且 c 切片的"按拍品查订单"大概率复用同一语句 —— 只多几列的读取成本。
     */
    AuctionOrder selectByGoodsId(@Param("goodsId") Long goodsId);

    /**
     * 统计"我的订单"总数（1-7/c），供分页的 total。
     * <p>
     * 【为什么 userId 是独立 @Param，而不是放在查询对象里】
     * 查询对象是 URL 绑定对象（PageQuery 的教训）：放进去的每个字段都能被请求参数注入。
     * userId 必须来自令牌（service 从 CurrentUserApi 取），以旁路参数传入，
     * 让它<b>在类型层面无法</b>被 {@code ?userId=} 影响 —— 这是本接口的 IDOR 免疫方式。
     * <p>
     * 【方法名带 Mine】与 deleteOwnIfNotStarted 同款：方法名说清它承诺了什么 ——
     * 永远只返回 userId 自己的行，不存在"传 null 查全表"的兼职语义。
     */
    long countMine(@Param("query") AuctionOrderPageQuery query, @Param("userId") Long userId);

    /**
     * 取"我的订单"一页（1-7/c）。条件片段与 countMine 共用（见 XML 的 mineWhere），
     * 否则 total 与 list 来自不同条件——分页最经典的一类 bug。
     */
    List<AuctionOrder> selectPageMine(@Param("query") AuctionOrderPageQuery query, @Param("userId") Long userId);

    /**
     * 按订单号点查（1-7/c 详情）。走主键，代价固定一行。
     * 权限判定不在 SQL：详情需要区分"不存在"（404）与"存在但无关"
     * （也回 404，不泄露存在性，见 OrderResultCode 的注释），
     * 这个判定要读 buyer_id/seller_id，由 service 在拿到行之后做。
     */
    AuctionOrder selectByOrderId(@Param("orderId") Long orderId);

    /**
     * 支付（1-7/d）：0 待支付 -> 1 已支付，写 paid_time。
     * <p>
     * 【WHERE 里同时带归属与旧状态】
     * buyer_id 是归属守卫（只有买家本人能付自己的单），status=0 是状态守卫。
     * 两者都不能交给 service 先查后判 —— 先查时它是待支付，更新时可能已被取消。
     * <p>
     * 【为什么 WHERE 不带 pay_expire_time 条件】
     * 关单扫描才是"关闭"的唯一权威：扫描没跑之前，支付依然有效。
     * 若在这里加"未过期才允许"，会出现"支付窗口刚到、扫描还没关、用户付了钱却被告知失败"
     * 的资损窗口；而两条 CAS（0->1 与 0->5）本身就是互斥的，谁先命中谁赢，不会双写。
     * <p>
     * 返回 0 行不报错：可能并发输给了取消/关单，由 service 点查归因。
     */
    int markPaid(@Param("orderId") Long orderId, @Param("buyerId") Long buyerId);

    /**
     * 买家取消（1-7/d）：0 待支付 -> 4 买家取消，写 close_reason。
     * 守卫与 markPaid 同款（归属 + 旧状态）。已支付的单取消会命中 0 行 ——
     * 这正是想要的：钱已付，状态机不允许倒退。
     */
    int cancelByBuyer(@Param("orderId") Long orderId,
                      @Param("buyerId") Long buyerId,
                      @Param("closeReason") String closeReason);

    /**
     * 超时关单（1-7/d，调度器专用）：0 待支付 -> 5 超时关闭。
     * <p>
     * 【为什么 WHERE 要重复 pay_expire_time 条件】
     * 候选行是 selectExpired 选的，但从"扫出来"到"更新"之间可能已过期很久；
     * 把"确实已过期"再判一次，失败方向是命中 0 行而不是误关一张刚被顺延（如运营手工延期）的单。
     * 多一个条件几乎零成本，换掉一整类时间窗口类 bug。
     * <p>
     * 不带 buyer_id：关单是系统行为，不是某个用户的行为；
     * 归属性质由"扫描器只扫到期单"保证，不需要再限定买家。
     */
    int closeExpired(@Param("orderId") Long orderId, @Param("closeReason") String closeReason);

    /**
     * 超时关单候选（1-7/d）：status=0 且已过支付截止时刻。
     * <p>
     * 走 idx_status_expire (status, pay_expire_time)：status 等值 + expire 范围，两列刚好。
     * ORDER BY pay_expire_time 让"最早过期的先关" —— 与落锤候选同款语义（先到期的先处理）。
     * LIMIT 必带：积压时不能把全表待支付订单拖进内存。
     * <p>
     * 用 DB 的 NOW(3) 而不是应用时钟：pay_expire_time 是建单时用 Java 时钟写下的，
     * 与它在同一库内比较，偏差的后果只是"晚一点关"，下一轮还扫得到 —— 不漏。
     */
    List<AuctionOrder> selectExpired(@Param("limit") int limit);
}
