package com.chaos.livebid.order.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 成交订单，对应表 auction_order。落锤之后才产生，一件拍品最多一条。
 * <p>
 * 订单的核心设计原则：<b>订单必须能独立成立</b>。
 * 所以这里存 goodsName、dealPrice 的<b>快照</b>，而不是只存 goodsId 等查商品表。
 * 理由不是性能，是事实的不可回溯性 —— 商家事后改了商品名、商品记录被清理，
 * 订单上的"当时买了什么、多少钱"依然必须准确。
 * 这是"引用"与"快照"的判断标准：<b>会变的业务事实要快照，不会变的坐标要引用。</b>
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class AuctionOrder {

    // ===== 状态码（V1 DDL status 列的取值，1-7/d 状态机）=====
    // 状态机只允许三类流转，全部从待支付出发：
    //   0 -> 1 支付（买家）、0 -> 4 取消（买家）、0 -> 5 超时关闭（扫描器）。
    // 2/3（已发货/已完成）由后续发货流程驱动。常量放在实体上，
    // 让"查待支付订单"（PageQuery.status=0）与"推进状态"（WHERE status=0）
    // 引用同一份权威定义，而不是两处各写一个魔数。
    public static final int STATUS_PENDING_PAY = 0;
    public static final int STATUS_PAID = 1;
    public static final int STATUS_SHIPPED = 2;
    public static final int STATUS_FINISHED = 3;
    public static final int STATUS_CANCELLED = 4;
    public static final int STATUS_CLOSED = 5;

    /**
     * 订单号，雪花 ID，非自增。三个理由：
     * 1. 阶段4 分库后多个订单实例各自自增必然撞号；
     * 2. 业务 ID 必须在写库之前就确定 —— 下单成功页要展示订单号、
     *    支付回调要靠订单号关联，自增 ID 要 insert 完才拿到，多一次往返；
     * 3. 自增号泄漏业务量，竞品能从订单号推算你一天多少单。
     * <p>
     * 注意这是全表唯一没有 AUTO_INCREMENT 的主键：ID 由应用生成，插入时必须显式赋值。
     * <p>
     * 【序列化成字符串（1-8）】雪花 ID 约 1.25e17，超出 JS 的
     * Number.MAX_SAFE_INTEGER（约 9.0e15），前端 JSON.parse 会静默截断末几位，
     * 拿截断后的号去拼 /orders/{id}/pay 永远 404。大厂对雪花 ID 的通行契约
     * 就是字符串：精度问题在数据出口解决一次，好过每个前端各自引 BigInt 库。
     */
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long orderId;

    /**
     * 拍品ID。数据库上这列有 UNIQUE KEY uk_goods —— 那是防二次成交的最后一道防线：
     * 即使状态机有 bug、延时消息重复投递、Redis 脑裂双主，DB 也会拒绝第二条成交记录。
     * <p>
     * <b>并发正确性不要只指望代码。代码会改错，唯一索引不会。</b>
     */
    private Long goodsId;

    private Long roomId;

    /** 买受人，即落锤那一刻的最高出价人 */
    private Long buyerId;

    private Long sellerId;

    /** 商品名快照 */
    private String goodsName;

    /** 成交价，权威值。拍品表上不再存 dealPrice */
    private BigDecimal dealPrice;

    /** 0待支付 1已支付 2已发货 3已完成 4买家取消 5超时关闭 */
    private Integer status;

    /**
     * 决定成交的那笔出价流水ID，可从订单一直追到具体一次点击。
     * 与 orderId 同理走字符串契约：流水ID 同期雪花生成，超出 JS 安全整数范围。
     */
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long finalBidId;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime settleTime;

    /**
     * 支付截止时间，延迟消息关单的依据。
     * 建索引 (status, pay_expire_time) 供扫描用。
     * 之所以存"截止时间"而不是"存活秒数"：时间戳可直接比较、可直接展示，
     * 且顺延/重投时目标时刻唯一确定；存秒数则要每次重新计算，容易受处理延迟影响。
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime payExpireTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime paidTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime shipTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime finishTime;

    /** 关闭原因，超时/买家取消/违规取消要能区分 */
    private String closeReason;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime createTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime updateTime;
}
