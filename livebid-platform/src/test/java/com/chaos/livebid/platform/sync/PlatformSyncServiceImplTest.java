package com.chaos.livebid.platform.sync;

import com.chaos.livebid.api.PlatformBidResultCommand;
import com.chaos.livebid.api.RoomQueryApi;
import com.chaos.livebid.platform.acl.PlatformClockAligner;
import com.chaos.livebid.platform.adapter.simulated.SimulatedPlatformAdapter;
import com.chaos.livebid.platform.gateway.LivePlatformGateway;
import com.chaos.livebid.platform.model.PlatformBidResult;
import com.chaos.livebid.platform.model.PlatformLiveState;
import com.chaos.livebid.platform.model.PlatformProductRef;
import com.chaos.livebid.platform.model.PlatformRoom;
import com.chaos.livebid.platform.model.PlatformStreamInfo;
import com.chaos.livebid.platform.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PlatformSyncServiceImpl} 的单元测试（3-3 出站联动）。
 * <p>
 * 用真实 SimulatedPlatformAdapter + MutableClock + 同步 Executor（{@code Runnable::run}）验证
 * 开播/下播状态驱动、开拍绑定、落锤回传与解绑；再用桩网关验证重试 3 次与吞异常纪律。
 */
class PlatformSyncServiceImplTest {

    private static final long ROOM_ID = 7L;
    private static final String ROOM_CODE = "room-42";

    private final MutableClock clock = new MutableClock(1_800_000_000_000L);
    private final PlatformClockAligner aligner = new PlatformClockAligner(clock);
    private final SimulatedPlatformAdapter adapter = new SimulatedPlatformAdapter(aligner);
    private final PlatformRoom room = new PlatformRoom(ROOM_CODE);
    private final RoomQueryApi roomQueryApi = new RoomQueryApi() {
        @Override
        public boolean existsById(Long roomId) {
            return findRoomCodeById(roomId) != null;
        }

        @Override
        public boolean isLiving(Long roomId) {
            return findRoomCodeById(roomId) != null;
        }

        @Override
        public String findRoomCodeById(Long roomId) {
            return roomId != null && roomId == ROOM_ID ? ROOM_CODE : null;
        }
    };
    private final PlatformSyncServiceImpl sync =
            new PlatformSyncServiceImpl(adapter, adapter, roomQueryApi, Runnable::run);

    @Test
    void liveStartedAndStoppedDriveSimulatedAdapterState() {
        assertEquals(PlatformLiveState.OFFLINE, adapter.queryLiveState(room));

        sync.onRoomLiveStarted(ROOM_CODE);
        assertEquals(PlatformLiveState.LIVE, adapter.queryLiveState(room));

        sync.onRoomLiveStopped(ROOM_CODE);
        assertEquals(PlatformLiveState.OFFLINE, adapter.queryLiveState(room));
    }

    @Test
    void auctionStartedBindsProductOnSimulatedPlatform() {
        sync.onGoodsAuctionStarted(ROOM_ID, 1001L);
        assertTrue(adapter.boundGoodsIds(room).contains(1001L), "开拍同步后模拟平台应已绑定该商品");
    }

    @Test
    void auctionSettledReportsResultAndUnbindsProduct() {
        sync.onGoodsAuctionStarted(ROOM_ID, 1001L);
        long settledAt = clock.millis();
        sync.onGoodsAuctionSettled(new PlatformBidResultCommand(
                ROOM_ID, 1001L, true, 9L, new BigDecimal("120.50"), 4, settledAt));

        PlatformBidResult reported = adapter.reportedResult(1001L);
        assertNotNull(reported);
        assertEquals("sim-product-" + ROOM_CODE + "-1001", reported.product().externalProductId());
        assertTrue(reported.sold());
        assertEquals(9L, reported.winnerUserId());
        assertEquals(0, reported.finalPrice().compareTo(new BigDecimal("120.50")));
        assertEquals(4, reported.bidCount());
        assertEquals(settledAt, reported.settledAtMillis());
        assertEquals(clock.millis(), adapter.reportedAtMillis(1001L), "接收时刻取自统一时钟");
        assertFalse(adapter.boundGoodsIds(room).contains(1001L), "落锤回传后应解绑商品");
    }

    @Test
    void unsoldResultCarriesZeroWinnerAndUnbinds() {
        sync.onGoodsAuctionStarted(ROOM_ID, 1002L);
        sync.onGoodsAuctionSettled(new PlatformBidResultCommand(
                ROOM_ID, 1002L, false, 0L, new BigDecimal("90.00"), 0, clock.millis()));

        PlatformBidResult reported = adapter.reportedResult(1002L);
        assertNotNull(reported);
        assertFalse(reported.sold());
        assertEquals(0L, reported.winnerUserId());
        assertEquals(0, reported.bidCount());
        assertFalse(adapter.boundGoodsIds(room).contains(1002L));
    }

