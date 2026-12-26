package com.chaos.livebid.notify.web;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 房间 WebSocket 通道的处理器（1-5）。
 * <p>
 * 【为什么只认 ping 一种入站消息】
 * 这条通道是"服务端单向推"，客户端不需要通过它改变任何状态。
 * 允许客户端发业务指令（出价、改价）等于开一条绕过 HTTP 鉴权与参数校验的旁路，
 * 所以入站只有一个心跳，其余一律忽略 —— 忽略而不是报错，
 * 因为前端多发一条消息不该导致连接被关掉。
 * <p>
 * 【为什么需要心跳】
 * 中间设备（ Nginx、运营商网关 ）会掐掉一段时间无数据往来的连接，
 * 而服务端毫不知情 —— 它以为连接还在，推送全写进黑洞。
 * 客户端定时发 ping、服务端回 pong，两边都能确认对方还活着；
 * 更重要的是它让连接上有持续流量，避免被中间设备判定为空闲。
 */
@Slf4j
@Component
public class RoomWebSocketHandler extends TextWebSocketHandler {

    private static final String TYPE_PING = "ping";
    private static final String TYPE_PONG = "pong";
    private static final String TYPE_CONNECTED = "connected";

    private final RoomSessionRegistry registry;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public RoomWebSocketHandler(RoomSessionRegistry registry, JsonMapper jsonMapper, Clock clock) {
        this.registry = registry;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Long roomId = roomIdOf(session);
        registry.register(roomId, session);
        // 回一条 connected：让前端能确认"我确实连上了、订阅的是这个房间"，
        // 而不是靠猜。顺带把当前在线数给它，直播间页面可以直接显示。
        // 3-1 时钟对齐：附上服务端此刻时刻，前端一进来就能做一次粗对齐——
        // 握手耗时未知所以精度有限，随后的心跳 pong 往返校准会把它修正到毫秒级。
        send(session, Map.of(
                "type", TYPE_CONNECTED,
                "roomId", roomId,
                "onlineCount", registry.sessions(roomId).size(),
                "serverTimeMillis", clock.millis()));
        log.info("WebSocket 连接建立 sessionId={}, roomId={}, 本房间连接数={}",
                session.getId(), roomId, registry.sessions(roomId).size());
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        String payload = message.getPayload();
        try {
            Map<String, Object> body = jsonMapper.readValue(payload, Map.class);
            if (TYPE_PING.equals(body.get("type"))) {
                send(session, pong(body));
            }
            // 其余类型一律忽略：这条通道不接受任何业务指令。
        } catch (Exception e) {
            // 客户端发来的不是合法 JSON：忽略这一条，不断开连接。
            // 断开的代价（前端要重连）远大于忽略一条垃圾消息。
            log.debug("忽略无法解析的入站消息 sessionId={}, 原因={}", session.getId(), e.getMessage());
        }
    }

    /**
     * 组装心跳回包（3-1 时钟对齐）。
     * <p>
     * 【字段约定】
     * <ul>
     *   <li>{@code ts}：服务端处理时刻（epoch 毫秒）。沿用 1-5 的字段名（WsProbe 按 "ts": 断言）。</li>
     *   <li>{@code clientTs}：回显 ping 里客户端带上的发起时刻（没带就不回）。
     *       客户端拿 t0=clientTs、t1=ts、t3=收到 pong 的本机时刻，
     *       按往返中点估算时钟偏移：offset = t1 - (t0 + t3) / 2。</li>
     * </ul>
     */
    private Map<String, Object> pong(Map<String, Object> body) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("type", TYPE_PONG);
        reply.put("ts", clock.millis());
        Object clientTs = body.get("clientTs");
        if (clientTs instanceof Number number) {
            reply.put("clientTs", number.longValue());
        }
        return reply;
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        registry.unregister(session);
        log.info("WebSocket 连接关闭 sessionId={}, code={}", session.getId(), status.getCode());
    }

    /**
     * 把一段已经序列化好的 JSON 推给某房间的全部连接（1-5/w2 的扇出出口）。
     *
     * @param roomId 房间
     * @param json   事件 JSON
     */
    public void pushToRoom(long roomId, String json) {
        for (WebSocketSession session : registry.sessions(roomId)) {
            sendRaw(session, json);
        }
    }

    private Long roomIdOf(WebSocketSession session) {
        Object roomId = session.getAttributes().get(RoomHandshakeInterceptor.ATTR_ROOM_ID);
        if (roomId == null) {
            // 走到这里说明握手拦截器没放 roomId 就放行了 —— 属于装配错误而非用户输入问题，
            // 让它显形比悄悄推给 0 号房间好。
            throw new IllegalStateException("会话缺少 roomId 属性，握手拦截器未生效 sessionId=" + session.getId());
        }
        return (Long) roomId;
    }

    private void send(WebSocketSession session, Object payload) {
        try {
            sendRaw(session, jsonMapper.writeValueAsString(payload));
        } catch (Exception e) {
            log.warn("序列化推送内容失败 sessionId={}, 原因={}", session.getId(), e.getMessage());
        }
    }

    /**
     * 单条会话的发送。
     * <p>
     * 【为什么必须 synchronized(session)】
     * WebSocketSession 的发送不是线程安全的：两个线程同时写同一条连接，
     * 标准会话实现会直接抛 IllegalStateException（"The remote endpoint was in state [TEXT_PARTIAL_WRITING]"）。
     * 而本项目的推送天然是多线程的 —— 每个房间的扇出、每次出价触发的事件、
     * 加上心跳回包，撞在同一条连接上是常态而不是意外。
     * <p>
     * 【为什么发送失败只记日志】
     * 推送是尽力送达：一条连接写失败（对端已断、网络抖动）不该让整次扇出失败，
     * 更不该影响出价主链路。断开由 afterConnectionClosed 收尾。
     */
    private void sendRaw(WebSocketSession session, String json) {
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(json));
                }
            }
        } catch (Exception e) {
            log.warn("推送失败 sessionId={}, 原因={}", session.getId(), e.getMessage());
        }
    }
}
