package com.chaos.livebid.web;

import com.chaos.livebid.api.TrustedHeaders;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.common.api.ResultCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 内部接口令牌校验过滤器：只拦 {@code /internal/**} 前缀（阶段4 新增）。
 * <p>
 * 【为什么 /internal/** 需要单独一道门】
 * 服务间调用（Feign）走的是「服务发现直达业务服务」的通道，不经过网关的 JWT 校验
 * （网关也没有 /internal 的路由，外部请求打不进来）。内部接口没有用户令牌，
 * 用 {@code X-Internal-Token} 共享令牌证明「是自己人」：
 *   - 网关在入口处会移除客户端伪造的 X-Internal-Token（见 GatewayAuthWebFilter）；
 *   - Feign 拦截器（livebid-remote）统一给内部请求加头；
 *   - 本过滤器负责服务侧的最后一道验票。
 * <p>
 * 【为什么用 MessageDigest.isEqual 而不是 String.equals】
 * equals 在首个不同字节处就返回，比较耗时随匹配前缀长度变化 —— 理论上的时序侧信道。
 * MessageDigest.isEqual 是常量时间比较，代价为零，没有理由不用。
 * <p>
 * 【失败响应】
 * 401 + 统一 Result 结构（40100 UNAUTHORIZED）。过滤器层的拒绝不会经过
 * @RestControllerAdvice，所以像原 JwtAuthFilter 一样自己序列化写回。
 */
@Slf4j
@Component
@Order(30)
public class InternalTokenFilter extends OncePerRequestFilter {

    private static final String INTERNAL_PATH = "/internal";
    private static final String INTERNAL_PATH_PREFIX = "/internal/";

    /** 期望的令牌字节（UTF-8），启动时固定，逐请求常量时间比较 */
    private final byte[] expectedTokenBytes;
    private final JsonMapper jsonMapper;

    public InternalTokenFilter(
            @Value("${livebid.internal.token:livebid-internal-token}") String expectedToken,
            JsonMapper jsonMapper) {
        this.expectedTokenBytes = expectedToken.getBytes(StandardCharsets.UTF_8);
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean internal = path.equals(INTERNAL_PATH) || path.startsWith(INTERNAL_PATH_PREFIX);
        if (!internal) {
            filterChain.doFilter(request, response);
            return;
        }

        String actual = request.getHeader(TrustedHeaders.INTERNAL_TOKEN);
        boolean ok = actual != null
                && MessageDigest.isEqual(expectedTokenBytes, actual.getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            log.warn("内部接口令牌校验失败 path={}", path);
            reject(response);
            return;
        }
        filterChain.doFilter(request, response);
    }

    /**
     * 写统一响应体：HTTP 状态由业务码推导（40100 → 401），与 Result 结构一致。
     * 与 JwtAuthFilter 同样的做法：先序列化成字节、显式设 Content-Length、
     * 写完手动 flush —— 流握在自己手里，保证字节真的到达客户端。
     */
    private void reject(HttpServletResponse response) throws IOException {
        ResultCode resultCode = CommonResultCode.UNAUTHORIZED;
        response.setStatus(resultCode.getHttpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        byte[] body = jsonMapper.writeValueAsBytes(Result.error(resultCode));
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
        response.getOutputStream().flush();
    }
}
