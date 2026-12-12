package com.chaos.livebid.notify.service.impl;

import com.chaos.livebid.api.RoomEvent;
import com.chaos.livebid.api.RoomEventPublisher;
import com.chaos.livebid.notify.redis.RoomEventChannel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 房间事件发布实现：把事件发到 Redis 频道，由所有实例的订阅器扇出（1-5/w2）。
 * <p>
 * 【为什么发布要走 Redis 而不是直接调本机的 WebSocket 处理器】
 * 多实例部署时，出价请求落在实例 A、观众连接在实例 B 是常态。
 * A 手里没有那条连接，本机直推等于石沉大海。
 * 发到 Redis 频道后每个实例都会收到，各自推给本机持有的连接。
 * 单实例下自己发自己收，链路与多实例完全一致，不存在"本地能跑、上线就漏"的差别。
 * <p>
 * 【为什么吞掉所有异常】
 * 契约里写死的：推送失败绝不能让调用方失败。
 * 出价已经推进了 Redis 热态、落了流水，此刻因为"通知没发出去"把出价回滚或抛成 500，
 * 等于让通知故障升级成资金事故。代价只是前端晚一次刷新才看到最新排名。
 */
@Slf4j
@Component
public class RoomEventPublisherImpl implements RoomEventPublisher {

    private final StringRedisTemplate redisTemplate;
    private final JsonMapper jsonMapper;

    public RoomEventPublisherImpl(StringRedisTemplate redisTemplate, JsonMapper jsonMapper) {
        this.redisTemplate = redisTemplate;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void publish(RoomEvent event) {
        if (event == null) {
            return;
        }
        try {
            String json = jsonMapper.writeValueAsString(event);
            redisTemplate.convertAndSend(RoomEventChannel.of(event.roomId()), json);
        } catch (Exception e) {
            log.warn("发布房间事件失败 roomId={}, type={}, 原因={}",
                    event.roomId(), event.type(), e.getMessage());
        }
    }
}
