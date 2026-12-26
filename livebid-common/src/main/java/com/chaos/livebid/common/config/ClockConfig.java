package com.chaos.livebid.common.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;

/**
 * 统一时钟源（3-1 时钟对齐）。
 * <p>
 * 【为什么要可注入的 Clock，而不是继续散落 System.currentTimeMillis()】
 * 1. <b>单一来源</b>：出价判定、落锤判定、心跳回包、订单号时间位、上传月份目录……
 *    所有"现在几点"都从这里取。以前同一进程里几处各调各的，语义上它们已经是同一个时钟，
 *    却没有一个地方能一眼看全；收敛到一个 Bean 后，"谁在用时间"读依赖即得。
 * 2. <b>可测试</b>：业务判定依赖"此刻"的代码，测试里可以注入固定/可拨动的 Clock，
 *    不必改系统时间或 sleep 等真实时间流逝（OrderIdGeneratorTest 的时钟回拨用例就靠它）。
 * 3. <b>可演进</b>：将来跨平台时钟换算、与真实直播平台对齐时间，只需要换掉这个 Bean 的实现
 *    （例如加单调偏移/校准），调用方一行不改。
 * <p>
 * 【为什么时区固定为 Asia/Shanghai（可用 livebid.time.zone 覆盖）】
 * 数据库连接串写死了 {@code serverTimezone=Asia/Shanghai}，实体里的 LocalDateTime 字段
 * （planned_end_time、actual_end_time、top_bid_time……）都是东八区墙钟。
 * 此前代码用 {@code ZoneId.systemDefault()} 做 epoch ↔ LocalDateTime 换算 ——
 * 一旦部署机系统时区不是东八区（容器镜像常是 UTC），换算就会整体偏 8 小时：
 * 落锤时刻、出价时间写进库里全是错的，而且没有任何报错。
 * 时区收到这里之后，应用侧与 DB 的时区假设只在一个地方声明。
 * <p>
 * 【Clock.system(zone) 与 System.currentTimeMillis() 的关系】
 * 前者包装的就是系统时钟：{@code millis()} / {@code instant()} 与直接读系统时间完全等价，
 * 不会引入精度损失或额外延迟；它多出来的是 {@link Clock#getZone()} 这份时区声明与可替换性。
 * 放在 livebid-common 里靠 {@code @SpringBootApplication(com.chaos.livebid)} 的组件扫描
 * 跨 jar 捡起（与 SecretConfigGuard 同一条路径），每个业务模块都能注入它。
 */
@Configuration
public class ClockConfig {

    /**
     * 应用统一时钟。
     * <p>
     * 时区配置非法或为空时在启动期就失败（而不是运行到第一次时间换算才莫名其妙偏 8 小时）：
     * 失败方向要早、信息要准 —— 直接指出是 livebid.time.zone 这个键的问题。
     */
    @Bean
    public Clock systemClock(@Value("${livebid.time.zone:Asia/Shanghai}") String zoneId) {
        if (zoneId == null || zoneId.isBlank()) {
            throw new IllegalStateException("livebid.time.zone 不能为空（应填 IANA 时区 ID，如 Asia/Shanghai）");
        }
        try {
            return Clock.system(ZoneId.of(zoneId));
        } catch (DateTimeException e) {
            throw new IllegalStateException(
                    "livebid.time.zone 不是合法的时区 ID: " + zoneId + "（应填 IANA 时区 ID，如 Asia/Shanghai）", e);
        }
    }
}