    @Test
    void settledWithoutStartStillBindsForReport() {
        // 开拍同步丢失（或失败）时，落锤里的幂等 bind 兜底取 ref，保证结果能带回真正的商品引用
        sync.onGoodsAuctionSettled(new PlatformBidResultCommand(
                ROOM_ID, 2002L, false, 0L, new BigDecimal("50.00"), 0, clock.millis()));
        assertNotNull(adapter.reportedResult(2002L));
        assertFalse(adapter.boundGoodsIds(room).contains(2002L), "回传完成后不应遗留绑定");
    }

    @Test
    void unknownRoomIsSkippedSilently() {
        assertDoesNotThrow(() -> sync.onGoodsAuctionStarted(999L, 1001L));
        assertDoesNotThrow(() -> sync.onGoodsAuctionSettled(new PlatformBidResultCommand(
                999L, 1001L, false, 0L, new BigDecimal("10.00"), 0, clock.millis())));
        assertTrue(adapter.boundGoodsIds(room).isEmpty());
        assertNull(adapter.reportedResult(1001L));
    }

    @Test
    void failingGatewayIsRetriedThreeTimesAndSwallowed() {
        CountingFailures failures = new CountingFailures(Integer.MAX_VALUE);
        PlatformSyncServiceImpl failingSync = new PlatformSyncServiceImpl(
                failures, null, roomQueryApi, Runnable::run);

        assertDoesNotThrow(() -> failingSync.onGoodsAuctionStarted(ROOM_ID, 1001L));
        assertEquals(PlatformSyncServiceImpl.MAX_ATTEMPTS, failures.bindAttempts.get(),
                "持续失败时应尝试满 MAX_ATTEMPTS 次，且异常不得抛给调用方");
    }

    @Test
    void flakyGatewayRecoversOnRetry() {
        CountingFailures flaky = new CountingFailures(2);
        PlatformSyncServiceImpl flakySync = new PlatformSyncServiceImpl(
                flaky, null, roomQueryApi, Runnable::run);

        assertDoesNotThrow(() -> flakySync.onGoodsAuctionStarted(ROOM_ID, 1001L));
        assertEquals(3, flaky.bindAttempts.get(), "前两次失败、第三次成功");
        assertNotNull(flaky.lastBoundRef.get());
    }

    @Test
    void nullStateDriverSkipsRoomSyncWithoutTouchingState() {
        PlatformSyncServiceImpl gatewayOnlySync =
                new PlatformSyncServiceImpl(adapter, null, roomQueryApi, Runnable::run);

        assertDoesNotThrow(() -> gatewayOnlySync.onRoomLiveStarted(ROOM_CODE));
        assertEquals(PlatformLiveState.OFFLINE, adapter.queryLiveState(room),
                "没有状态驱动（真实平台）时开播同步应跳过，不得误改状态");
    }

    @Test
    void rejectedExecutionIsSwallowed() {
        Executor rejecting = runnable -> {
            throw new RejectedExecutionException("executor shutdown");
        };
        PlatformSyncServiceImpl rejectedSync =
                new PlatformSyncServiceImpl(adapter, adapter, roomQueryApi, rejecting);

        assertDoesNotThrow(() -> rejectedSync.onRoomLiveStarted(ROOM_CODE));
        assertDoesNotThrow(() -> rejectedSync.onGoodsAuctionSettled(new PlatformBidResultCommand(
                ROOM_ID, 1001L, false, 0L, new BigDecimal("10.00"), 0, clock.millis())));
    }

    @Test
    void nullCommandIsIgnored() {
        assertDoesNotThrow(() -> sync.onGoodsAuctionSettled(null));
    }

    @Test
    void nullArgumentsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new PlatformSyncServiceImpl(null, adapter, roomQueryApi, Runnable::run));
        assertThrows(IllegalArgumentException.class,
                () -> new PlatformSyncServiceImpl(adapter, adapter, null, Runnable::run));
        assertThrows(IllegalArgumentException.class,
                () -> new PlatformSyncServiceImpl(adapter, adapter, roomQueryApi, null));
    }

    /** 可配置前 N 次失败、之后成功的网关桩：统计绑定尝试次数并记录最后一次返回的 ref */
    private static final class CountingFailures implements LivePlatformGateway {
        private final int failuresBeforeSuccess;
        final AtomicInteger bindAttempts = new AtomicInteger();
        final AtomicReference<PlatformProductRef> lastBoundRef = new AtomicReference<>();

        private CountingFailures(int failuresBeforeSuccess) {
            this.failuresBeforeSuccess = failuresBeforeSuccess;
        }

        @Override
        public PlatformProductRef bindProduct(PlatformRoom room, long goodsId) {
            int attempt = bindAttempts.incrementAndGet();
            if (attempt <= failuresBeforeSuccess) {
                throw new IllegalStateException("模拟平台抖动 attempt=" + attempt);
            }
            PlatformProductRef ref = new PlatformProductRef("flaky-" + goodsId);
            lastBoundRef.set(ref);
            return ref;
        }

        @Override
        public PlatformLiveState queryLiveState(PlatformRoom room) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PlatformStreamInfo getStreamInfo(PlatformRoom room) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void unbindProduct(PlatformRoom room, PlatformProductRef productRef) {
        }

        @Override
        public void reportBidResult(PlatformBidResult result) {
        }
    }
}
