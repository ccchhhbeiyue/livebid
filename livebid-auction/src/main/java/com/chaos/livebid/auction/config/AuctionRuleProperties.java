package com.chaos.livebid.auction.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code auction.rule.*} 配置段的绑定对象（2-1 竞拍新规则）。
 * <p>
 * 【新规则的三段时间】
 * 1. 首手窗口（firstBidWindow）：开拍后这么久内无人出价即到期流拍；
 * 2. 静默窗口（quietWindow）：每手有效出价后的静默等待期，期间仍可加价（加价再重置）；
 * 3. 确认窗口（confirmWindow）：静默期满仍无人加价即进入确认期，
 *    前端提示「X 秒后商品将被某某获取」并倒数，到期无人加价即成交。
 * 也就是：最后一手出价 + 静默 + 确认 = 成交（默认 5s + 5s = 10s）。
 * <p>
 * 【为什么是配置而不是常量】
 * 与已废弃的防绝杀参数同一个理由：这三段是运营参数（日常场次与大促场次可能不同），
 * 写死就意味着改一次要重新发版。开拍时随热态写进 Redis，由 Lua 自己读——
 * 不能由调用方传入，能传就能无限续命。
 * <p>
 * 【为什么用 record】
 * 配置在启动后只读，record 的不可变天然是这个语义；构造器绑定缺项会在启动时直接失败，
 * 且下面的紧凑构造器把"非法取值"拦在启动那一刻，而不是等到某次开拍才算出一个错误时刻。
 * <p>
 * 【为何不加 @Component】
 * 经 {@code @EnableConfigurationProperties} 登记才生效，见 {@link AuctionConfig}。
 *
 * @param firstBidWindow 首手窗口（秒级）：开拍后无人出价到期流拍的时间
 * @param quietWindow    出价后静默窗口：最后一手出价后等待加价的时间
 * @param confirmWindow  确认窗口：静默期满后的成交倒计时长度
 */
@ConfigurationProperties(prefix = "auction.rule")
public record AuctionRuleProperties(Duration firstBidWindow, Duration quietWindow, Duration confirmWindow) {

    public AuctionRuleProperties {
        if (firstBidWindow == null || firstBidWindow.toSeconds() < 1) {
            throw new IllegalArgumentException(
                    "auction.rule.first-bid-window 必须配置且至少 1 秒，当前 " + firstBidWindow);
        }
        if (quietWindow == null || quietWindow.isNegative() || quietWindow.isZero()) {
            throw new IllegalArgumentException(
                    "auction.rule.quiet-window 必须配置且大于 0，当前 " + quietWindow);
        }
        if (confirmWindow == null || confirmWindow.isNegative() || confirmWindow.isZero()) {
            throw new IllegalArgumentException(
                    "auction.rule.confirm-window 必须配置且大于 0，当前 " + confirmWindow);
        }
    }

    /** 首手窗口秒数，直接作为开拍 SQL 的 INTERVAL 参数（planned_end_time = NOW + 此值） */
    public long firstBidWindowSeconds() {
        return firstBidWindow.toSeconds();
    }

    /** 静默窗口（毫秒），开拍时随热态播种，Lua 每手出价据此重置结束时刻 */
    public long quietMillis() {
        return quietWindow.toMillis();
    }

    /** 确认窗口（毫秒），同上播种 */
    public long confirmMillis() {
        return confirmWindow.toMillis();
    }
}
