package com.chaos.livebid.platform.inbound;

import com.chaos.livebid.api.PlatformViewerEventMessage;
import com.chaos.livebid.api.internal.RoomCodeResponse;
import com.chaos.livebid.platform.model.PlatformRoom;
import com.chaos.livebid.platform.model.PlatformViewerEvent;
import com.chaos.livebid.platform.model.PlatformViewerEventType;
import com.chaos.livebid.remote.client.RoomInternalClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PlatformInboundDispatcher} 的单元测试（3-3 建立，阶段4 重写）。
 * <p>
 * 从"内存监听者列表"改为"Feign 调 room"后，验证点保持三条：
 * 模型 → api 消息的字段翻译正确送达；转发抛异常不冒泡（回调仍需 200）；null 事件忽略。
 */
class PlatformInboundDispatcherTest {

    private final PlatformViewerEvent enterEvent = new PlatformViewerEvent(
            PlatformViewerEventType.ENTER, new PlatformRoom("ROOM0001"), "viewer-1",
            null, null, 1_800_000_000_000L);

    @Test
    void translatesEventAndForwardsToRoomService() {
        RecordingRoomClient client = new RecordingRoomClient();
        PlatformInboundDispatcher dispatcher = new PlatformInboundDispatcher(client);

        dispatcher.receive(enterEvent);

        assertEquals(1, client.messages.size());
        PlatformViewerEventMessage message = client.messages.get(0);
        assertEquals(PlatformViewerEventMessage.TYPE_ENTER, message.type());
        assertEquals("ROOM0001", message.roomCode());
        assertEquals("viewer-1", message.viewerId());
        assertEquals("", message.viewerNickname(), "null 昵称在领域模型构造时已归一化为空串");
        assertEquals("", message.content());
        assertEquals(1_800_000_000_000L, message.occurredAtMillis());
    }

    @Test
    void failingRemoteCallDoesNotPropagate() {
        RoomInternalClient failing = new StubRoomClient() {
            @Override
            public void onViewerEvent(PlatformViewerEventMessage event) {
                throw new IllegalStateException("feign boom");
            }
        };
        PlatformInboundDispatcher dispatcher = new PlatformInboundDispatcher(failing);

        assertDoesNotThrow(() -> dispatcher.receive(enterEvent),
                "转发失败只记 WARN，回调仍应成功响应");
    }

    @Test
    void nullEventIsIgnored() {
        RecordingRoomClient client = new RecordingRoomClient();
        PlatformInboundDispatcher dispatcher = new PlatformInboundDispatcher(client);

        assertDoesNotThrow(() -> dispatcher.receive(null));
        assertTrue(client.messages.isEmpty(), "null 事件不应发起远程调用");
    }

    /** 只关心 onViewerEvent 的桩：其余内部接口方法被调用即抛错，防止误用 */
    private static class StubRoomClient implements RoomInternalClient {
        @Override
        public boolean exists(Long roomId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isLiving(Long roomId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RoomCodeResponse findRoomCode(Long roomId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateCurrentGoods(Long roomId, Long goodsId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int clearCurrentGoods(Long roomId, Long goodsId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void onViewerEvent(PlatformViewerEventMessage event) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class RecordingRoomClient extends StubRoomClient {
        private final List<PlatformViewerEventMessage> messages = new ArrayList<>();

        @Override
        public void onViewerEvent(PlatformViewerEventMessage event) {
            messages.add(event);
        }
    }
}
