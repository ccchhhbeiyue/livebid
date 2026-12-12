package com.chaos.livebid.auction.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code auction.settle.*} 配置段的绑定对象（1-6 延时落锤）。
 * <p>
 * 【为什么这三个值必须可配】
 * 扫描间隔是吞吐与延迟的取舍：1 秒意味着到期后最多晚 1 秒落锤，
 * 改成 100ms 则每秒多 10 次索引查询 —— 该由运维按场次量级调，不该写死在代码里。
 * 排名保留时长同理：落锤后前端还要展示最终榜单，永久保留则是按拍品总数线性增长的内存泄漏。
 * <p>
 * 【为什么 scanIntervalMs 用毫秒数，而 rankTtl 用 Duration】
 * {@code @Scheduled} 的 fixedDelayString 只认两种写法：纯毫秒数，或 ISO-8601 时长（PT1S）。
 * 若这里绑定成 Duration，运维写 {@code 1s} 完全合法，而调度器拿到原始串 "1s" 会在启动时
 * 抛 NumberFormatException —— 一个"配置格式看起来没问题、却让应用起不来"的陷阱。
 * 这一处刻意退回毫秒数，让"能绑定的写法"与"调度器能解析的写法"是同一种。
 * <p>
 * 【为什么在构造器里校验而不是靠 @Validated】
 * record 的紧凑构造器在绑定的那一刻就执行，缺项或越界会直接让启动失败并带上这里写的中文说明；
 * 而 @Validated 需要额外引入 validation 依赖与注解，收益只是把同样的判断换个地方写。
 * 与 {@code JwtTokenProvider} 的显式自检是同一种取向：失败要早、信息要准。
 *
 * @param scanIntervalMs 扫描间隔（毫秒），同时用作首轮延迟
 * @param batchSize      单轮最多处理几件
 * @param rankTtl        落锤后排名 ZSet 的保留时长
 */
@ConfigurationProperties(prefix = "auction.settle")
public record SettleProperties(long scanIntervalMs, int batchSize, Duration rankTtl) {

    public SettleProperties {
        if (scanIntervalMs < 100) {
            throw new IllegalArgumentException(
                    "auction.settle.scan-interval-ms 必须 >= 100（毫秒），当前 " + scanIntervalMs);
        }
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException(
                    "auction.settle.batch-size 必须在 1~1000 之间，当前 " + batchSize);
        }
        if (rankTtl == null || rankTtl.isNegative()) {
            throw new IllegalArgumentException("auction.settle.rank-ttl 必须配置且不能为负");
        }
    }

    /** 排名键保留秒数，直接作为 settle 函数的 ARGV[2] */
    public long rankTtlSeconds() {
        return rankTtl.toSeconds();
    }
}
