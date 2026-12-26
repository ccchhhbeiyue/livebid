package com.chaos.livebid.auth.token;

/**
 * 从令牌中解析出的「当前登录人」，请求作用域内有效（阶段4 从 livebid-user 迁入共享认证库）。
 * <p>
 * 【为什么只有 userId 和 role】
 * 与令牌 claims 一一对应：鉴权与归属校验只需要「是谁」和「什么角色」。
 * 展示信息（昵称等）要用时查库或查缓存，不放进令牌、也不放进这里 ——
 * 每多一个字段就多一份「会过期的副本」。
 * <p>
 * 【为什么是 record】
 * 认证信息在请求内只读；不可变类型让「验签完之后没人能改它」
 * 成为类型层面的保证，而不是靠纪律。
 */
public record LoginUser(Long userId, Integer role) {

    /**
     * 存放本对象的请求属性键。
     * <p>
     * 阶段4 链路：网关验签通过后把 userId/role 写进 {@code X-User-Id}/{@code X-User-Role}
     * 请求头 → 各业务服务的 UserHeaderFilter 读头后塞回本请求属性 → CurrentLoginUser 取用。
     * 用请求属性而不是 ThreadLocal：请求属性的生命周期天然等于一次请求，
     * 请求结束自动消亡；ThreadLocal 在线程池下漏清一次就是串号事故。
     */
    public static final String REQUEST_ATTR = "livebid.loginUser";
}
