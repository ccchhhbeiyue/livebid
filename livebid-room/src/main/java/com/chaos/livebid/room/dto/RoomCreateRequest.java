package com.chaos.livebid.room.dto;

import com.chaos.livebid.room.entity.LiveRoom;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 创建直播间的请求体。
 * <p>
 * 【为什么只有三个字段】
 * 与 AuctionGoodsSaveRequest 同一条防线逻辑：客户端能表达的只有"内容的意愿"，
 * 一切身份与状态类字段在契约里根本不存在 ——
 * <ul>
 *   <li>anchorId：主播就是当前登录人，由 service 从 CurrentUserApi 取（sellerId 的同款修法）；</li>
 *   <li>roomCode：服务端生成的对外短码，客户端若可自选，抢注靓号与碰撞攻击都会来；</li>
 *   <li>status / onlineCount / currentGoodsId / 时间戳：全部由数据库默认值或后续状态机动作建立，
 *       新建的房间只可能是"未开播"，让客户端传 status 等于允许它凭空造一个"直播中"的房间。</li>
 * </ul>
 */
@Data
public class RoomCreateRequest {

    /** 与列定义 VARCHAR(128) 对齐。超长在严格模式下会抛 SQL 异常，错误信息里带 SQL 片段 */
    @NotBlank(message = "房间标题不能为空")
    @Size(max = 128, message = "房间标题最多 128 个字符")
    private String roomTitle;

    /** 与列定义 VARCHAR(255) 对齐 */
    @Size(max = 255, message = "封面图 URL 最多 255 个字符")
    private String coverImg;

    /**
     * 视频流地址，可空。阶段3 接入 LivePlatformGateway 后由自建流回填，
     * 现阶段允许商家先填第三方拉流地址试跑。
     */
    @Size(max = 255, message = "视频流地址最多 255 个字符")
    private String streamUrl;

    /**
     * 转成持久化实体。逐字段赋值而非 BeanUtils.copyProperties，
     * 理由与 AuctionGoodsSaveRequest#toEntity 相同：实体新增字段时，
     * 编译器会逼你显式决定"这个新字段允许客户端写入吗"。
     * <p>
     * 这里不给 anchorId / roomCode / status 等任何字段赋值，它们只能由服务端建立。
     */
    public LiveRoom toEntity() {
        LiveRoom entity = new LiveRoom();
        entity.setRoomTitle(roomTitle);
        entity.setCoverImg(coverImg);
        entity.setStreamUrl(streamUrl);
        return entity;
    }
}
