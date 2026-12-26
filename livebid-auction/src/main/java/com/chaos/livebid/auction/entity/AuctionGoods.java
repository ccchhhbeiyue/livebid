package com.chaos.livebid.auction.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 拍品，对应表 auction_goods。
 * <p>
 * 与旧版本的三处结构性变化：
 * 1. 增加 roomId —— 没有房间，"实时广播""在线人数""房间级限流"全都无处承载；
 * 2. sellerName/buyerName 改为 sellerId —— 用名字建关联会在改名/同名时断掉，
 * 名字是展示时 join 出来的，不是存储时的外键语义；
 * 3. 移除 dealPrice —— 成交价属于订单事实，放在拍品上会产生更新异常
 * （改了订单忘改拍品，两边就不一致）。真要冗余也必须先声明谁是权威来源。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class AuctionGoods {

    private Long goodsId;

    /**
     * 所属直播间。这是本系统最重要的一个关联：
     * 出价校验、排名 key、广播 channel 全部以 (roomId, goodsId) 为坐标。
     */
    private Long roomId;

    private Long sellerId;

    private String goodsName;

    private String goodsImg;

    /** 拍品视频地址（2-2 扩展）：站内相对地址 /uploads/yyyyMM/<uuid>.mp4|webm；null 表示无视频 */
    private String goodsVideo;

    private String detail;

    /**
     * 状态机取值：0未开始 1竞拍中 2结算中 3已成交 4已流拍 5已取消。
     * <p>
     * 2(SETTLING) 是这一步新增的关键中间态。它要解决的问题是：
     * 到期落锤与"最后一刻出价"并发时，若只有 1 和 3 两个状态，
     * 落锤任务读到的还是 1，于是出价任务和落锤任务会同时认为自己有权改状态，
     * 结果是同一件货卖给两个人。SETTLING 把"已停止接受出价、正在确定成交价"
     * 这个事实写进数据本身，而不是靠代码里的隐式 if —— 隐式状态在并发下必然漏判。
     */
    private Integer status;

    /**
     * 金额一律 BigDecimal，对应 DECIMAL(12,2)。
     * 绝不能用 double：0.1 在二进制下是无限循环小数，步长累加 100 次后
     * "100.00" 会变成 99.99999999，导致合法出价被判定为价格不足。
     * <p>
     * 推论：比较金额必须用 compareTo()，不能用 equals()。
     * new BigDecimal("1.0").equals(new BigDecimal("1.00")) 返回 false，因为 scale 不同。
     */
    private BigDecimal startPrice;

    /** 加价幅度。出价必须满足 bid >= currentPrice + stepPrice */
    private BigDecimal stepPrice;

    /** 一口价。null 表示该拍品不支持一口价（不能用 0 表示，0 是合法金额） */
    private BigDecimal fixedPrice;

    /**
     * 当前最高价的冷快照。
     * 竞拍进行中权威值在 Redis，这个列只在开拍时初始化、落锤时/定期快照回写。
     * 需要能回答"出价为什么不写库"：高频写库是延迟的最大来源，
     * INSERT + 索引维护 + binlog + 事务，做不到毫秒级。
     */
    private BigDecimal currentPrice;

    /** 当前最高出价人，权威值在 Redis ZSet */
    private Long topUserId;

    /**
     * 最新有效出价时间（落锤时回写的快照）。
     * 竞拍进行中权威值在 Redis 热态 topBidTimeMillis；本列只在落锤时写入。
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime topBidTime;

    /** 有效出价次数，前端展示"已出价 N 次" */
    private Integer bidCount;

    /**
     * 计划开拍/结束时间：由开拍动作写入，之后永不修改。
     * <p>
     * 【2-1 起 plannedEndTime 的语义】开拍时写入"首手窗口截止"= 开拍 + 30s
     * （无人出价则到期流拍的时刻），不再来自商品自带的 duration_seconds（已删）。
     * 有人出价后真实结束时刻由 Redis 热态 endMillis 表达（每手重置为 now + quiet + confirm），
     * 本列不回写、退化为审计字段；actual_* 才是真实发生的时刻。
     * 审计字段的用途是事后归因，不是事后展示。
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime plannedStartTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime plannedEndTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime actualStartTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime actualEndTime;

    /** 顺延次数（1-6 遗留列）：2-1 取消防绝杀顺延后恒为 0，保留列与字段维持落库契约 */
    private Integer extendCount;

    /**
     * 乐观锁版本号。注意作用范围：只用于非出价路径（如商家取消拍品、修改商品信息）。
     * 出价主链路不使用它 —— 出价走 Redis Lua 单往返原子操作，天然串行化，
     * 比"读版本号→比较→带版本更新→重试"少两次往返且无重试风暴。
     * 分清哪些并发问题用乐观锁、哪些用原子操作，是这一栏注释存在的全部意义。
     */
    private Integer version;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime createTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime updateTime;
}
