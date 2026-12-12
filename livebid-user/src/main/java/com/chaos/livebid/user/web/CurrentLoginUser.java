package com.chaos.livebid.user.web;

import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.user.api.UserResultCode;
import com.chaos.livebid.user.token.LoginUser;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 下游取「当前登录人」的静态入口。
 * <p>
 * 【内部仍走当前请求上下文】
 * 看起来是静态方法、像是全局状态，实际每次调用都从 Spring 的
 * RequestContextHolder 拿<b>当前请求</b>的属性 —— 作用域仍然是一次请求，
 * 不引入任何跨请求的共享状态，也就没有泄漏面。
 * <p>
 * 【get 与 require 的分界】
 * get 允许为空（调用方自己处理匿名场景，比如将来「游客也能看详情」）；
 * require 用于「这个接口必然在鉴权之后」的场景，空了就是 40102 ——
 * 让误用（把 require 的接口漏出白名单）在第一次被调用时就显形。
 */
public final class CurrentLoginUser {

    private CurrentLoginUser() {
    }

    /**
     * @return 当前请求的登录人；匿名请求或过滤器未放行时返回 null
     */
    public static LoginUser get() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            return (LoginUser) attrs.getRequest().getAttribute(LoginUser.REQUEST_ATTR);
        }
        return null;
    }

    /**
     * @return 当前请求的登录人，必定非空
     * @throws BusinessException 当前请求未经认证时（40102）
     */
    public static LoginUser require() {
        LoginUser user = get();
        if (user == null) {
            throw new BusinessException(UserResultCode.TOKEN_INVALID);
        }
        return user;
    }
}
