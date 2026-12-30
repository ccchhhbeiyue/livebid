package com.chaos.livebid.web.config;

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
 * 【链路怎么走】
 * logback 根 logger 多一个 OTEL appender → OpenTelemetryAppender 把每条日志转成 OTLP LogRecord
 * 交给自己持有的 {@link OpenTelemetry} 实例 → 实例里的 SdkLoggerProvider（Boot 4 的
 * OpenTelemetryLoggingAutoConfiguration 按 {@code management.logging.export.otlp.enabled=true}
 * 自动配置出 OTLP HTTP 导出器）批量 POST 到
 * {@code management.opentelemetry.logging.export.otlp.endpoint}（Loki 的 /otlp/v1/logs）。
 * 不引 Promtail / Alloy 等任何采集器 —— 应用直推，观测栈只多一个 Loki 容器。
 * <p>
 * 【为什么要自己 install，而不是只靠 logback-spring.xml 里声明 appender】
 * Boot 4 的自动配置管到 SdkLoggerProvider + OTLP 导出器为止，logback appender 不在自动装配内
 * （官方文档要求自己把 appender 挂上并把容器里的 OpenTelemetry 实例 install 进去）。
 * <p>
 * 【为什么用条件配置程序化挂载，而不是在 XML 里写死 appender-ref】
 * 实测（读 2.21.0-alpha 字节码）：appender 未 install 时 append() 会把日志塞进回放队列
 * （默认容量 1000，用于「install 之前的启动早期日志」），满 1000 条后往 System.err 打一行
 * "numLogsCapturedBeforeOtelInstall value ... is too small."，且队列一直占着内存。
 * 而【节俭版】本地默认关闭导出（{@code OTLP_LOGS_ENABLED=false}），若 XML 常挂 appender，
 * 每个服务每次启动都要白付这份代价。这里用 {@code @ConditionalOnProperty} 与
 * {@code management.logging.export.otlp.enabled} 同源：开关打开才创建 appender 并 install，
 * 关闭时连 appender 都不存在（零开销、零告警）。
 * <p>
 * 【为什么注入 OpenTelemetry 而不是自己 new 一个】
 * 必须用 Boot 自动配置出的那一个实例 —— traceId/spanId 能写进 OTLP 日志（Loki 里按 trace_id
 * 检索、点回 Tempo）靠的就是它和链路追踪共用同一个 OpenTelemetry SDK / Context。
 * <p>
 * 网关（livebid-gateway）是 WebFlux 栈不依赖本模块，在 gateway.config 下有一份同款实现。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "management.logging.export.otlp.enabled", havingValue = "true")
public class OtlpLoggingConfig {

    /**
     * InitializingBean 而不是在 @Bean 方法里直接干活：让「挂 appender」发生在容器初始化阶段
     * （OpenTelemetry bean 就绪之后、Web 容器开始接请求之前），而不是 @Bean 实例化的一瞬间。
     * 用 Bean 而不是 @PostConstruct 是因为本类是 @Configuration，不适合塞业务逻辑。
     */
    @Bean
    InitializingBean otlpLoggingAppenderInstaller(OpenTelemetry openTelemetry) {
        return () -> {
            ILoggerFactory loggerFactory = LoggerFactory.getILoggerFactory();
            // 非 logback 实现（理论上不会出现）就放弃：日志导出是旁路能力，绝不能反过来弄挂应用
            if (!(loggerFactory instanceof LoggerContext loggerContext)) {
                return;
            }
            OpenTelemetryAppender appender = new OpenTelemetryAppender();
            appender.setContext(loggerContext);
            appender.setName("OTEL");
            appender.start();
            loggerContext.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(appender);
            // install 会遍历 LoggerContext 里所有 appender，把 OpenTelemetry 注入每个 OpenTelemetryAppender
            OpenTelemetryAppender.install(openTelemetry);
        };
    }
}
