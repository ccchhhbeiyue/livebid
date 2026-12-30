package com.chaos.livebid.remote.config;

import com.chaos.livebid.api.TrustedHeaders;
import feign.RequestInterceptor;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;

/**
 * Feign 远程调用装配点（阶段4 新增）。
 * <p>
 * 【为什么 @EnableFeignClients 放在这个共享库而不是各服务启动类】
 * 三个调用方服务（auction / notify / platform）用的是同一批 Feign 客户端
 * （都在 {@code com.chaos.livebid.remote.client} 包）。开关跟着客户端所在模块走，
 * 服务启动类只保留"启动"这一件事，不必知道远程客户端在哪个包。
 * <p>
 * 【为什么统一用 RequestInterceptor 加内部令牌】
 * 每个 /internal/** 接口都要带 X-Internal-Token（服务侧 InternalTokenFilter 校验）。
 * 写在拦截器里只此一处：新增 Feign 客户端自动带上，不会出现"新接口忘加头 → 40100"。
 * 拦截器对本上下文的所有 Feign 客户端生效 —— 目前每个服务只调内部接口，无不妥。
 * <p>
 * 【令牌值来源】
 * 与 web-support 的 InternalTokenFilter 读同一个配置键 livebid.internal.token
 * （livebid-shared.yml 里是 ${INTERNAL_TOKEN:livebid-internal-token}），
 * 生产环境两端同时被环境变量覆盖，不会只改一边。
 */
@Configuration
@EnableFeignClients(basePackages = "com.chaos.livebid.remote.client")
public class RemoteClientConfig {

    @Bean
    public RequestInterceptor internalTokenInterceptor(
            @Value("${livebid.internal.token:livebid-internal-token}") String internalToken) {
        return template -> template.header(TrustedHeaders.INTERNAL_TOKEN, internalToken);
    }

    /**
     * 阶段5-2：把当前链路上下文注入 Feign 请求头，让下游服务的 HTTP span 接在本服务的调用 span 下面。
     * <p>
     * 【为什么用 Propagator 而不是手拼 traceparent】
     * 注入字段与格式由 Boot 的 tracing 自动配置决定（默认 W3C，兼容 B3）；
     * 手拼只能兼容一种格式，采样位、十六进制填充等细节也容易写错。
     * <p>
     * 【为什么用 ObjectProvider 取 Tracer/Propagator】
     * 本模块是共享库，不应强绑运行期必须有 tracing Bean；
     * 未接入 tracing 的上下文里 getIfAvailable() 返回 null，拦截器直接放行。
     */
    @Bean
    public RequestInterceptor traceContextInterceptor(ObjectProvider<Tracer> tracerProvider,
                                                      ObjectProvider<Propagator> propagatorProvider) {
        return template -> {
            Tracer tracer = tracerProvider.getIfAvailable();
            Propagator propagator = propagatorProvider.getIfAvailable();
            if (tracer == null || propagator == null) {
                return;
            }
            TraceContext context = tracer.currentTraceContext().context();
            if (context == null) {
                return;
            }
            Map<String, String> headers = new HashMap<>();
            propagator.inject(context, headers, Map::put);
            headers.forEach(template::header);
        };
    }
}
