package com.chaos.livebid.auction.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code auction.anti-snipe.*} 配置段的绑定对象（b6 防绝杀顺延）。
 * <p>
 * 【为什么是配置而不是常量】
 * 保护窗口是运营参数：日常场次 15 秒、大促场次可能拉到 60 秒。写死就意味着改一次要重新发版，
 * 而它恰恰是最该被运营随时调的那类值。
 * <p>
 * 【为什么用 record】
 * 配置在启动后只读，record 的不可变天然是这个语义；且 Spring 对 record 走构造器绑定 ——
 * 缺了某个配置项会在启动时直接失败，而不是留一个 null 字段等到某次出价才炸成 NullPointerException。
 * <p>
 * 【为什么单位用 Duration 而不是秒数】
 * {@code 15s}、{@code 500ms} 都能写，改精度不必改字段类型；换成毫秒数则要求调用方自己换算，
 * 换算处就是下一次单位写错的地方。
 * <p>
 * 【为何不加 @Component】
 * {@code @ConfigurationProperties} 类必须经 {@code @EnableConfigurationProperties} 登记才生效，
 * 见 {@link AuctionConfig}。直接标 @Component 对 record 的构造器绑定并不可靠，不赌。
 *
 * @param protectWindow 保护窗口：出价被接受时若距结束不足这个时长，就把结束时刻推到「现在 + 保护窗口」
 * @param maxExtend     顺延总上限：结束时刻最多被推到「原始结束时刻 + 这个时长」，防止拍卖永不结束
 */
@ConfigurationProperties(prefix = "auction.anti-snipe")
public record BidAntiSnipeProperties(Duration protectWindow, Duration maxExtend) {

    /** 保护窗口（毫秒），播种热态时用 */
    public long protectMillis() {
        return protectWindow.toMillis();
    }

    /** 顺延总上限（毫秒），与原始结束时刻相加得到封顶时刻 */
    public long maxExtendMillis() {
        return maxExtend.toMillis();
    }
}
