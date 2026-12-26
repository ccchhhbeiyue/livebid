package com.chaos.livebid.order.config;

import com.chaos.livebid.order.id.OrderIdGenerator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

/**
 * 订单域 Bean 的装配点（1-7/a）。
 * <p>
 * 【为什么用 @EnableConfigurationProperties 而不是 @ConfigurationPropertiesScan】
 * 与 {@code AuctionConfig} 同款纪律：前者在使用处声明"本配置类启用哪份 properties"，
 * 依赖关系读代码即得；后者挂在启动类上做全局扫描，让"哪些配置类生效"变成隐式知识。
 * <p>
 * 【为什么生成器不标 @Component 而由本类 new】
 * 生成器只有带校验的构造器（workerId 必须来自配置），@Component 会逼它再补一个
 * "无参构造 + 默认 workerId"的重载 —— 而那条路径恰恰是生产事故的来源
 * （忘了注入配置时静默用 0，多实例两两撞号）。显式装配让"没有配置就跑不起来"成为结构性保证。
 * <p>
 * 【@EnableScheduling 为什么在这里也声明一次（1-7/d）】
 * 它是全局开关，同一上下文重复开启是幂等的（调度基础设施只注册一份）；
 * 在订单域自己声明，阶段 4 拆出订单服务时无需回头找 auction 要这个开关 ——
 * 与 {@code AuctionConfig} 上"开关跟着谁在用走"是同一取向。当前订单域有
 * {@code AuctionOrderCloseScheduler} 一个调度器在用。
 */
@Configuration
@EnableConfigurationProperties(OrderProperties.class)
@EnableScheduling
public class OrderConfig {

    @Bean
    public OrderIdGenerator orderIdGenerator(OrderProperties properties, Clock clock) {
        return new OrderIdGenerator(properties.workerId(), clock);
    }
}
