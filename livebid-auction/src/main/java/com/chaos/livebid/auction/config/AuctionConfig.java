package com.chaos.livebid.auction.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 竞拍域 Bean 的装配点。
 * <p>
 * 【为什么用 @EnableConfigurationProperties 而不是 @ConfigurationPropertiesScan】
 * 后者挂在启动类上做全局扫描，"工程里有哪些配置类生效"变成隐式知识；
 * 前者在<b>使用处</b>声明"本配置类启用哪份 properties"，依赖关系读代码即得。
 * <p>
 * 【@EnableScheduling 放在这里，而不是启动类】
 * 它是全局开关（对整个应用的所有 {@code @Scheduled} 生效），但开关跟着"谁在用"走更利于模块自包含：
 * 阶段 4 拆服务时，auction 服务自己带上调度能力，不必回头改启动类。
 * 当前工程里只有 {@code AuctionSettleScheduler} 一个调度器，暂无跨模块影响的可能。
 */
@Configuration
@EnableConfigurationProperties({BidAntiSnipeProperties.class, SettleProperties.class})
@EnableScheduling
public class AuctionConfig {
}
