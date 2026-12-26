package com.chaos.livebid.platform.adapter.simulated;

import com.chaos.livebid.platform.acl.PlatformClockAligner;
import com.chaos.livebid.platform.model.PlatformBidResult;
import com.chaos.livebid.platform.model.PlatformLiveState;
import com.chaos.livebid.platform.model.PlatformProductRef;
import com.chaos.livebid.platform.model.PlatformRoom;
import com.chaos.livebid.platform.model.PlatformStreamInfo;
import com.chaos.livebid.platform.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SimulatedPlatformAdapter} 的单元测试（3-2 骨架约定 + 3-3 状态驱动）。
 * <p>
 * 覆盖端口的语义约定（幂等绑定 / 幂等解绑 / 结果回传记录与本地时钟接收时刻），
 * 以及 3-3 新增的状态表驱动（默认 OFFLINE、markLive / markOffline、boundGoodsIds 快照）。
 */
class SimulatedPlatformAdapterTest {

    private final MutableClock clock = new MutableClock(1_800_000_000_000L);
    private final PlatformClockAligner aligner = new PlatformClockAligner(clock);
    private final SimulatedPlatformAdapter adapter = new SimulatedPlatformAdapter(aligner);
    private final PlatformRoom room = new PlatformRoom("room-42");

    @Test
    void defaultLiveStateIsOffline() {
        assertEquals(PlatformLiveState.OFFLINE, adapter.queryLiveState(room));
        assertEquals(PlatformLiveState.OFFLINE, adapter.queryLiveState(new PlatformRoom("never-seen")),
                "从未开播过的房间默认 OFFLINE");
    }

    @Test
    void markLiveAndMarkOfflineDriveLiveState() {
        adapter.markLive(room);
        assertEquals(PlatformLiveState.LIVE, adapter.queryLiveState(room));
        assertEquals(PlatformLiveState.OFFLINE, adapter.queryLiveState(new PlatformRoom("other")),
                "状态按房间隔离，一个房间开播不影响别的房间");

        adapter.markOffline(room);
        assertEquals(PlatformLiveState.OFFLINE, adapter.queryLiveState(room));
    }

    @Test
    void boundGoodsIdsReflectsBindAndUnbind() {
        assertTrue(adapter.boundGoodsIds(room).isEmpty(), "未绑定任何商品时为空集");
        PlatformProductRef first = adapter.bindProduct(room, 4001L);
        adapter.bindProduct(room, 4002L);
        assertEquals(Set.of(4001L, 4002L), adapter.boundGoodsIds(room), "绑定后能看到商品 ID 快照");

        adapter.unbindProduct(room, first);
        assertEquals(Set.of(4002L), adapter.boundGoodsIds(room), "解绑一个后只剩另一个");
    }

    @Test
    void streamInfoIsDerivedFromRoomAndHasBothUrls() {
        PlatformStreamInfo info = adapter.getStreamInfo(room);

        assertTrue(info.pushUrl().contains("/room-42/push"), "推流地址应带房间号: " + info.pushUrl());
        assertTrue(info.pullUrl().contains("/room-42/play"), "拉流地址应带房间号: " + info.pullUrl());
        assertNotEquals(info.pushUrl(), info.pullUrl(), "推流与拉流地址不应相同");
    }

    @Test
    void bindProductIsDeterministicAndIdempotent() {
        PlatformProductRef first = adapter.bindProduct(room, 1001L);
        PlatformProductRef second = adapter.bindProduct(room, 1001L);
        PlatformProductRef otherGoods = adapter.bindProduct(room, 1002L);

        assertEquals(first, second, "同房间同 goodsId 重复绑定必须返回同一个引用");
        assertEquals("sim-product-room-42-1001", first.externalProductId());
        assertNotEquals(first, otherGoods);

        PlatformProductRef otherRoom = adapter.bindProduct(new PlatformRoom("room-43"), 1001L);
        assertNotEquals(first, otherRoom, "不同房间的同名 goodsId 必须是不同引用");
    }

    @Test
    void bindProductRejectsNonPositiveGoodsId() {
        assertThrows(IllegalArgumentException.class, () -> adapter.bindProduct(room, 0L));
        assertThrows(IllegalArgumentException.class, () -> adapter.bindProduct(room, -5L));
    }

    @Test
    void unbindProductIsIdempotent() {
        PlatformProductRef ref = adapter.bindProduct(room, 2001L);
        assertDoesNotThrow(() -> adapter.unbindProduct(room, ref));
        assertDoesNotThrow(() -> adapter.unbindProduct(room, ref), "重复解绑不应抛错");
        assertDoesNotThrow(() -> adapter.unbindProduct(new PlatformRoom("never-bound"), ref),
                "从未绑定的房间解绑也不应抛错");
    }

    @Test
    void reportBidResultStoresResultWithLocalClockReceiptTime() {
        PlatformProductRef ref = adapter.bindProduct(room, 3001L);
        PlatformBidResult result = new PlatformBidResult(room, ref, 3001L, true, 77L,
                new BigDecimal("120.50"), 3, clock.millis());

        adapter.reportBidResult(result);

        assertEquals(result, adapter.reportedResult(3001L));
        assertEquals(clock.millis(), adapter.reportedAtMillis(3001L),
                "接收时刻必须取自注入的统一时钟");
    }

    @Test
    void reportBidResultKeepsLatestResultAndReceiptTime() {
        PlatformProductRef ref = adapter.bindProduct(room, 3002L);
        PlatformBidResult unsold = new PlatformBidResult(room, ref, 3002L, false, 0L,
                new BigDecimal("99.00"), 0, clock.millis());
        adapter.reportBidResult(unsold);
        assertEquals(unsold, adapter.reportedResult(3002L));

        clock.advance(1_500L);
        PlatformBidResult sold = new PlatformBidResult(room, ref, 3002L, true, 8L,
                new BigDecimal("150.00"), 5, clock.millis());
        adapter.reportBidResult(sold);

        assertEquals(sold, adapter.reportedResult(3002L), "同一拍品后到的结果覆盖先到的");
        assertEquals(1_800_000_001_500L, adapter.reportedAtMillis(3002L));
    }

    @Test
    void unknownGoodsHasNoReportedResult() {
        assertNull(adapter.reportedResult(9999L));
        assertEquals(0L, adapter.reportedAtMillis(9999L));
    }

    @Test
    void rejectsNullClockAligner() {
        assertThrows(IllegalArgumentException.class, () -> new SimulatedPlatformAdapter(null));
    }
}
