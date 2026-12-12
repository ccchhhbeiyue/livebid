package com.chaos.livebid.user.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code jwt.*} 配置段的绑定对象，各取值含义见 application.yml 的 jwt 段注释。
 * <p>
 * 【为什么用 record】
 * 配置在启动后只读，record 的不可变天然是这个语义；且 Spring 对 record 走
 * <b>构造器绑定</b> —— 缺了某个配置项会在启动时直接失败，
 * 而不是留一个 null 字段等到运行期某次调用才炸成 NullPointerException。
 * <p>
 * 【为什么不加 @Component】
 * {@code @ConfigurationProperties} 类必须经 {@code @EnableConfigurationProperties}
 * 或 {@code @ConfigurationPropertiesScan} 登记才生效，见 {@link JwtConfig}。
 * 直接标 @Component 对 record 的构造器绑定并不可靠，不赌。
 */
@ConfigurationProperties(prefix = "jwt")
public record JwtProperties(String secret, Duration accessTokenTtl) {
}
