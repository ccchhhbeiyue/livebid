package com.chaos.livebid.api;

/**
 * 服务间可信请求头契约（阶段4）。
 * <p>
 * 【为什么单独立一个常量类】
 * 这三个头名是网关 → 业务服务、Feign → 内部接口之间的<b>协议契约</b>：
 *   网关验签通过后注入 {@link #USER_ID} / {@link #USER_ROLE} 给业务服务；
 *   Feign 调 {@code /internal/**} 时带 {@link #INTERNAL_TOKEN}。
 * 生产端（livebid-gateway / livebid-remote）与消费端（livebid-web-support 的过滤器）
 * 必须拼写一致 —— 写成三处字面量，改一处忘两处就是"处处 40102"的静默故障。
 * <p>
 * 【信任边界】
 * 业务服务只在「网关是唯一入口」的前提下信任这两个头：网关会先移除客户端
 * 伪造的 X-User-Id / X-User-Role / X-Internal-Token 再注入可信值；
 * 服务端口（8081+）不应直接对公网暴露。
 */
public final class TrustedHeaders {

    private TrustedHeaders() {
    }

    /** 网关验签通过后注入：登录人 userId（JWT sub） */
    public static final String USER_ID = "X-User-Id";

    /** 网关验签通过后注入：登录人角色（JWT role claim） */
    public static final String USER_ROLE = "X-User-Role";

    /** Feign 调 /internal/** 时携带的内部调用令牌（服务侧 InternalTokenFilter 校验） */
    public static final String INTERNAL_TOKEN = "X-Internal-Token";
}
