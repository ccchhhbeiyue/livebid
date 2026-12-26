package com.chaos.livebid.platform.model;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 领域模型紧凑构造器的校验测试（3-2）。
 * <p>
 * 领域记录是防腐层的对外语言：非法值（空 ID、负价格、成交却无买受人）应该在构造那一刻就失败，
 * 而不是流到适配器或上层业务才变成莫名其妙的空指针 / 脏数据。
 */
class PlatformModelTest {

    private static final PlatformRoom ROOM = new PlatformRoom("room-1");
    private static final PlatformProductRef PRODUCT = new PlatformProductRef("prod-1");
    private static final long NOW = 1_800_000_000_000L;

    @Test
    void roomRejectsBlankExternalRoomId() {
        assertThrows(IllegalArgumentException.class, () -> new PlatformRoom(null));
        assertThrows(IllegalArgumentException.class, () -> new PlatformRoom("   "));
    }

    @Test
    void streamInfoRejectsBlankUrls() {
        assertThrows(IllegalArgumentException.class, () -> new PlatformStreamInfo(null, "http://pull"));
        assertThrows(IllegalArgumentException.class, () -> new PlatformStreamInfo("http://push", " "));
    }

    @Test
    void productRefRejectsBlankExternalProductId() {
        assertThrows(IllegalArgumentException.class, () -> new PlatformProductRef(null));
        assertThrows(IllegalArgumentException.class, () -> new PlatformProductRef(""));
    }

    @Test
    void viewerEventNormalizesMissingNicknameAndContentToEmptyString() {
        PlatformViewerEvent event = new PlatformViewerEvent(
                PlatformViewerEventType.LIKE, ROOM, "viewer-9", null, null, NOW);

        assertEquals("", event.viewerNickname());
        assertEquals("", event.content());
        assertEquals(NOW, event.occurredAtMillis());
    }

    @Test
    void viewerEventRejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class, () -> new PlatformViewerEvent(
                null, ROOM, "viewer-1", "nick", "", NOW));
        assertThrows(IllegalArgumentException.class, () -> new PlatformViewerEvent(
                PlatformViewerEventType.COMMENT, null, "viewer-1", "nick", "hi", NOW));
        assertThrows(IllegalArgumentException.class, () -> new PlatformViewerEvent(
                PlatformViewerEventType.COMMENT, ROOM, " ", "nick", "hi", NOW));
        assertThrows(IllegalArgumentException.class, () -> new PlatformViewerEvent(
                PlatformViewerEventType.COMMENT, ROOM, "viewer-1", "nick", "hi", 0L));
    }

    @Test
    void bidResultAcceptsSoldWithWinner() {
        PlatformBidResult result = new PlatformBidResult(ROOM, PRODUCT, 100L, true, 7L,
                new BigDecimal("120.50"), 3, NOW);
        assertEquals(120.50, result.finalPrice().doubleValue());
    }

    @Test
    void bidResultAcceptsUnsoldWithZeroWinner() {
        PlatformBidResult result = new PlatformBidResult(ROOM, PRODUCT, 100L, false, 0L,
                new BigDecimal("99.00"), 0, NOW);
        assertEquals(false, result.sold());
    }

    @Test
    void bidResultRejectsContradictorySoldAndWinnerCombinations() {
        assertThrows(IllegalArgumentException.class, () -> new PlatformBidResult(
                ROOM, PRODUCT, 100L, true, 0L, new BigDecimal("120.00"), 1, NOW),
                "成交必须带买受人");
        assertThrows(IllegalArgumentException.class, () -> new PlatformBidResult(
                ROOM, PRODUCT, 100L, false, 7L, new BigDecimal("120.00"), 1, NOW),
                "流拍的 winnerUserId 必须为 0");
    }

    @Test
    void bidResultRejectsNegativePriceAndCounts() {
        assertThrows(IllegalArgumentException.class, () -> new PlatformBidResult(
                ROOM, PRODUCT, 100L, false, 0L, new BigDecimal("-0.01"), 0, NOW));
        assertThrows(IllegalArgumentException.class, () -> new PlatformBidResult(
                ROOM, PRODUCT, 100L, false, 0L, new BigDecimal("9.00"), -1, NOW));
        assertThrows(IllegalArgumentException.class, () -> new PlatformBidResult(
                ROOM, PRODUCT, 0L, false, 0L, new BigDecimal("9.00"), 0, NOW));
        assertThrows(IllegalArgumentException.class, () -> new PlatformBidResult(
                ROOM, PRODUCT, 100L, false, 0L, new BigDecimal("9.00"), 0, 0L));
    }
}
