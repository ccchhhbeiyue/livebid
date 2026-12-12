package com.chaos.livebid.notify.config;

import com.chaos.livebid.notify.web.RoomHandshakeInterceptor;
import com.chaos.livebid.notify.web.RoomWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * WebSocket 通道配置（1-5）。
 * <p>
 * 【为什么用原生 WebSocket 而不是 STOMP】
 * 本项目只有"服务端单向推"一种场景：出价事件、排名 diff、落锤通知。
 * STOMP 的订阅/应答/事务/消息代理在这里全用不上，代价却是实打实的：
 * 前端要引 stomp.js、握手多一层 SockJS 兼容、调试时多一套帧格式要读。
 * 原生 WS 加一个 JSON 协议足够，而且每一行行为都在本模块里读得到。
 * <p>
 * 【为什么端点是 /ws/rooms/{roomId} 而不是 /ws + 订阅消息】
 * "连接即订阅房间"：一个连接对应一个房间，路由天然清晰，
 * 服务端不需要维护"这条连接订阅了哪些频道"的状态。
 * 直播间里观众本来就只看一个房间，这个简化没有功能损失。
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final RoomWebSocketHandler roomWebSocketHandler;
    private final RoomHandshakeInterceptor roomHandshakeInterceptor;

    public WebSocketConfig(RoomWebSocketHandler roomWebSocketHandler,
                           RoomHandshakeInterceptor roomHandshakeInterceptor) {
        this.roomWebSocketHandler = roomWebSocketHandler;
        this.roomHandshakeInterceptor = roomHandshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(roomWebSocketHandler, "/ws/rooms/*")
                .addInterceptors(roomHandshakeInterceptor)
                // 开发期放开跨域：前端 dev server 与后端不同源。
                // 生产必须收敛成具体域名 —— 放开等于允许任何网站用用户的浏览器
                // 连上这条通道（虽然本通道只读、不带凭证，但仍是可被滥用的资源）。
                .setAllowedOriginPatterns("*");
    }
}
