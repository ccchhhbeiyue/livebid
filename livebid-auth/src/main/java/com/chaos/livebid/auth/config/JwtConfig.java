package com.chaos.livebid.auth.config;

import com.chaos.livebid.auth.token.JwtTokenProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * JWT 相关 Bean 的装配点（阶段4 从 livebid-user 迁入 livebid-auth）。
 * 网关（验签）与 user 服务（签发）都通过组件扫描拿到同一个 JwtConfig。
 * <p>
 * 【为什么用 @EnableConfigurationProperties 而不是 @ConfigurationPropertiesScan】
 * 后者挂在启动类上做全局扫描，"工程里有哪些配置类生效"变成隐式知识；
 * 前者在<b>使用处</b>声明"本配置类启用哪份 properties"，依赖关系读代码即得。
 * <p>
 * 【为什么 JwtTokenProvider 是 @Bean 而不是 @Component】
 * 签发器是纯组件（不依赖容器任何特性），由配置类显式 new 出来，
 * 它的构造参数就是它的契约 —— 比字段注入或组件扫描都更直白。
 */
@Configuration
@EnableConfigurationProperties(JwtProperties.class)
public class JwtConfig {

    @Bean
    public JwtTokenProvider jwtTokenProvider(JwtProperties properties, Clock clock) {
        return new JwtTokenProvider(properties, clock);
    }
}
