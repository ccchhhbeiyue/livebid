package com.chaos.livebid.web;

import com.chaos.livebid.api.TrustedHeaders;
import com.chaos.livebid.auth.token.LoginUser;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 登录人请求头解析过滤器（阶段4 取代各服务原本的 JwtAuthFilter）。
 * <p>
 * 【为什么服务侧不再自己验 JWT】
 * 拆分前每个请求进单体先过 JwtAuthFilter（验签 + 白名单 + 角色规则 + 写请求属性）。
 * 拆分后网关（livebid-gateway）统一做验签与权限判定，业务服务只接结果：
 * 网关验签通过后注入 {@code X-User-Id}/{@code X-User-Role} 头，
 * 本过滤器读头 → 写回 {@link LoginUser#REQUEST_ATTR} 请求属性 →
 * {@link CurrentLoginUser}/{@link CurrentUserApiImpl} 照旧工作，业务代码零改动。
 * <p>
 * 【白名单路径怎么办】
 * 匿名放行的公开接口（GET /rooms/**、GET /goods/** 等）网关不会注入头，
 * 本过滤器就什么都不设；接口如果调了 CurrentUserApi.require() 才会 40102 ——
 * 与原 JwtAuthFilter「白名单直接放行」时的行为完全一致。
 * <p>
 * 【头格式非法时为什么不直接拒绝】
 * 头只可能由网关注入（网关已先移除客户端伪造的同名头），
 * 出现非数字值属于网关侧 bug 而非客户端错误；这里降级为「未认证」并打 WARN，
 * 让业务接口自己按匿名/40102 处理，同时日志能第一时间暴露问题。
 */
@Slf4j
@Component
@Order(20)
public class UserHeaderFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String userId = request.getHeader(TrustedHeaders.USER_ID);
        String role = request.getHeader(TrustedHeaders.USER_ROLE);
        if (userId != null && role != null) {
            try {
                request.setAttribute(LoginUser.REQUEST_ATTR,
                        new LoginUser(Long.valueOf(userId), Integer.valueOf(role)));
            } catch (NumberFormatException e) {
                log.warn("忽略格式非法的登录人头 userId={}, role={}", userId, role);
            }
        }
        filterChain.doFilter(request, response);
    }
}
