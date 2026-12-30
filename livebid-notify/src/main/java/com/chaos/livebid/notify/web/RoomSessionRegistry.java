package com.chaos.livebid.notify.web;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 房间 → WebSocket 会话 的注册表（1-5）。
 * <p>
 * 【为什么需要它】
 * 推送是"把一条事件送给某个房间的所有连接"，所以必须有一张
 * roomId → 该房间当前所有会话 的反向索引。没有它，每次推送都要遍历全部连接
 * 逐个比对房间，连接数上万时是 O(全量) 的无谓扫描。
 * <p>
 * 【为什么额外维护 sessionId → roomId】
 * 断开时只知道"哪条连接断了"，WebSocketSession 上没有 roomId 这个概念。
 * 让 handler 在握手阶段把 roomId 塞进 attributes 能解决，
 * 但注册表自己维护映射更内聚：unregister 只吃 session，不要求调用方记得带房间号。
 * <p>
 * 【为什么空房间要顺手删掉】
 * 房间是长期存在的对象，但"当前有连接的房间"是瞬时状态。
 * 不删的话这张表会以"历史上开过的房间数"为上界一直增长 ——
 * 内存泄漏的经典形状：条目再也不会被访问，却永远占着位置。
 */
@Component
public class RoomSessionRegistry {

    private final ConcurrentMap<Long, Set<WebSocketSession>> sessionsByRoom = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> roomBySessionId = new ConcurrentHashMap<>();

    public RoomSessionRegistry(MeterRegistry meterRegistry) {
        // 阶段5-1 指标：在线连接数 / 有连接房间数。Gauge 采集时只读内存计数，无额外开销
        Gauge.builder("livebid.ws.sessions", this, registry -> registry.sessionCount())
                .description("当前 WebSocket 在线连接数")
                .register(meterRegistry);
        Gauge.builder("livebid.ws.rooms", this, registry -> registry.roomCount())
                .description("当前有 WebSocket 连接的房间数")
                .register(meterRegistry);
    }

    /**
     * 登记一条新连接。
     *
     * @param roomId  握手时已校验存在的房间
     * @param session 新建立的会话
     */
    public void register(long roomId, WebSocketSession session) {
        sessionsByRoom.computeIfAbsent(roomId, key -> ConcurrentHashMap.newKeySet()).add(session);
        roomBySessionId.put(session.getId(), roomId);
    }

    /**
     * 注销一条连接（断开、异常关闭都走这里）。
     * <p>
     * 幂等：重复调用不会出错 —— 断开事件在某些实现下可能触发两次。
     *
     * @param session 已关闭的会话
     */
    public void unregister(WebSocketSession session) {
        Long roomId = roomBySessionId.remove(session.getId());
        if (roomId == null) {
            return;
        }
        Set<WebSocketSession> sessions = sessionsByRoom.get(roomId);
        if (sessions == null) {
            return;
        }
        sessions.remove(session);
        if (sessions.isEmpty()) {
            // computeIfPresent + remove(k, v) 的组合是原子的：
            // 若此刻有另一条连接并发注册进来，remove(key, value) 会因 value 不匹配而放弃，
            // 不会把刚注册的会话连同房间一起抹掉。
            sessionsByRoom.remove(roomId, sessions);
        }
    }

    /**
     * 取某房间当前的全部会话。
     *
     * @return 会话集合，没有连接时为空集合，永不为 null
     */
    public Set<WebSocketSession> sessions(long roomId) {
        return sessionsByRoom.getOrDefault(roomId, Set.of());
    }

    /** 当前有连接的房间数，用于观测与冒烟断言。 */
    public int roomCount() {
        return sessionsByRoom.size();
    }

    /** 当前连接总数，用于观测与冒烟断言。 */
    public int sessionCount() {
        return roomBySessionId.size();
    }
}
