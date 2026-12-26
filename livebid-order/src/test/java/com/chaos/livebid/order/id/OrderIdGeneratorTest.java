package com.chaos.livebid.order.id;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@link OrderIdGenerator} 的单元测试（1-7/a）。
 * <p>
 * 【为什么这些断言值得写、而时钟回拨当初不写】
 * 雪花算法出错的方式只有两类：
 * 1. <b>撞号</b>（并发下序列号/时间戳算错）—— 这是资损级错误，且可能十万次里只错一次，
 *    人工点测永远发现不了，必须用并发批量生成来压。这里 8 线程 × 2 万次。
 * 2. <b>不递增</b>（位运算写错，比如移位量混用）—— 用"严格递增"一条断言全部覆盖：
 *    任何一位错位都会立刻破坏单调性。
 * 1-7/a 时钟回拨路径没有测试：它依赖修改系统时钟或注入假时钟，前者不可接受，
 * 后者当时要为一个"几乎不会走到"的分支污染主类。3-1 把时钟源做成可注入的 Clock 后，
 * 回拨用例已经能直接用可拨动时钟验证（见 rejectsLargeClockRollback），不必改系统时钟或 sleep。
 * <p>
 * 测试不启动 Spring 上下文：生成器是无依赖的纯算法类，new 出来就能测 ——
 * 这也是当初不把它标 @Component 的理由之一。
 */
class OrderIdGeneratorTest {

    /**
     * 严格递增：5000 次连续生成，每个必须大于前一个。
     * 这一条同时覆盖"同一毫秒内序列号递增"与"跨毫秒时间戳递增"两种路径，
     * 以及序列号回绕（4096 耗尽）时等待下一毫秒的行为 —— 现代机器上
     * 5000 次循环大概率跨多个毫秒，两条路径都会走到。
     */
    @Test
    void idsAreStrictlyIncreasing() {
        OrderIdGenerator generator = new OrderIdGenerator(0, Clock.systemUTC());
        long previous = generator.nextId();
        for (int i = 0; i < 5000; i++) {
            long id = generator.nextId();
            assertTrue(id > previous,
                    "第 " + i + " 个订单号必须严格大于前一个：prev=" + previous + ", id=" + id);
            previous = id;
        }
    }

    /**
     * 并发唯一：8 线程同时生成 16 万个，全部不重复、且总数对得上。
     * 用 CountDownLatch 让 8 个线程同时起跑（否则线程是排队执行的，
     * 测不出真正的竞争）；任一线程发现重复立即记下异常，主线程最终统一断言。
     */
    @Test
    void idsAreUniqueUnderConcurrency() throws Exception {
        OrderIdGenerator generator = new OrderIdGenerator(3, Clock.systemUTC());
        int threads = 8;
        int perThread = 20_000;
        Set<Long> ids = ConcurrentHashMap.newKeySet(threads * perThread);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            if (!ids.add(generator.nextId())) {
                                throw new AssertionError("出现重复订单号");
                            }
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                });
            }
            start.countDown();
        } finally {
            pool.shutdown();
        }

        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "并发生成未在 60 秒内完成");
        if (failure.get() != null) {
            fail("并发生成出现异常: " + failure.get());
        }
        assertEquals(threads * perThread, ids.size(), "订单号总数必须与生成次数一致");
    }

    /**
     * 位布局：workerId 必须落在第 12~21 位（低 12 位是序列号）。
     * 移位量写错（比如误用 10 或 22）时，这一条会立刻失败。
     */
    @Test
    void workerIdIsEncodedIntoBitLayout() {
        OrderIdGenerator generator = new OrderIdGenerator(7, Clock.systemUTC());
        long id = generator.nextId();
        assertEquals(7L, (id >> 12) & 0x3FFL, "第 12~21 位必须是 workerId");
    }

    /** 越界 workerId 在构造时就拒绝：撞 workerId 的后果是跨实例撞号，必须早死。 */
    @Test
    void rejectsWorkerIdOutOfRange() {
        assertThrows(IllegalArgumentException.class, () -> new OrderIdGenerator(-1, Clock.systemUTC()));
        assertThrows(IllegalArgumentException.class, () -> new OrderIdGenerator(1024, Clock.systemUTC()));
    }

    /**
     * 正数：63 位布局下最高位恒 0。若哪天位布局改错把符号位卷进来，
     * 订单号会变成负数，与 BIGINT UNSIGNED 列的兼容性当场破裂。
     */
    @Test
    void generatesPositiveIds() {
        OrderIdGenerator generator = new OrderIdGenerator(OrderIdGenerator.MAX_WORKER_ID, Clock.systemUTC());
        for (int i = 0; i < 1000; i++) {
            assertTrue(generator.nextId() > 0, "订单号必须是正数");
        }
    }

    /**
     * 时钟回拨超过容差（5ms）必须拒绝：宁可本次建单失败，也绝不生成可能与已发订单号重复的主键。
     * 3-1 把 Clock 注入后，用可拨动的测试时钟直接验证，不改系统时钟。
     */
    @Test
    void rejectsLargeClockRollback() {
        MutableClock clock = new MutableClock(1_800_000_000_000L);
        OrderIdGenerator generator = new OrderIdGenerator(0, clock);
        generator.nextId();
        clock.set(1_800_000_000_000L - 10L);
        assertThrows(IllegalStateException.class, generator::nextId);
    }

    /** 可手动拨动的测试时钟：只服务于回拨用例。 */
    private static final class MutableClock extends Clock {
        private long millis;

        private MutableClock(long millis) {
            this.millis = millis;
        }

        private void set(long millis) {
            this.millis = millis;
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
}
