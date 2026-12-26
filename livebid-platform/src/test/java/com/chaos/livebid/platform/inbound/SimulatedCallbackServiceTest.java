package com.chaos.livebid.platform.inbound;

import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.platform.acl.PlatformClockAligner;
import com.chaos.livebid.platform.adapter.simulated.SimulatedCallbackSigner;
import com.chaos.livebid.platform.api.PlatformResultCode;
import com.chaos.livebid.platform.config.PlatformProperties;
import com.chaos.livebid.platform.gateway.LivePlatformInbound;
import com.chaos.livebid.platform.model.PlatformViewerEvent;
import com.chaos.livebid.platform.model.PlatformViewerEventType;
import com.chaos.livebid.platform.support.MutableClock;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link SimulatedCallbackService} 的单元测试（3-3 入站校验链）。
 * <p>
 * 用内存 GuardStore + 记录型 LivePlatformInbound + MutableClock 直接 new 服务，
 * 不启动 Spring 也不连 Redis：覆盖验签 / 时间窗 / 防重放 / 幂等 / 字段校验 / 时间戳翻译全部分支。
 */
class SimulatedCallbackServiceTest {

    private static final String SECRET = "test-callback-secret";
    private static final long BASE_MILLIS = 1_800_000_000_000L;

    private final MutableClock clock = new MutableClock(BASE_MILLIS);
    private final PlatformClockAligner aligner = new PlatformClockAligner(clock);
    private final InMemoryGuardStore guardStore = new InMemoryGuardStore();
    private final RecordingInbound inbound = new RecordingInbound();
    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final PlatformProperties properties = new PlatformProperties(
            PlatformProperties.Provider.SIMULATED, null,
            new PlatformProperties.Simulated(SECRET));
    private final SimulatedCallbackService service =
            new SimulatedCallbackService(properties, aligner, guardStore, jsonMapper, inbound);

    // ===== 正常链路 =====

    @Test
    void validCallbackIsTranslatedAndDispatched() {
        long platformOccurredAt = clock.millis() + 2_000L; // 平台钟快 2 秒
        send(clock.millis(), "nonce-1", body("evt-1", "ENTER", "ROOM0001", "viewer-1", platformOccurredAt));

        assertEquals(1, inbound.events.size());
        PlatformViewerEvent event = inbound.events.get(0);
        assertEquals(PlatformViewerEventType.ENTER, event.type());
        assertEquals("ROOM0001", event.room().externalRoomId());
        assertEquals("viewer-1", event.viewerId());
        assertEquals("观众A", event.viewerNickname());
        assertEquals("", event.content());
        assertEquals(clock.millis(), event.occurredAtMillis(),
                "事件时刻必须取本地统一时钟，而不是平台时间戳");
        assertEquals(2_000L, aligner.lastSkewMillis(), "平台时间戳与本地时刻的偏差应被对齐器记录");
    }

    @Test
    void eventTypeIsCaseInsensitive() {
        send(clock.millis(), "nonce-c", body("evt-c", "enter", "ROOM0001", "viewer-1", clock.millis()));
        assertEquals(PlatformViewerEventType.ENTER, inbound.events.get(0).type());
    }

    // ===== 401：头缺失 / 时间窗 / 验签 =====

    @Test
    void missingOrMalformedHeadersAreUnauthorized() {
        long ts = clock.millis();
        String rawBody = body("evt-h", "ENTER", "ROOM0001", "viewer-1", ts);
        String sig = SimulatedCallbackSigner.sign(SECRET, Long.toString(ts), "nonce-h", rawBody);

        assertUnauthorized(() -> service.handle(null, "nonce-h", sig, rawBody));
        assertUnauthorized(() -> service.handle(Long.toString(ts), "  ", sig, rawBody));
        assertUnauthorized(() -> service.handle(Long.toString(ts), "nonce-h", null, rawBody));
        assertUnauthorized(() -> service.handle("not-a-number", "nonce-h", sig, rawBody));
    }

