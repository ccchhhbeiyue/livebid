package com.chaos.livebid.room.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 直播间，对应表 live_room。本系统的聚合根。
 * <p>
 * 为什么必须有这张表：直播竞拍的实时性全部以"房间"为边界 ——
 * WebSocket 订阅的 channel 按房间划分、Redis 排名 key 挂在房间下、
 * 在线人数是房间维度、限流是房间维度（爆款房间不能拖垮整站）。
 * 没有房间实体，上述任何一项都没有承载对象，这也就是"商品表 CRUD"
 * 和"直播竞拍系统"之间的区别。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class LiveRoom {

    /**
     * 内部主键，全链路只在服务之间传递，永不出现在对外 URL。
     */
    private Long roomId;

    /**
     * 对外房间号。与主键分离的理由是防枚举：
     * 若 URL 是 /room/3，把 3 改成 4 就能遍历你全部直播间及其在线人数、成交额。
     * 同时自增号会泄漏业务量（从房间号能推算开了多少场）。
     * 对外一律用不可预测短码，这是"越权/枚举"类问题的标准解法。
     */
    private String roomCode;

    /** 主播（商家）用户ID */
    private Long anchorId;

    private String roomTitle;

    private String coverImg;

    /**
     * 视频流地址（2-3）：自建 WebRTC 流（MediaMTX）的路径根地址，
     * 形如 {@code http://localhost:8889/<roomCode>}，由开播动作写入、下播清空。
     * 推流端在其后拼 /whip（WHIP），观看端拼 /whep（WHEP）。
     * 把"画面通道"和"数据通道"分开建模，
     * 是因为两者延迟特性完全不同，需要各自独立扩容。
     */
    private String streamUrl;

    /** 0未开播 1直播中 2已结束 */
    private Integer status;

    /**
     * 当前在线人数。权威值在 Redis（进退房是高频事件，写库必然成为瓶颈），
     * 这里只是定时回写的快照，用于房间列表展示与冷启动恢复。
     */
    private Integer onlineCount;

    /** 累计观看人次，单调递增，可容忍少量丢失 */
    private Integer totalViewCount;

    /**
     * 正在竞拍的拍品ID。这是全表唯一一处刻意冗余：
     * 每个观众进房首屏都要问"现在在拍什么"，属于最高频读路径，
     * 冗余一列省掉一次 join 或一次额外查询。
     * <p>
     * 冗余的成熟判断标准：不是"能不能冗余"，而是"谁是权威、何时同步、不一致窗口多久"。
     * 这里权威是 auction_goods.status，同步时机是开拍/落锤，不一致窗口 = 一次事件投递。
     */
    private Long currentGoodsId;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime startTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime endTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime createTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime updateTime;
}
