package com.chaos.livebid.platform.acl;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 平台时钟与本地统一时钟的对齐器（3-2；3-1 Clock 在防腐层的落地）。
 * <p>
 * 【为什么平台时间戳不能直接进领域】
 * 平台回包 / 回调带的是平台自己的时钟毫秒值，与本地 Clock 之间存在未知偏差
 * （两家 NTP 源不同、平台侧排队延迟、回调重投）。若原样塞进领域模型，
 * 领域里就多出第二个时间源 —— 3-1 收敛 Clock 的成果当场作废，
 * 事件排序、倒计时、幂等窗口都会开始"看情况偏几秒"。
 * <p>
 * 【做法】
 * 所有外部时间戳都止步于适配器边界，统一经过 {@link #translate(long)}：
 * 领域时间取本地 Clock 的时刻（返回值）；平台时间戳与本地时刻之差
 * （platform − local，正数表示平台钟快）只作为偏差观测记录，供排查 / 监控，
 * 不进入领域模型、不参与业务判定。
 * <p>
 * 【线程安全】最近偏差用 {@link AtomicLong} 保存，读多写少；对齐器无业务状态，
 * 单例 Bean 被所有适配器共享（偏差观测也汇总在同一处）。
 */
public final class PlatformClockAligner {

    private final Clock clock;

    /** 最近一次对齐观测到的偏差（平台 − 本地，毫秒）；从未观测过为 0 */
    private final AtomicLong lastSkewMillis = new AtomicLong(0);

    public PlatformClockAligner(Clock clock) {
        if (clock == null) {
            throw new IllegalArgumentException("clock 不能为空（应注入 3-1 统一时钟 Bean）");
        }
        this.clock = clock;
    }

    /**
     * 把平台侧时间戳换算成本地时钟时刻并记录偏差。
     * <p>
     * 平台载荷未带时间戳（或带了非正数）时传 0：不更新偏差记录，仍返回本地当前时刻 ——
     * 把"没有平台时间可用"当成 0 去算偏差（1970 年）会把观测值污染成垃圾。
     * <p>
     * 返回值刻意取本地当前时刻而非 platformTime − skew：两者在偏差定义下数值相等，
     * 但前者语义明确（领域时间一律来自本地 Clock），也不受"平台时间戳是否真的对应本次处理"的影响。
     *
     * @param platformTimeMillis 平台时钟的 epoch 毫秒；<= 0 表示平台未提供
     * @return 本地统一时钟的当前时刻（epoch 毫秒），领域模型只使用这个值
     */
    public long translate(long platformTimeMillis) {
        long localNow = clock.millis();
        if (platformTimeMillis > 0) {
            lastSkewMillis.set(platformTimeMillis - localNow);
        }
        return localNow;
    }

    /** 本地统一时钟当前时刻（无需与平台对齐的场景，如本地生成事件时间） */
    public long nowMillis() {
        return clock.millis();
    }

    /** 最近一次观测到的平台时钟偏差（平台 − 本地，毫秒）；正数 = 平台钟快 */
    public long lastSkewMillis() {
        return lastSkewMillis.get();
    }
}