    @Test
    void timestampOutsideWindowIsUnauthorized() {
        long tooOld = clock.millis() - SimulatedCallbackService.TIMESTAMP_WINDOW_MILLIS - 1;
        assertUnauthorized(() -> send(tooOld, "nonce-old",
                body("evt-old", "ENTER", "ROOM0001", "viewer-1", clock.millis())));

        long tooFuture = clock.millis() + SimulatedCallbackService.TIMESTAMP_WINDOW_MILLIS + 1;
        assertUnauthorized(() -> send(tooFuture, "nonce-future",
                body("evt-future", "ENTER", "ROOM0001", "viewer-1", clock.millis())));

        assertEquals(0, inbound.events.size());
    }

    @Test
    void timestampExactlyOnWindowBoundaryIsAccepted() {
        long boundary = clock.millis() - SimulatedCallbackService.TIMESTAMP_WINDOW_MILLIS;
        send(boundary, "nonce-edge", body("evt-edge", "LIKE", "ROOM0001", "viewer-1", clock.millis()));
        assertEquals(1, inbound.events.size(), "恰好等于窗口边界属于窗口内");
    }

    @Test
    void tamperedBodyFailsVerification() {
        long ts = clock.millis();
        String original = body("evt-t", "ENTER", "ROOM0001", "viewer-1", ts);
        String sig = SimulatedCallbackSigner.sign(SECRET, Long.toString(ts), "nonce-t", original);
        assertUnauthorized(() -> service.handle(Long.toString(ts), "nonce-t", sig, original + " "));
        assertEquals(0, inbound.events.size());
    }

    @Test
    void wrongSecretFailsVerification() {
        long ts = clock.millis();
        String rawBody = body("evt-w", "ENTER", "ROOM0001", "viewer-1", ts);
        String sig = SimulatedCallbackSigner.sign("wrong-secret", Long.toString(ts), "nonce-w", rawBody);
        assertUnauthorized(() -> service.handle(Long.toString(ts), "nonce-w", sig, rawBody));
    }

    // ===== 409：nonce 防重放 =====

