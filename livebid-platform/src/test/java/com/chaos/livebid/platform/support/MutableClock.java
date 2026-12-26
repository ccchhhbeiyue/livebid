package com.chaos.livebid.platform.support;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

/**
 * 可手动拨动的测试时钟（3-1 引入可注入 Clock 的测试用法，与 OrderIdGeneratorTest 的 MutableClock 同款）。
 * <p>
 * 平台适配器的骨架单测要验证"本地接收时刻取自统一时钟"与"平台时间戳换算只记录偏差"，
 * 不需要也不应该 sleep 或改系统时间。
 */
public final class MutableClock extends Clock {

    private long millis;

    public MutableClock(long millis) {
        this.millis = millis;
    }

    public void set(long millis) {
        this.millis = millis;
    }

    public void advance(long deltaMillis) {
        this.millis += deltaMillis;
    }

    @Override
    public ZoneId getZone() {
        return ZoneId.of("Asia/Shanghai");
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(millis);
    }

    @Override
    public long millis() {
        return millis;
    }
}
