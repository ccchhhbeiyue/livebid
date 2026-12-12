package com.chaos.livebid.room.service;

import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.room.dto.RoomCreateRequest;
import com.chaos.livebid.room.dto.RoomPageQuery;
import com.chaos.livebid.room.entity.LiveRoom;

/**
 * 直播间业务接口。
 * <p>
 * r1 创建与详情，r2 开播/下播，r3 广场分页。
 */
public interface RoomService {

    /**
     * 创建直播间，返回对外房间号 roomCode。
     * <p>
     * 返回 roomCode 而不是内部 roomId：roomId 永不出现在对外契约里（防枚举），
     * 前端拿着 roomCode 就能直接调详情接口，无需再查一次。
     * <p>
     * 权限：观众 403；商家/运营可建，主播即本人。
     */
    String create(RoomCreateRequest request);

    /** 按对外房间号查详情，不存在抛 ROOM_NOT_FOUND(40401)。公开读，无需登录 */
    LiveRoom getByRoomCode(String roomCode);

    /**
     * 开播：0未开播 → 1直播中，写 start_time。
     * <p>
     * 权限：仅主播本人（开播是经营决策，运营也不能替别人开播）；观众 403。
     * 失败归因：不存在 404 / 非本人 403 / 已在直播 40901 / 已结束 40902。
     */
    void start(String roomCode);

    /**
     * 下播：1直播中 → 2已结束，写 end_time。
     * <p>
     * 权限：主播本人，或运营强制下播（审核权，与“运营可下架任何拍品”同源）；观众 403。
     * 失败归因：不存在 404 / 非本人且非运营 403 / 尚未开播 40903 / 已结束 40902。
     */
    void stop(String roomCode);

    /** 广场分页列表。公开读；排序固定为在线人数降序 + room_id 收束（贴合索引） */
    PageResult<LiveRoom> page(RoomPageQuery query);
}
