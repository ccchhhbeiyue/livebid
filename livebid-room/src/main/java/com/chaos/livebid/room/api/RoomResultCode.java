package com.chaos.livebid.room.api;

import com.chaos.livebid.common.api.ResultCode;

/**
 * 直播间域专属结果码。
 * <p>
 * 段位规则与 AuctionResultCode 一致：前 3 位对齐 HTTP 状态，后 2 位是域内序号。
 * 各域独立编号互不冲突（40401 在 auction 是"拍品不存在"、在 room 是"房间不存在"，
 * 前端按接口路径就能区分语境，无需全局唯一）。
 * <p>
 * 【序号预留】阶段1-3 之后若出现新的冲突场景（如“房内有拍品正在竞拍不可下播”），
 * 继续往 409xx 尾部追加，已发布的码值永不改动 ——
 * 码值一旦发布给前端就不能改，改了等于悄悄破坏所有已写好的分支判断。
 */
public enum RoomResultCode implements ResultCode {

    // ===== 404xx 资源不存在 =====

    ROOM_NOT_FOUND(40401, "直播间不存在或已被删除"),

    // ===== 409xx 状态冲突 =====
    // 三个码对应状态机（0未开播 → 1直播中 → 2已结束，单向无回头路）的三种非法迁移：
    // 前端据码分流提示：“已在直播”无需重试、“已结束”引导回广场、“未开播”是调用顺序错了。

    /** 重复开播：status 已是 1 */
    ROOM_ALREADY_LIVING(40901, "直播间已在直播中"),

    /** 对已结束的房间开播或下播：status 已是 2，单向流转不允许重开 */
    ROOM_ALREADY_ENDED(40902, "直播间已结束"),

    /** 下播一个还没开播的房间：status 还是 0 */
    ROOM_NOT_LIVING(40903, "直播间尚未开播");

    private final int code;
    private final String message;

    RoomResultCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public int getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }
}
