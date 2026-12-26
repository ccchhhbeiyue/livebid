package com.chaos.livebid.auction.event;

import com.chaos.livebid.api.RoomEvent;
import com.chaos.livebid.api.RoomEventPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 房间事件发布实现（阶段4 从 livebid-notify 搬到 livebid-auction）。
 * <p>
 * 【为什么跟着生产者走】
 * 事件的生产者（出价、落锤）都在 auction 服务；发布动作只是"把事件 JSON 发到 Redis 频道"，
 * 不需要知道任何 WebSocket 连接，放 auction 避免为一次 Redis publish 再走一次远程调用。
 * 订阅端（订阅 livebid:events:room:* 并推给本机 WS 连接）仍留在 livebid-notify。
 * <p>
 * 【频道协议跨服务】
 * 频道前缀必须与 livebid-notify 的 RoomEventChannel 逐字一致（livebid:events:room:{roomId}）。
 * 两端分属不同服务，无法共享一个 Java 常量 —— 改这里必须同步改 notify，
 * 否则事件发到了没人订阅的频道，前端静默收不到推送（没有报错，只有"怎么没刷新"）。
 * <p>
 * 【为什么吞掉所有异常】
 * 契约里写死的：推送失败绝不能让调用方失败。
 * 出价已经推进了 Redis 热态、落了流水，此刻因为"通知没发出去"把出价回滚或抛成 500，
 * 等于让通知故障升级成资金事故。代价只是前端晚一次刷新才看到最新排名。
 */
@Slf4j
@Component
public class RoomEventPublisherImpl implements RoomEventPublisher {

    /** 与 notify 的 RoomEventChannel 保持一致的频道前缀（跨服务协议，改动须同步） */
    private static final String CHANNEL_PREFIX = "livebid:events:room:";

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
            redisTemplate.convertAndSend(CHANNEL_PREFIX + event.roomId(), json);
        } catch (Exception e) {
            log.warn("发布房间事件失败 roomId={}, type={}, 原因={}",
                    event.roomId(), event.type(), e.getMessage());
        }
    }
}
