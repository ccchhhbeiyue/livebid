package com.chaos.livebid.platform.inbound;

import com.chaos.livebid.api.PlatformViewerEventMessage;
import com.chaos.livebid.platform.gateway.LivePlatformInbound;
import com.chaos.livebid.platform.model.PlatformViewerEvent;
import com.chaos.livebid.remote.client.RoomInternalClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 入站事件分发器（3-3 建立，阶段4 改为跨服务转发）：{@link LivePlatformInbound} 的实现。
 * <p>
 * 【为什么在这里翻译成 api 消息再转发】
 * 关心平台观众事件的业务域在 room 服务（进房 → total_view_count + 1）。
 * PlatformViewerEvent 是 platform 域内部模型，不能跨服务泄漏；
 * 本类做一次 模型 → {@link PlatformViewerEventMessage} 的翻译，
 * 然后经 Feign 调 room 的 {@code POST /internal/rooms/viewer-events}。
 * <p>
 * 【拆分前后的语义对照】
 * 拆分前：遍历内存里的 {@code List<PlatformViewerEventListener>}（room 的实现经
 * 同进程组件扫描注入），每个监听者单独 try-catch。
 * 拆分后：收件人只剩 room 一处，一次 Feign 调用；try-catch 保留 ——
 * 转发失败绝不能把已扣掉幂等位的回调变成 500（平台重投会被"已处理"挡掉，事件就丢了），
 * 记 WARN 让回调照常返回成功。
 * <p>
 * 【为什么同步调用而不是异步】
 * 回调请求要立刻给平台回 200；room 的进房计数只是一条 UPDATE，足够快。
 * 异步化（线程池/MQ）会把"事件是否送达"变成不可观测，留给未来真的需要时再改。
 */
@Slf4j
@Service
public class PlatformInboundDispatcher implements LivePlatformInbound {

    private final RoomInternalClient roomInternalClient;

    public PlatformInboundDispatcher(RoomInternalClient roomInternalClient) {
        this.roomInternalClient = roomInternalClient;
    }

    @Override
    public void receive(PlatformViewerEvent event) {
        if (event == null) {
            log.warn("平台观众事件分发收到 null 事件，忽略");
            return;
        }
        PlatformViewerEventMessage message = new PlatformViewerEventMessage(
                event.type().name(),
                event.room().externalRoomId(),
                event.viewerId(),
                event.viewerNickname(),
                event.content(),
                event.occurredAtMillis());
        log.info("平台观众事件分发 type={}, roomCode={}, viewerId={}",
                message.type(), message.roomCode(), message.viewerId());
        try {
            roomInternalClient.onViewerEvent(message);
        } catch (Exception e) {
            // 转发失败不影响回调成功响应：事件已在 platform 侧扣掉幂等位，
            // 返回 500 会让平台重投被"已处理"挡掉，事件静默丢失；记 WARN 留排查线索。
            log.warn("平台观众事件转发 room 服务失败 type={}, roomCode={}, 原因={}",
                    message.type(), message.roomCode(), e.getMessage());
        }
    }
}
