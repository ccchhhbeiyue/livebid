package com.chaos.livebid.platform.gateway;

import com.chaos.livebid.platform.model.PlatformRoom;

/**
 * 本地驱动平台直播状态的能力口（3-3，仅模拟适配器实现）。
 * <p>
 * 【为什么不是 LivePlatformGateway 上的方法】
 * 真实平台（抖音等）的直播状态由平台自身决定，本地只能"查"不能"改"；
 * 把 markLive / markOffline 放进正式出站端口等于逼真实适配器实现一个它做不到的方法。
 * 单独定义成可选能力接口：模拟适配器顺带实现，装配处（PlatformConfig）
 * 用 {@code instanceof} 判定后传给同步实现；真实适配器不实现，开播/下播同步自动跳过状态驱动，
 * 而绑商品 / 回传结果等平台确实支持的能力照常走 LivePlatformGateway。
 */
public interface PlatformLiveStateDriver {

    /** 把房间在模拟平台上置为直播中（对应本地开播成功） */
    void markLive(PlatformRoom room);

    /** 把房间在模拟平台上置为下播（对应本地下播成功） */
    void markOffline(PlatformRoom room);
}
