package com.chaos.livebid.notify.web;

import com.chaos.livebid.api.RoomQueryApi;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/**
 * 握手拦截器：把 URL 里的 roomId 解析出来、校验房间真的存在，再放进会话属性（1-5）。
 * <p>
 * 【为什么在握手阶段就校验，而不是连上之后再查】
 * 握手是唯一能返回 HTTP 状态码的时机。连上之后再发现房间不存在，
 * 只能发一条错误消息然后关闭连接 —— 前端拿到的是一个"连上了又立刻断开"的诡异体验，
 * 而且这段连接已经占过服务器资源。
 * <p>
 * 【为什么校验的是"存在"而不是"直播中"】
 * 观众会提前进房间等开播，这时的房间 status 不是直播中。
 * 若要求直播中才允许连接，观众就永远只能在开播瞬间挤进来。
 * 房间存在性是唯一该在握手时拦的条件。
 * <p>
 * 【为什么走 RoomQueryApi 而不是直查 live_room】
 * notify 不依赖任何业务模块（见本模块 pom 的铁律），
 * 房间存在性只能通过 api 契约问 —— 阶段4 拆服务时这条调用一对一换成 RPC。
 */
@Component
public class RoomHandshakeInterceptor implements HandshakeInterceptor {

    /** 会话属性里存放 roomId 的键，handler 与注册表都靠它。 */
    public static final String ATTR_ROOM_ID = "roomId";

    /** 路径前缀，必须与 WebSocketConfig 注册的端点逐字一致。 */
    private static final String PATH_PREFIX = "/ws/rooms/";

    private final RoomQueryApi roomQueryApi;

    public RoomHandshakeInterceptor(RoomQueryApi roomQueryApi) {
        this.roomQueryApi = roomQueryApi;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request,
                                   ServerHttpResponse response,
                                   WebSocketHandler wsHandler,
                                   Map<String, Object> attributes) {
        Long roomId = parseRoomId(request.getURI().getPath());
        if (roomId == null) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }
        if (!roomQueryApi.existsById(roomId)) {
            response.setStatusCode(HttpStatus.NOT_FOUND);
            return false;
        }
        attributes.put(ATTR_ROOM_ID, roomId);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request,
                               ServerHttpResponse response,
                               WebSocketHandler wsHandler,
                               Exception exception) {
        // 握手后无需处理：成功即进 handler，失败已在 beforeHandshake 里拒掉。
    }

    /**
     * 从路径里取最后一段当 roomId。
     * <p>
     * 不依赖 Spring 的路径变量解析：WebSocket 握手阶段拿不到 @PathVariable，
     * 而且这里的规则极简（最后一段是数字），自己解析比引入一套匹配器更直白。
     *
     * @return 解析失败（不是数字、缺段）时返回 null
     */
    private Long parseRoomId(String path) {
        if (path == null || !path.startsWith(PATH_PREFIX)) {
            return null;
        }
        String tail = path.substring(PATH_PREFIX.length());
        if (tail.isEmpty() || tail.contains("/")) {
            return null;
        }
        try {
            return Long.valueOf(tail);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
