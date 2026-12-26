package com.chaos.livebid.api;

/**
 * 跨域契约：命令订单域（写侧）。order 域实现，其他业务域注入使用。
 * <p>
 * 与 {@link RoomCommandApi} 同一个模式：契约立在 api（只依赖 common、零实现），
 * 数据的主人提供实现，运行期由 app 的组件扫描装配，阶段 4 一对一换 Feign Client。
 * <p>
 * 【为什么建单要走契约，而不是落锤服务直接调 order 的 Mapper】
 * 业务模块之间禁止互相依赖（auction 看不见 order 的类），否则边界会烂掉、
 * 阶段 4 拆分时要手工解耦每一处。订单是 order 域的数据，落锤（auction）只能"下命令"，
 * 由 order 域自己决定怎么落库、订单号怎么生成、支付窗口多长 —— 这些规则不该漏给调用方。
 * <p>
 * 【事务语义（与 RoomCommandApiImpl 的结论一致）】
 * 实现层刻意不加 @Transactional：调用方（落锤第二段）已在 TransactionTemplate 里，
 * 默认传播 REQUIRED 让订单 insert 加入同一个本地事务 —— 成交状态与订单同生共死。
 * 若这里标 REQUIRES_NEW，会开出独立事务，"拍品已成交但订单没建"的窗口就回来了。
 * 阶段 4 拆服务后本地事务失效，换发命令消息 + 幂等消费（Saga），本契约签名不变。
 */
public interface OrderCommandApi {

    /**
     * 为已落锤成交的拍品创建订单（仅成交调用；流拍不建单）。
     * <p>
     * 【幂等】同一拍品的重复调用安全：第一次插入成功，后续撞 {@code auction_order.uk_goods}
     * 唯一索引时返回<b>已存在</b>的订单号而不是抛错。为什么需要：
     * 落锤第二段在"已提交但状态未及时可见"的重试窗口里可能再次执行；
     * 阶段 4 的命令消息也可能重复投递 —— 命令的容错方向必须是"重放安全"。
     * <p>
     * 【为什么不在这里判"该不该建单"】
     * 成交/流拍由 auction 的落锤快照（top_user_id 是否为空）决定，那是拍卖语义；
     * order 域只负责"收到成交事实就落单"。把判定挪进来会让 order 反过来理解拍卖状态机。
     *
     * @param command 落锤成交事实的快照（商品名、成交价、买卖双方、最终流水）
     * @return 订单号：首次创建返回新订单号，重复调用返回已存在的订单号
     * @throws IllegalStateException 撞唯一键后却查不到已存在的订单（数据不可能态，必须炸出来）
     */
    Long createForSoldGoods(OrderCreateCommand command);
}
