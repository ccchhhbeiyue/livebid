package com.chaos.livebid.order.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code livebid.order.*} 配置段的绑定对象（1-7/a 起，1-7/b 补 payTimeout，1-7/d 补关单扫描）。
 * <p>
 * 【为什么用 record + 紧凑构造器校验】
 * 与 auction 的 {@code SettleProperties} 同款：配置在启动后只读，record 不可变正好表达；
 * 缺项或越界在<b>绑定那一刻</b>就让启动失败并带上中文说明 ——
 * 失败要早、信息要准。用 @Validated 需要额外引 validation 依赖，收益只是换个地方写判断。
 * <p>
 * 【为什么 workerId 是配置而不是常量】
 * 单机开发固定 0，但阶段 4 拆微服务后订单服务会有多个实例：
 * 每个实例必须使用不同的 workerId，否则同一毫秒内两个实例会生成相同订单号。
 * 这类值天然属于部署形态，必须外置。
 * <p>
 * 【为什么默认值放在 application.yml 而不在这里】
 * 与 DB_PASSWORD 等的处理一致：yml 里写 {@code ${ORDER_WORKER_ID:0}}，
 * "单机默认 0、多实例必须注入"这条约定连同解释只存在于一处（yml 注释），
 * record 只负责"给我什么就校验什么"。
 * <p>
 * 【为什么 closeScanIntervalMs 用毫秒数而不是 Duration】
 * 与 {@code SettleProperties.scanIntervalMs} 同一个坑：它要直接喂给
 * {@code @Scheduled} 的 fixedDelayString，而后者只认纯毫秒数或 ISO-8601；
 * 若绑定成 Duration，运维写 {@code 5s} 完全合法，调度器却会在启动时
 * 抛 NumberFormatException。这一处刻意退回毫秒数，让两边能接受的写法是同一种。
 *
 * @param workerId            订单号雪花的机器位，0~1023
 * @param payTimeout          支付窗口：建单时 pay_expire_time = 落锤时刻 + 本值（1-7/b）
 * @param closeScanIntervalMs 超时关单扫描间隔（毫秒，1-7/d），同时用作首轮延迟
 * @param closeBatchSize      超时关单单轮最多处理几单（1-7/d）
 */
@ConfigurationProperties(prefix = "livebid.order")
public record OrderProperties(long workerId, Duration payTimeout,
                              long closeScanIntervalMs, int closeBatchSize) {

    /**
     * 支付窗口上限：7 天。
     * 不是为了业务合理性，是把"30m 手滑写成 30d"这类配置错误挡在启动期 ——
     * 支付窗口决定买家多快看到"订单已关闭"，写错的代价比启动失败大得多。
     */
    private static final Duration MAX_PAY_TIMEOUT = Duration.ofDays(7);

    public OrderProperties {
        if (workerId < 0 || workerId > 1023) {
            throw new IllegalArgumentException(
                    "livebid.order.worker-id 必须在 0~1023 之间（10 位机器位），当前 " + workerId);
        }
        if (payTimeout == null || payTimeout.isZero() || payTimeout.isNegative()) {
            // 缺项或非正：线上必须显式配置。零窗口意味着订单建出来即过期，
            // 那是"配置漏了"的典型症状，不能让它在运行期以大量关单的形式暴露。
            throw new IllegalArgumentException(
                    "livebid.order.pay-timeout 必须是正的时间段（如 30m），当前 " + payTimeout);
        }
        if (payTimeout.compareTo(MAX_PAY_TIMEOUT) > 0) {
            throw new IllegalArgumentException(
                    "livebid.order.pay-timeout 不得超过 7 天（防手滑写错单位），当前 " + payTimeout);
        }
        if (closeScanIntervalMs < 100) {
            // 与 auction.settle 同一门槛：毫秒是 @Scheduled 唯一能直接解析的写法，
            // 低于 100ms 的扫描对 30 分钟的支付窗口毫无意义，只会白烧索引查询。
            throw new IllegalArgumentException(
                    "livebid.order.close-scan-interval-ms 必须 >= 100（毫秒），当前 " + closeScanIntervalMs);
        }
        if (closeBatchSize < 1 || closeBatchSize > 1000) {
            throw new IllegalArgumentException(
                    "livebid.order.close-batch-size 必须在 1~1000 之间，当前 " + closeBatchSize);
        }
    }
}
