package com.chaos.livebid.gateway.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 阶段5-3：日志 OTLP 直推 Loki —— 把 logback 的 OpenTelemetryAppender 挂到根 logger 上。
 * <p>
 * 与业务服务 {@code com.chaos.livebid.web.config.OtlpLoggingConfig} 同款：
 * 网关是 WebFlux 栈不能依赖 livebid-web-support，所以单独复制一份（设计动机与坑见那边注释）。
 * 条件同源：{@code management.logging.export.otlp.enabled=true} 时才挂 appender 并 install，
 * 默认关闭（{@code OTLP_LOGS_ENABLED=false}）时零开销、零告警。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "management.logging.export.otlp.enabled", havingValue = "true")
public class OtlpLoggingConfig {

    @Bean
    InitializingBean otlpLoggingAppenderInstaller(OpenTelemetry openTelemetry) {
        return () -> {
            ILoggerFactory loggerFactory = LoggerFactory.getILoggerFactory();
            if (!(loggerFactory instanceof LoggerContext loggerContext)) {
                return;
            }
            OpenTelemetryAppender appender = new OpenTelemetryAppender();
            appender.setContext(loggerContext);
            appender.setName("OTEL");
            appender.start();
            loggerContext.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(appender);
            OpenTelemetryAppender.install(openTelemetry);
        };
    }
}
