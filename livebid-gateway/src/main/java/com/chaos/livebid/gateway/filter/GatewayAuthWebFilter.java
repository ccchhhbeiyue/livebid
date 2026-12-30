package com.chaos.livebid.gateway.filter;

import com.chaos.livebid.api.TrustedHeaders;
import com.chaos.livebid.auth.token.JwtTokenProvider;
import com.chaos.livebid.auth.token.LoginUser;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.api.ResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

/**
 * 网关统一鉴权过滤器（阶段4 取代原 livebid-user 内的 JwtAuthFilter）。
 * <p>
 * 【为什么实现 WebFilter 而不是 Gateway 的 GlobalFilter】
 * GlobalFilter 只在「命中路由并转发」的链路上执行，网关自己的端点
 * （/actuator/**）不走路由链、不经过 GlobalFilter —— 而运营角色规则正好保护
 * /actuator/**。WebFilter 位于 WebFlux 最外层，网关自身端点与代理请求都会过它，
 * 行为与原单体里 Servlet 层的 OncePerRequestFilter 一一对应。
 * <p>
 * 【比单体版多做的两件事】
 * 1. 先剥离客户端伪造的可信头：X-User-Id / X-User-Role / X-Internal-Token
 *    只允许网关注入。若不清除，外部调用者随便带个 X-User-Id: 1 就能冒充运营 ——
 *    这是微服务网关最经典的信任边界漏洞。
 * 2. 验签通过后把登录人写进请求头转发给业务服务，业务服务用 UserHeaderFilter
 *    读头写回请求属性，CurrentLoginUser / CurrentUserApi 行为不变。
 * <p>
 * 【白名单路径】
 * 与原 JwtAuthFilter 同一张表：匿名放行的公开接口不解析 Authorization 头
 * （带了也不解析，与单体行为一致），也不注入可信头。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class GatewayAuthWebFilter implements WebFilter {

    /** 授权头前缀，RFC 7235。 */
    private static final String BEARER_PREFIX = "Bearer ";

    /**
     * 放行规则。method 为 null 表示不限方法。
     * 与原 livebid-user 的 JwtAuthFilter 逐条一致（阶段4 整体搬到网关）：
     *   POST /users、/users/login  认证入口本身，要令牌就死锁了；
     *   /actuator/health           探活（编排系统的健康检查不带令牌）；
     *   GET /actuator/prometheus   阶段5-1：Prometheus 抓取网关自身指标（直抓 8080 端口，
     *                              抓取端无法携带用户令牌）；仅放行 GET 且只读，
     *                              /actuator/metrics 等其余端点仍由下方 ROLE_RULES 要求运营角色；
     *   /v3/api-docs/**、/swagger-ui/**  开发期文档，prod 下端点本身已 404；
     *   GET /users/v3/api-docs     user 服务自己的文档（阶段4：网关把 /v3/api-docs
     *                              路由给 auction，user 的文档挂在 /users 前缀下由本服务提供）；
     *   GET /goods、/goods/**      只读浏览放行（按方法白名单，写操作仍要令牌）；
     *   GET /uploads/**            上传图片的公开访问（<img> 带不了 Authorization 头）；
     *   GET /rooms、/rooms/**      直播间广场与房间详情对匿名观众开放；
     *   POST /platform/callbacks/** 平台回调入站（来源可信由回调自身 HMAC 验签保证）；
     *   GET /ws/**                 WebSocket 握手（浏览器的 WS API 自定义不了请求头，
     *                              且通道只推公开信息，与 /goods/** 同口径）。
     */
    private static final List<OpenRule> OPEN_RULES = List.of(
            new OpenRule("POST", "/users"),
            new OpenRule("POST", "/users/login"),
            new OpenRule(null, "/actuator/health"),
            new OpenRule("GET", "/actuator/prometheus"),
            new OpenRule("GET", "/v3/api-docs/**"),
            new OpenRule("GET", "/users/v3/api-docs"),
            new OpenRule(null, "/swagger-ui/**"),
            new OpenRule(null, "/swagger-ui.html"),
            new OpenRule("GET", "/goods"),
            new OpenRule("GET", "/goods/**"),
            new OpenRule("GET", "/uploads/**"),
            new OpenRule("GET", "/rooms"),
            new OpenRule("GET", "/rooms/**"),
            new OpenRule("POST", "/platform/callbacks/**"),
            new OpenRule("GET", "/ws/**"));

    /**
     * 角色规则：命中 pattern 的路径要求指定角色，在认证通过之后才检查。
     * /actuator/** 里 health 已被白名单接走，剩下的（metrics 等）归运营。
     */
    private static final List<RoleRule> ROLE_RULES = List.of(
            new RoleRule("/actuator/**", 2));

    private final JwtTokenProvider jwtTokenProvider;
    private final JsonMapper jsonMapper;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    public GatewayAuthWebFilter(JwtTokenProvider jwtTokenProvider, JsonMapper jsonMapper) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // ① 先剥离客户端可能伪造的可信头：无论后续走白名单还是鉴权，都不允许原样透传。
        //    headers 是大小写不敏感的，remove("X-User-Id") 能清掉任意大小写变体。
        ServerWebExchange sanitized = sanitizeTrustedHeaders(exchange);

        ServerHttpRequest request = sanitized.getRequest();
        String method = request.getMethod() == null ? "" : request.getMethod().name();
        String path = request.getURI().getPath();

        if (isOpen(method, path)) {
            return chain.filter(sanitized);
        }

        String token = extractToken(request);
        if (token == null) {
            return reject(sanitized, CommonResultCode.TOKEN_INVALID);
        }

        LoginUser user;
        try {
            user = jwtTokenProvider.parseAndVerify(token);
        } catch (BusinessException e) {
            // 签名不符 / 过期 / 格式非法都在 provider 里翻译成 40102 了。
            // 注意：过滤器里抛异常不会经过 @RestControllerAdvice，必须自己写响应体。
            return reject(sanitized, e.getResultCode());
        }

        for (RoleRule rule : ROLE_RULES) {
            if (pathMatcher.match(rule.pattern(), path)
                    && (user.role() == null || user.role() != rule.requiredRole())) {
                return reject(sanitized, CommonResultCode.ACCESS_FORBIDDEN);
            }
        }

        // 验签通过：把登录人写进可信头转发给业务服务（服务侧 UserHeaderFilter 消费）。
        ServerWebExchange authenticated = sanitized.mutate()
                .request(request.mutate()
                        .header(TrustedHeaders.USER_ID, String.valueOf(user.userId()))
                        .header(TrustedHeaders.USER_ROLE,
                                user.role() == null ? "" : String.valueOf(user.role()))
                        .build())
                .build();
        return chain.filter(authenticated);
    }

    /**
     * 移除客户端自带的三个可信头。copy 一份新的 exchange，不污染原始对象。
     */
    private ServerWebExchange sanitizeTrustedHeaders(ServerWebExchange exchange) {
        return exchange.mutate()
                .request(exchange.getRequest().mutate()
                        .headers(headers -> {
                            headers.remove(TrustedHeaders.USER_ID);
                            headers.remove(TrustedHeaders.USER_ROLE);
                            headers.remove(TrustedHeaders.INTERNAL_TOKEN);
                        })
                        .build())
                .build();
    }

    private boolean isOpen(String method, String path) {
        return OPEN_RULES.stream().anyMatch(rule ->
                (rule.method() == null || rule.method().equals(method))
                        && pathMatcher.match(rule.pattern(), path));
    }

    private String extractToken(ServerHttpRequest request) {
        String header = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    /**
     * 写统一响应体：与兜底 404 共用 GatewayResponses，保证 HTTP 状态与响应体结构完全同构。
     */
    private Mono<Void> reject(ServerWebExchange exchange, ResultCode resultCode) {
        return GatewayResponses.writeError(exchange, resultCode, jsonMapper);
    }

    private record OpenRule(String method, String pattern) {
    }

    private record RoleRule(String pattern, int requiredRole) {
    }
}
