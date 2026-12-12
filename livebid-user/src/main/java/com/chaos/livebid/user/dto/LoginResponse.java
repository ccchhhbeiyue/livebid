package com.chaos.livebid.user.dto;

import lombok.Data;

/**
 * 登录成功响应。
 * <p>
 * 【为什么回 expiresInSeconds 而不是让前端自己解 token】
 * 前端需要倒计时知道何时引导重新登录。让它 base64 解 payload 读 exp 也能做到，
 * 但那样后端契约细节（claim 的名字、结构）就渗进了前端逻辑 ——
 * 将来 claim 改名等于前后端同时改。回传一个显式字段，契约留在响应 schema 里。
 * <p>
 * 【为什么带用户摘要而不是只回 token】
 * 登录成功后前端立刻要渲染头像区/角色入口，只回 token 会逼它再发一次
 * "查我自己"的请求。摘要四字段都是登录这一刻的真相，不存在过期副本问题
 * （nickname 若之后被改，下次登录自然刷新；页面内的展示滞后是可接受的）。
 */
@Data
public class LoginResponse {

    /** 紧凑序列化的 JWT。 */
    private String accessToken;

    /** 固定 Bearer。前端原样拼：{@code Authorization: Bearer <accessToken>}。 */
    private String tokenType;

    /** 令牌剩余有效期秒数（签发时刻的 TTL）。 */
    private long expiresInSeconds;

    private Long userId;

    private String username;

    private String nickname;

    /** 0观众 1商家 2运营，前端按它决定进哪个端。 */
    private Integer role;
}
