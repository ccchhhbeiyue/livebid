package com.chaos.livebid.room.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code livebid.live.*} 配置段的绑定对象（2-3 自建 WebRTC 直播流）。
 * <p>
 * 【为什么要有这份配置】
 * 流地址由后端统一分配，而不是前端写死：前端不该知道流媒体服务器部署在哪台机器、
 * 走 http 还是 https；换环境只改配置（WEBRTC_BASE_URL），不用重新构建前端。
 * <p>
 * 【为什么流路径用 roomCode】
 * roomCode 是对外不可预测短码（32^8 组合），直接当 MediaMTX 的 path：
 * 推流端（/whip）与拉流端（/whep）天然共用同一条路径，且不可被枚举。
 * <p>
 * 【为什么用 record + 紧凑构造器】
 * 与 AuctionRuleProperties 同款：配置启动后只读；格式不对在启动那一刻就失败，
 * 而不是等到某次开播才拼出一个连不上的地址。
 *
 * @param webrtcBaseUrl MediaMTX WebRTC HTTP 信令基础地址，如 http://localhost:8889（无尾斜杠）
 */
@ConfigurationProperties(prefix = "livebid.live")
public record LiveStreamProperties(String webrtcBaseUrl) {

    public LiveStreamProperties {
        if (webrtcBaseUrl == null || webrtcBaseUrl.isBlank()) {
            throw new IllegalArgumentException("livebid.live.webrtc-base-url 必须配置");
        }
        webrtcBaseUrl = webrtcBaseUrl.trim();
        if (!webrtcBaseUrl.startsWith("http://") && !webrtcBaseUrl.startsWith("https://")) {
            throw new IllegalArgumentException(
                    "livebid.live.webrtc-base-url 必须以 http:// 或 https:// 开头，当前 " + webrtcBaseUrl);
        }
        // 统一去掉尾斜杠：保证 streamUrlFor 拼出来的地址只有一个分隔符
        while (webrtcBaseUrl.endsWith("/")) {
            webrtcBaseUrl = webrtcBaseUrl.substring(0, webrtcBaseUrl.length() - 1);
        }
    }

    /**
     * 给房间分配流地址（开播时落库到 live_room.stream_url）。
     * 前端在其后拼 /whip 得到推流入口、拼 /whep 得到拉流入口。
     */
    public String streamUrlFor(String roomCode) {
        return webrtcBaseUrl + "/" + roomCode;
    }
}
