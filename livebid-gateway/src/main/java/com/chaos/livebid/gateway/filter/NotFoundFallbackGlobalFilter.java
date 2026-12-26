package com.chaos.livebid.gateway.filter;

import com.chaos.livebid.common.api.CommonResultCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * 未匹配路由的兜底响应（阶段4 新增）。
 * <p>
 * 【为什么需要它】
 * 单体时代访问一个不存在的路径，请求会落到 DispatcherServlet 的 404，
 * 由 GlobalExceptionHandler 翻译成统一响应体（HTTP 404 / code 40400）。
 * 拆出网关后，未匹配任何路由的请求在网关层就被直接返回 404 且响应体为空 ——
 * 前端拿不到业务码，冒烟脚本的「GET /不存在的路径 → 404/40400」也随之失败。
 * <p>
 * 【工作机制】
 * GatewayRouteConfig 末尾有一条 order 最大的兜底路由 livebid-not-found（path /**，
 * uri no://opaque）。本过滤器 order 最高，在路由过滤器链最前面检查命中的路由 id：
 * 是兜底路由就直接写 Result.error(NOT_FOUND) 并短路，请求不会真的被转发。
 * <p>
 * 【为什么是 GlobalFilter 而不是 WebFilter】
 * 需要在「路由匹配之后」才能知道是不是兜底路由。WebFilter 阶段还没做路由匹配。
 */
@Slf4j
@Component
public class NotFoundFallbackGlobalFilter implements GlobalFilter, Ordered {

    /** 必须与 GatewayRouteConfig 中兜底路由的 id 逐字一致。 */
    public static final String FALLBACK_ROUTE_ID = "livebid-not-found";

    private final JsonMapper jsonMapper;

    public NotFoundFallbackGlobalFilter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route != null && FALLBACK_ROUTE_ID.equals(route.getId())) {
            log.debug("未匹配到业务路由，返回兜底 40400: {} {}",
                    exchange.getRequest().getMethod(), exchange.getRequest().getURI().getPath());
            return GatewayResponses.writeError(exchange, CommonResultCode.NOT_FOUND, jsonMapper);
        }
        return chain.filter(exchange);
    }

    @Override
    public int getOrder() {
        // 最短路由过滤器链之前短路，不能等到 RouteToRequestUrlFilter / NettyRoutingFilter
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
