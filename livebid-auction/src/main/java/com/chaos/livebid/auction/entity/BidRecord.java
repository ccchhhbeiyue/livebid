package com.chaos.livebid.auction.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 出价流水，对应表 bid_record。一次出价一行。
 * <p>
 * 这就是你原来那个 AuctionOrder 的真实身份 —— 它的字段是 bidPrice/bidTime，
 * 描述的是"一次出价行为"，不是"一笔订单"。两者的差异不是命名洁癖：
 * <table border="1">
 *   <tr><th></th><th>出价流水</th><th>成交订单</th></tr>
 *   <tr><td>数量</td><td>1 件拍品几百条</td><td>1 件拍品最多 1 条</td></tr>
 *   <tr><td>写频率</td><td>极高（洪峰主力）</td><td>极低</td></tr>
 *   <tr><td>有效性</td><td>大部分会被后续出价超越</td><td>一旦产生即确定</td></tr>
 *   <tr><td>一致性</td><td>允许短暂不一致，绝不能丢</td><td>强一致，绝不能错</td></tr>
 * </table>
 * 混在一张表里，你既无法表达"出价被拒"，也无法表达"待支付→超时关闭"。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class BidRecord {

    private Long recordId;

    /**
     * 客户端生成的幂等号（UUID），一次点击一个。
     * <p>
     * 这是整张表最重要的设计。弱网下用户猛点两次"加价"，两次请求带同一个 requestId，
     * 服务端必须只认第一次。两道防线：
     * 1) 快的：Redis SETNX req:{id} EX 300，命中即秒拒，扛住绝大部分重复；
     * 2) 可靠的：本列上的 UNIQUE KEY。
     * <p>
     * 为什么第一道不够 —— Redis 是异步复制，主从切换会丢 key；
     * 且 300 秒过期后重复请求会被放行。<b>缓存提供性能，数据库唯一索引提供正确性</b>，
     * 这个双层结构是分布式幂等的标准答案，也是本项目的核心面试点之一。
     */
    private String requestId;

    private Long goodsId;

    /** 房间ID。刻意冗余，避免每次按房间统计出价量时回查拍品表 */
    private Long roomId;

    private Long userId;

    /** 本次出价金额 */
    private BigDecimal bidPrice;

    /**
     * 出价前的最高价。这个列的存在理由不是为了展示，而是<b>缓存灾难恢复</b>：
     * Redis 主从切换丢数据、实例重启后，房间内的排名与当前价怎么办？
     * 答：按 goods_id + server_time 顺序重放 status=1 的流水，逐条 ZADD 回 Redis。
     * 而 prev_price 让重放过程可被逐条校验（本次 prev_price 应等于上一条的 bid_price），
     * 一旦中间丢行，校验立刻失败并可定位。
     * <p>
     * 引申结论：<b>没有持久化流水的高并发系统，缓存一挂就是数据灭失。</b>
     * 这张表不是审计附属品，它是热态数据的可重建来源。
     */
    private BigDecimal prevPrice;

    /** 1有效 0被拒 */
    private Integer status;

    /**
     * 拒绝原因。被拒的出价也落库，理由：
     * 洪峰特征分析、识别恶意刷接口（大量 STEP_INVALID 就是攻击信号）、
     * 以及给用户解释"为什么我的出价没生效"。
     */
    private String rejectReason;

    /**
     * 客户端发起时间。与 server_time 配对，才有资格谈性能数字：
     * 端到端延迟 = server_time - client_time。
     * <b>没有埋点，简历上那句"P99 < 100ms"就是编的。</b>
     * 这也是阶段2 压测环节的数据来源，所以必须现在建，后补要回填历史数据。
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime clientTime;

    /**
     * 服务端受理时间。排序与缓存重放的基准。
     * DATETIME(3) 的毫秒精度在这里发挥作用：同一秒内几十次出价，
     * 秒级精度会让 ORDER BY 出现大量相同值，顺序不稳定 → 排名抖动。
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime serverTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime createTime;
}