    @Test
    void replayedNonceIsRejected() {
        long ts = clock.millis();
        String rawBody = body("evt-r", "ENTER", "ROOM0001", "viewer-1", ts);
        send(ts, "nonce-dup", rawBody);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> send(ts, "nonce-dup", rawBody));
        assertEquals(PlatformResultCode.PLATFORM_CALLBACK_REPLAYED, ex.getResultCode());
        assertEquals(1, inbound.events.size(), "重放请求不得触发二次分发");
    }

    // ===== 幂等：eventId =====

    @Test
    void duplicateEventIdWithNewNonceIsIdempotentSuccess() {
        long ts = clock.millis();
        String rawBody = body("evt-same", "ENTER", "ROOM0001", "viewer-1", ts);
        send(ts, "nonce-a", rawBody);

        clock.advance(1_000L);
        send(clock.millis(), "nonce-b", rawBody);

        assertEquals(1, inbound.events.size(), "同一 eventId 换新 nonce 重投：返回成功但不重复分发");
    }

    @Test
    void guardKeysCarryPrefixAndExpectedTtl() {
        long ts = clock.millis();
        send(ts, "nonce-k", body("evt-k", "LIKE", "ROOM0001", "viewer-1", ts));

        assertEquals(SimulatedCallbackService.NONCE_TTL,
                guardStore.ttlOf(SimulatedCallbackService.NONCE_KEY_PREFIX + "nonce-k"));
        assertEquals(SimulatedCallbackService.EVENT_TTL,
                guardStore.ttlOf(SimulatedCallbackService.EVENT_KEY_PREFIX + "evt-k"));
    }

    // ===== 400：载荷解析与字段校验（且不消耗 nonce / eventId） =====

    @Test
    void malformedJsonIsBadRequestAndDoesNotOccupyNonce() {
        long ts = clock.millis();
        String bad = "{not-json";
        String sig = SimulatedCallbackSigner.sign(SECRET, Long.toString(ts), "nonce-bad", bad);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.handle(Long.toString(ts), "nonce-bad", sig, bad));
        assertEquals(CommonResultCode.BAD_REQUEST, ex.getResultCode());

        // 格式错误不消耗 nonce：同 nonce 修正报文后仍可成功
        send(ts, "nonce-bad", body("evt-fixed", "ENTER", "ROOM0001", "viewer-1", ts));
        assertEquals(1, inbound.events.size());
    }

    @Test
    void invalidPayloadFieldsAreBadRequest() {
        long ts = clock.millis();
        assertBadRequest("nonce-f1", body("evt-f1", "DANCE", "ROOM0001", "viewer-1", ts));
        assertBadRequest("nonce-f2", body("evt-f2", "ENTER", " ", "viewer-1", ts));
        assertBadRequest("nonce-f3", body("evt-f3", "ENTER", "ROOM0001", " ", ts));
        assertBadRequest("nonce-f4", body("evt-f4", "ENTER", "ROOM0001", "viewer-1", 0L));
        assertBadRequest("nonce-f5", body("", "ENTER", "ROOM0001", "viewer-1", ts));
        assertEquals(0, inbound.events.size());
    }

    // ===== 非模拟平台时端点关闭 =====

    @Test
    void nonSimulatedProviderRejectsCallback() {
        PlatformProperties douyinProps = new PlatformProperties(PlatformProperties.Provider.DOUYIN,
                new PlatformProperties.DouyinCredentials("app-id", "app-secret"), null);
        SimulatedCallbackService douyinService =
                new SimulatedCallbackService(douyinProps, aligner, guardStore, jsonMapper, inbound);

        long ts = clock.millis();
        String rawBody = body("evt-d", "ENTER", "ROOM0001", "viewer-1", ts);
        String sig = SimulatedCallbackSigner.sign(SECRET, Long.toString(ts), "nonce-d", rawBody);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> douyinService.handle(Long.toString(ts), "nonce-d", sig, rawBody));
        assertEquals(PlatformResultCode.PLATFORM_OPERATION_REJECTED, ex.getResultCode());
    }

    // ===== 辅助 =====

    private String body(String eventId, String type, String roomCode, String viewerId, long occurredAtMillis) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"roomCode\":\"" + roomCode
                + "\",\"viewerId\":\"" + viewerId + "\",\"viewerNickname\":\"观众A\",\"content\":\"\","
                + "\"occurredAtMillis\":" + occurredAtMillis + "}";
    }

    private void send(long timestampMillis, String nonce, String rawBody) {
        String ts = Long.toString(timestampMillis);
        String signature = SimulatedCallbackSigner.sign(SECRET, ts, nonce, rawBody);
        service.handle(ts, nonce, signature, rawBody);
    }

    private void assertUnauthorized(org.junit.jupiter.api.function.Executable action) {
        BusinessException ex = assertThrows(BusinessException.class, action);
        assertEquals(PlatformResultCode.PLATFORM_CALLBACK_UNAUTHORIZED, ex.getResultCode());
    }

    private void assertBadRequest(String nonce, String rawBody) {
        long ts = clock.millis();
        String tsText = Long.toString(ts);
        String sig = SimulatedCallbackSigner.sign(SECRET, tsText, nonce, rawBody);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.handle(tsText, nonce, sig, rawBody));
        assertEquals(CommonResultCode.BAD_REQUEST, ex.getResultCode());
    }

    /** 内存占位存储：只记 key 首次占用与 TTL，语义与 Redis SETNX 一致 */
    private static final class InMemoryGuardStore implements PlatformCallbackGuardStore {
        private final Set<String> occupied = new HashSet<>();
        private final Map<String, Duration> ttls = new HashMap<>();

        @Override
        public boolean tryOccupy(String key, Duration ttl) {
            ttls.put(key, ttl);
            return occupied.add(key);
        }

        Duration ttlOf(String key) {
            return ttls.get(key);
        }
    }

    /** 记录型入站端口桩：只收集被分发的事件 */
    private static final class RecordingInbound implements LivePlatformInbound {
        private final List<PlatformViewerEvent> events = new ArrayList<>();

        @Override
        public void receive(PlatformViewerEvent event) {
            events.add(event);
        }
    }
}
