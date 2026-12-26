package com.chaos.livebid.order.id;

import java.time.Clock;

/**
 * 订单号生成器：雪花（Snowflake）算法的单机实现（1-7/a）。
 * <p>
 * 【为什么订单号不用数据库自增】
 * 三个理由，按重要性排序：
 * 1. 业务 ID 必须在<b>写库之前</b>就确定 —— 建单成功页要立刻展示订单号，
 *    支付、关单、对账都以订单号关联；自增 ID 要 insert 完才能拿到，多一次往返。
 * 2. 阶段 4 分库后，多个订单库各自自增必然撞号。
 * 3. 自增号连续可推测，泄漏业务量 —— 竞品下单两次就能算出你一天多少单。
 * <p>
 * 【位布局：41 位毫秒时间戳 + 10 位机器位 + 12 位序列号 = 63 位】
 * <pre>
 *   0 | 41 位毫秒时间戳（相对自定义纪元） | 10 位 workerId | 12 位序列号
 * </pre>
 * 高位是时间戳，所以生成的 ID 按时间近似有序 —— 聚集索引插入时页分裂少，
 * 同时支持每毫秒 4096 个 ID、1024 个实例。最高位恒 0，结果是正数，
 * 与 MySQL 的 BIGINT UNSIGNED 列（order_id）范围天然兼容。
 * <p>
 * 【为什么自定义纪元是 2026-01-01T00:00:00Z】
 * 41 位时间戳的容量 ≈ 2^41 毫秒 ≈ 69.7 年。若从 1970 纪元起算，
 * 2039 年就会耗尽 —— 一个"上线十五年后某天凌晨订单号突然全部为负"的定时炸弹。
 * 从项目纪元起算把可用年限推到 2095 年左右，且生成的值更小、日志里更短。
 * 纪元是<b>协议常量</b>：一旦有订单号落入数据库就不能再改，
 * 否则旧 ID 与新 ID 的时间轴无法互相对照（修改等于让历史订单"穿越"）。
 * <p>
 * 【为什么 synchronized 而不是 CAS 自旋】
 * 生成频率的参照物是落锤：一枚拍品落锤才建一单，洪峰期每秒几十单顶天，
 * 与出价（每秒上千次）差三个量级。锁竞争在这个量级可以忽略，
 * 而 CAS 版本要处理序列号回绕的 ABA 与边界，复杂度换不到任何东西。
 * 将来若有真实数据证明这里是瓶颈，再换 LockFree 实现，接口不变。
 * <p>
 * 【时钟回拨：小幅等待、大幅拒绝】
 * 雪花 ID 的唯一性依赖"时间戳单调不减"。服务器 NTP 校时可能把时钟往回拨：
 * <ul>
 *   <li>回拨在 {@link #CLOCK_BACKWARD_TOLERANCE_MILLIS} 以内 → 自旋等到追平。</li>
 *   <li>回拨超过容差 → 抛 {@link IllegalStateException}：
 *       宁可这一次建单失败（落锤重试会再来），也<b>绝不</b>生成与已发订单号
 *       可能重复的主键 —— 订单号是主键，重复不是"数据不好看"，是资损。</li>
 * </ul>
 * 容差选 5ms：小于一次正常 NTP 微调，大于一次业务处理抖动，足够覆盖常见情形。
 * <p>
 * 【为什么不标 @Component】
 * 与 auction 的配置类同一个纪律：Bean 的装配点显式写在 {@link com.chaos.livebid.order.config.OrderConfig}，
 * "这个生成器从哪来、用哪个 workerId、用哪个时钟"读一处即得。构造器只收 workerId 与 Clock，
 * 也让它可以在单元测试里直接 new —— 测试不需要启动 Spring 上下文。
 */
public final class OrderIdGenerator {

    /**
     * 自定义纪元：2026-01-01T00:00:00Z 的 epoch 毫秒。
     * 【协议常量，永不修改】理由见类注释。改它等于让历史订单号的时间轴整体错位。
     */
    private static final long EPOCH_MILLIS = 1_767_225_600_000L;

    /** 机器位宽：10 位 → 最多 1024 个实例（阶段 4 多实例时逐实例配置不同 workerId）。 */
    private static final int WORKER_ID_BITS = 10;

    /** 序列号位宽：12 位 → 同一毫秒内最多 4096 个 ID，超出则等待下一毫秒。 */
    private static final int SEQUENCE_BITS = 12;

    /** workerId 的合法上界（含）：1023。 */
    public static final long MAX_WORKER_ID = (1L << WORKER_ID_BITS) - 1;

