package com.chaos.livebid.user.web;

import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.common.api.ResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.user.api.UserResultCode;
import com.chaos.livebid.user.token.JwtTokenProvider;
import com.chaos.livebid.user.token.LoginUser;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.List;

/**
 * JWT 鉴权过滤器：默认拒绝，白名单放行。
 * <p>
 * 【为什么是过滤器而不是拦截器】
 * 过滤器在 Servlet 容器层执行，请求进 Spring MVC 之前鉴权就完成了 ——
 * 鉴权本该发生在「任何业务代码碰这个请求」之前；拦截器位于 MVC 层，
 * 位置更靠后，且只覆盖 MVC 分发的请求。
 * OncePerRequestFilter 保证一次请求（含转发）只执行一次。
 * <p>
 * 【为什么白名单制（默认拒绝）】
 * 黑名单的思路是「列出要保护的接口」，于是<b>新加的接口默认裸奔</b>，
 * 直到有人想起去登记。白名单相反：列出放行的，其余全要令牌 ——
 * 新接口自动被保护，忘记登记的方向是「多拦」而不是「漏放」。
 * <p>
 * 【为什么不用 Spring Security】
 * 1-1/a 已定：它会带一整条默认过滤器链与「全接口需认证」的默认策略，
 * 与自写链互相干扰。一个 OncePerRequestFilter 加一张白名单足够，
 * 且每一行行为都读得到。
 */
@Component
@Order(10)
public class JwtAuthFilter extends OncePerRequestFilter {

    /** 授权头前缀，RFC 7235。与 UserAccountServiceImpl 里的常量同一个词。 */
    private static final String BEARER_PREFIX = "Bearer ";

    /**
     * 放行规则。method 为 null 表示不限方法。
     * <p>
     * 逐条理由：
     *   POST /users、/users/login  认证入口本身，要令牌就死锁了；
     *   /actuator/health           探活是匿名请求（编排系统的健康检查不带令牌）；
     *   /v3/api-docs/**、/swagger-ui/**  开发期文档，prod 下端点本身已 404，见 yml；
     *   GET /goods、/goods/**      只读浏览放行：产品直觉是观众没登录也能看拍品；
     *                              注意是<b>按方法</b>放行 —— 同路径的写操作仍要令牌。
     *   GET /rooms、/rooms/**      同上：直播间广场与房间详情对匿名观众开放（1-2/r1），
     *                              创建/开播/下播等写操作不在白名单内，自动要令牌。
     *   GET /ws/**                 WebSocket 握手（1-5）。它本质上是一次 GET，
     *                              必须放行才能升级成 WS 连接。
     *                              【为什么握手不验令牌】本通道只推公开信息（出价、排名），
     *                              与 GET /goods/**、/rooms/** 同一个口径：看热闹不需要登录。
     *                              更实际的障碍是浏览器的 WebSocket API 无法自定义请求头，
     *                              令牌只能走查询串 —— 而查询串会进日志与 Referer，
     *                              把令牌放在那里比不验更危险。
     */
    private static final List<OpenRule> OPEN_RULES = List.of(
            new OpenRule("POST", "/users"),
            new OpenRule("POST", "/users/login"),
            new OpenRule(null, "/actuator/health"),
            new OpenRule("GET", "/v3/api-docs/**"),
            new OpenRule(null, "/swagger-ui/**"),
            new OpenRule(null, "/swagger-ui.html"),
            new OpenRule("GET", "/goods"),
            new OpenRule("GET", "/goods/**"),
            new OpenRule("GET", "/rooms"),
            new OpenRule("GET", "/rooms/**"),
            new OpenRule("GET", "/ws/**"));

    /**
     * 角色规则：命中 pattern 的路径要求指定角色，在认证通过之后才检查。
     * /actuator/** 里 health 已被白名单接走，剩下的（metrics 等）归运营。
     */
    private static final List<RoleRule> ROLE_RULES = List.of(
            new RoleRule("/actuator/**", 2));

    private final JwtTokenProvider jwtTokenProvider;
    // Jackson 3 的 JsonMapper（tools.jackson 包）：Boot 4 容器里的 JSON Bean 是它，
    // 不再是 com.fasterxml 的 ObjectMapper（阶段1-1/c 实测：注入后者启动即报 NoSuchBean）。
    private final JsonMapper jsonMapper;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    public JwtAuthFilter(JwtTokenProvider jwtTokenProvider, JsonMapper jsonMapper) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String method = request.getMethod();
        String path = request.getRequestURI();

        if (isOpen(method, path)) {
            filterChain.doFilter(request, response);
            return;
        }

        String token = extractToken(request);
        if (token == null) {
            reject(response, UserResultCode.TOKEN_INVALID);
            return;
        }

        LoginUser user;
        try {
            user = jwtTokenProvider.parseAndVerify(token);
        } catch (BusinessException e) {
            // 签名不符 / 过期 / 格式非法都在 provider 里翻译成 40102 了。
            // 注意：过滤器里抛异常不会经过 @RestControllerAdvice（它只管 MVC 层），
            // 所以这里必须自己写响应体，不能让异常往上冒成容器的 500 页。
            reject(response, e.getResultCode());
            return;
        }

        for (RoleRule rule : ROLE_RULES) {
            if (pathMatcher.match(rule.pattern(), path)
                    && (user.role() == null || user.role() != rule.requiredRole())) {
                reject(response, UserResultCode.FORBIDDEN);
                return;
            }
        }

        // 认证信息进请求属性：生命周期等于一次请求，无 ThreadLocal 泄漏面。
        request.setAttribute(LoginUser.REQUEST_ATTR, user);
        filterChain.doFilter(request, response);
    }

    private boolean isOpen(String method, String path) {
        return OPEN_RULES.stream().anyMatch(rule ->
                (rule.method() == null || rule.method().equals(method))
                        && pathMatcher.match(rule.pattern(), path));
    }

    private String extractToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    /**
     * 写统一响应体。HTTP 状态由业务码推导（ResultCode 的默认方法：code / 100），
     * 40102 → 401、40302 → 403，状态与业务码永远同源，不会写岔。
     */
    private void reject(HttpServletResponse response, ResultCode resultCode) throws IOException {
        response.setStatus(resultCode.getHttpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        // ★ 先序列化成字节、显式设 Content-Length、写完手动 flush：
        //   实测（阶段1-1/c）把输出流直接交给 Jackson 3 的 writeValue(OutputStream,..) 时，
        //   状态与响应头都对、正文却 0 字节且无任何异常 —— 流的生命周期
        //   握在自己手里才能保证字节真的到达客户端，顺便 Content-Length
        //   让客户端不必依赖连接关闭来判定正文结束。
        byte[] body = jsonMapper.writeValueAsBytes(Result.error(resultCode));
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
        response.getOutputStream().flush();
    }

    private record OpenRule(String method, String pattern) {
    }

    private record RoleRule(String pattern, int requiredRole) {
    }
}
