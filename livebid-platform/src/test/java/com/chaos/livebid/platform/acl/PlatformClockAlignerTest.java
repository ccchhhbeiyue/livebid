package com.chaos.livebid.platform.acl;

import com.chaos.livebid.platform.support.MutableClock;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link PlatformClockAligner} 的单元测试（3-2）。
 * <p>
 * 用可拨动的 MutableClock 验证三件事：领域时间只取本地 Clock；偏差 = 平台 − 本地并记录；
 * 平台未带时间戳（0 或负数）时不污染偏差观测。
 */
class PlatformClockAlignerTest {

    @Test
    void translateReturnsLocalNowAndRecordsSkew() {
        MutableClock clock = new MutableClock(1_800_000_000_000L);
        PlatformClockAligner aligner = new PlatformClockAligner(clock);

        long translated = aligner.translate(1_800_000_005_000L);

        assertEquals(1_800_000_000_000L, translated, "领域时间必须取本地 Clock 的时刻");
        assertEquals(5_000L, aligner.lastSkewMillis(), "偏差 = 平台 − 本地；平台钟快 5 秒");
    }

    @Test
    void negativeSkewMeansPlatformBehind() {
        MutableClock clock = new MutableClock(1_800_000_000_000L);
        PlatformClockAligner aligner = new PlatformClockAligner(clock);

        aligner.translate(1_799_999_998_500L);

        assertEquals(-1_500L, aligner.lastSkewMillis(), "平台钟慢 1.5 秒记作负偏差");
    }

    @Test
    void missingPlatformTimestampDoesNotOverwriteSkew() {
        MutableClock clock = new MutableClock(1_800_000_000_000L);
        PlatformClockAligner aligner = new PlatformClockAligner(clock);
        aligner.translate(1_800_000_005_000L);
        assertEquals(5_000L, aligner.lastSkewMillis());

        clock.advance(1_000L);
        assertEquals(1_800_000_001_000L, aligner.translate(0), "没有平台时间仍返回本地当前时刻");
        assertEquals(5_000L, aligner.lastSkewMillis(), "平台未提供时间戳时不得污染偏差记录");

        assertEquals(1_800_000_001_000L, aligner.translate(-1));
        assertEquals(5_000L, aligner.lastSkewMillis());
    }

    @Test
    void nowMillisFollowsUnifiedClock() {
        MutableClock clock = new MutableClock(1_800_000_000_000L);
        PlatformClockAligner aligner = new PlatformClockAligner(clock);
        assertEquals(1_800_000_000_000L, aligner.nowMillis());
        clock.advance(250L);
        assertEquals(1_800_000_000_250L, aligner.nowMillis());
    }

    @Test
    void rejectsNullClock() {
        assertThrows(IllegalArgumentException.class, () -> new PlatformClockAligner(null));
    }
}
