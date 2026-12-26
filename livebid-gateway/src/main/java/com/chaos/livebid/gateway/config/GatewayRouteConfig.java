package com.chaos.livebid.gateway.config;

import com.chaos.livebid.gateway.filter.NotFoundFallbackGlobalFilter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 网关路由表（阶段4 新增）：路径前缀 → Nacos 服务名（lb:// 负载均衡）。
 * <p>
 * 【为什么用 Java DSL 而不是 yml】
 * 路由与服务名、白名单三处强相关，DSL 里与 GatewayAuthWebFilter 并排放，
 * 一眼能对照「放行了哪些路径、路由到哪、哪些没路由」；也避开了 yml 里
 * Spring Cloud 占位符与配置导入的多层缩进书写。
 * <p>
 * 【为什么没有 /internal/** 路由】
 * 内部接口是服务间 Feign 的专用通道，只允许服务发现直达业务服务（带
 * X-Internal-Token，服务侧 InternalTokenFilter 再验一道）。网关故意不暴露
 * /internal/** —— 从公网入口根本不存在这条路。
 * <p>
 * 【WebSocket 路由】
 * livebid-notify 的 /ws 走 lb:ws:// 协议前缀（ws 升级转发），
 * 与 HTTP 路由同一个 Nacos 服务名 livebid-notify。
 * <p>
 * 【OpenAPI 文档路由】
 * /v3/api-docs/**、/swagger-ui/** 统一路由到 auction（网关默认文档入口，与 smoke-auth 的
 * 「GET /v3/api-docs 匿名 200」断言对应）。livebid-user 也有自己的 springdoc，
 * 文档端点配置在 /users/v3/api-docs（落在 livebid-user 路由前缀下，无需单独路由）。
 *
 * 【兜底路由】
 * 最后一条 livebid-not-found（path /**，order 最大）承接所有未匹配路径，
 * 由 NotFoundFallbackGlobalFilter 短路写成统一响应体 404/40400，
 * 重现单体时代 GlobalExceptionHandler 对未知路径的处理。
 */
@Configuration
public class GatewayRouteConfig {

    @Bean
    public RouteLocator livebidRoutes(RouteLocatorBuilder builder) {
        return builder.routes()
                .route("livebid-user", r -> r
                        .path("/users", "/users/**")
                        .uri("lb://livebid-user"))
                .route("livebid-room", r -> r
                        .path("/rooms", "/rooms/**")
                        .uri("lb://livebid-room"))
                .route("livebid-auction", r -> r
                        .path("/goods", "/goods/**")
                        .uri("lb://livebid-auction"))
                .route("livebid-order", r -> r
                        .path("/orders", "/orders/**")
                        .uri("lb://livebid-order"))
                .route("livebid-platform", r -> r
                        .path("/platform", "/platform/**")
                        .uri("lb://livebid-platform"))
                .route("livebid-file", r -> r
                        .path("/files", "/files/**", "/uploads", "/uploads/**")
                        .uri("lb://livebid-file"))
                .route("livebid-notify-ws", r -> r
                        .path("/ws", "/ws/**")
                        .uri("lb:ws://livebid-notify"))
                .route("livebid-auction-openapi", r -> r
                        .path("/v3/api-docs", "/v3/api-docs/**",
                                "/swagger-ui.html", "/swagger-ui/**")
                        .uri("lb://livebid-auction"))
                // 兜底：前面全部未命中时落到这里。host 过滤器不加，任何 host 都生效；
                // uri 用 no://opaque 占位 —— NotFoundFallbackGlobalFilter 会先短路，不会真转发。
                .route(NotFoundFallbackGlobalFilter.FALLBACK_ROUTE_ID, r -> r
                        .order(Integer.MAX_VALUE)
                        .path("/**")
                        .uri("no://opaque"))
                .build();
    }
}