    /** 序列号掩码：4095。按位与它等价于对 4096 取模，且回绕判断只需要看是否为 0。 */
    private static final long SEQUENCE_MASK = (1L << SEQUENCE_BITS) - 1;

    /** workerId 在 long 中的左移量：序列号占低 12 位，机器位紧邻其上。 */
    private static final int WORKER_ID_SHIFT = SEQUENCE_BITS;

    /** 时间戳在 long 中的左移量：低 22 位（12 序列 + 10 机器）让给后两者。 */
    private static final int TIMESTAMP_SHIFT = SEQUENCE_BITS + WORKER_ID_BITS;

    /** 时钟回拨容差：≤ 5ms 自旋等待，> 5ms 抛异常。理由见类注释。 */
    private static final long CLOCK_BACKWARD_TOLERANCE_MILLIS = 5L;

    private final long workerId;

    /** 统一时钟源（3-1）：与出价/落锤同一 Clock Bean，不直接调 System.currentTimeMillis()。 */
    private final Clock clock;

    /** 上一次生成 ID 用的毫秒时间戳。初值 -1 表示"一次都还没生成过"。 */
    private long lastMillis = -1L;

    /** 当前毫秒内已用到的序列号。 */
    private long sequence = 0L;

    /**
     * @param workerId 机器位，0~1023。单机开发用 0；多实例部署必须每个实例不同。
     *                 越界立刻抛异常：workerId 撞了等于两台机器共用同一段序列，
     *                 同毫秒必然生成相同 ID —— 这类错误必须死在值班人看得见的地方。
     * @param clock    统一时钟源（3-1 ClockConfig）。测试可注入固定/可拨动的 Clock
     *                 验证时钟回拨路径，不必改系统时钟。
     */
    public OrderIdGenerator(long workerId, Clock clock) {
        if (workerId < 0 || workerId > MAX_WORKER_ID) {
            throw new IllegalArgumentException(
                    "订单号 workerId 必须在 0~" + MAX_WORKER_ID + " 之间，当前 " + workerId);
        }
        if (clock == null) {
            throw new IllegalArgumentException("订单号生成器的时钟源 Clock 不能为空");
        }
        this.workerId = workerId;
        this.clock = clock;
    }

    /**
     * 生成下一个订单号。
     *
     * @return 全局唯一、按时间近似有序的正数 long
     * @throws IllegalStateException 系统时钟回拨超过容差（宁可失败也不撞号）
     */
    public synchronized long nextId() {
        long now = clock.millis();

        if (now < lastMillis) {
            long drift = lastMillis - now;
            if (drift > CLOCK_BACKWARD_TOLERANCE_MILLIS) {
                throw new IllegalStateException(
                        "系统时钟回拨 " + drift + "ms（超过容差 "
                                + CLOCK_BACKWARD_TOLERANCE_MILLIS + "ms），拒绝生成可能重复的订单号。"
                                + "请检查 NTP 校时；本次建单失败，落锤重试会再次尝试。");
            }
            // 小幅回拨：等到追平 lastMillis 再用同一毫秒的剩余序列生成。
            // 等价于把时钟"按住"最多 5ms，对业务零感知。
            now = spinUntil(lastMillis);
        }

        if (now == lastMillis) {
            sequence = (sequence + 1) & SEQUENCE_MASK;
            if (sequence == 0L) {
                // 本毫秒 4096 个序列耗尽：等到下一毫秒，序列自然归 0（等待后 now != lastMillis）。
                now = spinUntil(lastMillis + 1);
            }
        } else {
            // 进入新的一毫秒，序列从头开始。
            sequence = 0L;
        }

        lastMillis = now;
        return ((now - EPOCH_MILLIS) << TIMESTAMP_SHIFT)
                | (workerId << WORKER_ID_SHIFT)
                | sequence;
    }

    /**
     * 自旋等待到至少 targetMillis。
     * <p>
     * 用 {@code Thread.onSpinWait()} 而不是 Thread.sleep：等待窗口不超过 1ms
     * （小幅回拨或序列耗尽），sleep 的调度精度反而保证不了按时醒来；
     * onSpinWait 是给 CPU 的提示指令，等待期间不产生调度开销。
     *
     * @return 醒来时的时间戳（>= targetMillis）
     */
    private long spinUntil(long targetMillis) {
        long now = clock.millis();
        while (now < targetMillis) {
            Thread.onSpinWait();
            now = clock.millis();
        }
        return now;
    }

    /** 暴露 workerId 供日志/自测核对位布局。 */
    public long workerId() {
        return workerId;
    }
}
