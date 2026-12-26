package com.chaos.livebid.room.listener;

import com.chaos.livebid.api.PlatformViewerEventMessage;
import com.chaos.livebid.api.PlatformViewerEventListener;
import com.chaos.livebid.room.mapper.LiveRoomMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 平台观众事件的房间域监听者（3-3 入站联动）。
 * <p>
 * 【当前只做一件事：进房 → total_view_count + 1】
 * 这是入站回调链路最直接可观察的业务联动：模拟平台推一条 ENTER 回调，
 * 房间详情的累计观看人次应 +1（冒烟据此验收整条"验签 → 分发 → 落库"链路）。
 * COMMENT / LIKE / GIFT 暂不产生本地事实，直接忽略 —— 不提前为没有需求的类型造表。
 * <p>
 * 【为什么实现的是 api 接口】
 * 与 RoomQueryApiImpl 同一个装配模式：契约在 api、实现在数据的主人（room）这里，
 * platform 只认 PlatformViewerEventListener，不依赖 room。
 * 阶段4 拆分后 platform 不再同进程注入本 Bean，而是 Feign 调 room 的
 * {@code POST /internal/rooms/viewer-events}（RoomInternalController），
 * 由控制器委托本监听者的 onViewerEvent —— 业务逻辑零改动。
 */
@Slf4j
@Component
public class RoomViewerEventListener implements PlatformViewerEventListener {

    private final LiveRoomMapper liveRoomMapper;

    public RoomViewerEventListener(LiveRoomMapper liveRoomMapper) {
        this.liveRoomMapper = liveRoomMapper;
    }

    @Override
    public void onViewerEvent(PlatformViewerEventMessage event) {
        if (!PlatformViewerEventMessage.TYPE_ENTER.equals(event.type())) {
            return;
        }
        int rows = liveRoomMapper.incrementTotalViewCountByRoomCode(event.roomCode());
        if (rows == 0) {
            // 回调指向不存在的房间（模拟平台不会校验房间存在性）：忽略，不算失败
            log.debug("平台进房事件指向不存在的房间，忽略 roomCode={}", event.roomCode());
        }
    }
}
