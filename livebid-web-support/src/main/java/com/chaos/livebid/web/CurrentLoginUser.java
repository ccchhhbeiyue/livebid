package com.chaos.livebid.web;

import com.chaos.livebid.auth.token.LoginUser;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 下游取「当前登录人」的静态入口（阶段4 从 livebid-user 迁入 web-support，各业务服务共用）。
 * <p>
 * 【登录人从哪来】
 * 拆分后验签在网关完成：网关把 userId/role 注入 {@code X-User-Id}/{@code X-User-Role} 头，
 * 本服务的 {@link UserHeaderFilter} 读头后塞进请求属性 {@link LoginUser#REQUEST_ATTR}，
 * 这里再从<b>当前请求</b>的属性里取 —— 作用域仍然是一次请求，没有跨请求共享状态。
 * <p>
 * 【get 与 require 的分界】
 * get 允许为空（调用方自己处理匿名场景）；
 * require 用于「这个接口必然在鉴权之后」的场景，空了就是 40102 ——
 * 让误用（把 require 的接口漏出网关白名单）在第一次被调用时就显形。
 * <p>
 * 【为什么这里仍返回 40102，而不是 40100】
 * 拆分前用户域代码全部按 40102 判定「未登录/令牌无效」（前端跳登录），
 * 拆分后语义不变，只是码值来源从 UserResultCode 上移到 CommonResultCode。
 */
public final class CurrentLoginUser {

    private CurrentLoginUser() {
    }

    /**
     * @return 当前请求的登录人；匿名请求（网关未注入头）时返回 null
     */
    public static LoginUser get() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            return (LoginUser) attrs.getRequest().getAttribute(LoginUser.REQUEST_ATTR);
        }
        return null;
    }

    /**
     * @return 当前请求的登录人，必定非空
     * @throws BusinessException 当前请求未经认证时（CommonResultCode.TOKEN_INVALID 40102）
     */
    public static LoginUser require() {
        LoginUser user = get();
        if (user == null) {
            throw new BusinessException(CommonResultCode.TOKEN_INVALID);
        }
        return user;
    }
}
