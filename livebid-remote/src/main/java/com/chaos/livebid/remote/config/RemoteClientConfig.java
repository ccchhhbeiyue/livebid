package com.chaos.livebid.remote.config;

import com.chaos.livebid.api.TrustedHeaders;
import feign.RequestInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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
}
