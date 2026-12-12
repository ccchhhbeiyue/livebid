package com.chaos.livebid.notify.redis;

import com.chaos.livebid.notify.web.RoomWebSocketHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 房间事件订阅器：收到 Redis 频道消息后推给本机持有的该房间连接（1-5/w2）。
 * <p>
 * 【为什么消息体原样转发，不再反序列化】
 * 事件在发布侧已经序列化过，订阅侧唯一的职责是"送到"。
 * 反序列化再序列化会白做两遍 JSON 解析，而且中途一旦有字段对不上，
 * 故障点就从一个变成两个 —— 通道层的代码不该懂业务载荷的形状。
 * <p>
 * 【为什么这里不判空房间的连接数】
 * 没有连接的频道消息直接就是一次空遍历，比先查再判更省事，
 * 也避免"查的时候有、推的时候没有"这类竞态。
 */
@Slf4j
@Component
public class RoomEventSubscriber {

    private final RoomWebSocketHandler roomWebSocketHandler;

    public RoomEventSubscriber(RoomWebSocketHandler roomWebSocketHandler) {
        this.roomWebSocketHandler = roomWebSocketHandler;
    }

    /**
     * Redis 消息回调。
     *
     * @param message 消息，channel 是频道名，body 是事件 JSON
     * @param pattern 命中的订阅模式，本处不用
     */
    public void onMessage(Message message, byte[] pattern) {
        Long roomId = RoomEventChannel.roomIdOf(message.getChannel());
        if (roomId == null) {
            // 频道名对不上我们的格式：只可能是有人往 Redis 里手工发了别的东西。
            log.warn("收到无法识别的事件频道，已忽略 channel={}",
                    new String(message.getChannel(), StandardCharsets.UTF_8));
            return;
        }
        String json = new String(message.getBody(), StandardCharsets.UTF_8);
        roomWebSocketHandler.pushToRoom(roomId, json);
    }
}
