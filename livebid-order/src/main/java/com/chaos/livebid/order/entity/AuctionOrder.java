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

    /**
     * 订单号，雪花 ID，非自增。三个理由：
     * 1. 阶段4 分库后多个订单实例各自自增必然撞号；
     * 2. 业务 ID 必须在写库之前就确定 —— 下单成功页要展示订单号、
     *    支付回调要靠订单号关联，自增 ID 要 insert 完才拿到，多一次往返；
     * 3. 自增号泄漏业务量，竞品能从订单号推算你一天多少单。
     * <p>
     * 注意这是全表唯一没有 AUTO_INCREMENT 的主键：ID 由应用生成，插入时必须显式赋值。
     */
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

    /** 决定成交的那笔出价流水ID，可从订单一直追到具体一次点击 */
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
