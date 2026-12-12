package com.chaos.livebid.api;

/**
 * 跨域传递的「当前登录人」。
 * <p>
 * 【为什么要在 api 里另立一个类型，而不复用 user 域的 LoginUser】
 * 业务模块之间禁止互相依赖（auction 不能 import user 的类），否则边界会烂掉、
 * 阶段4 拆分时要手工解耦每一处。LoginUser 住在 user 域，auction 看不见它；
 * 于是把「是谁、什么角色」这份跨域都需要的最小信息，以 DTO 的形式立在契约层。
 * user 域的实现负责把 LoginUser 适配成本类型（见 CurrentUserApiImpl）。
 * <p>
 * 【为什么只有 userId 和 role】
 * 与令牌 claims 一一对应：鉴权与归属校验只需要「是谁」和「什么角色」。
 * 昵称等展示信息要用时查库，不放进这里 —— 每多一个字段就多一份会过期的副本。
 * <p>
 * 【为什么是 record】
 * 认证信息在请求内只读；不可让任何下游改它，是类型层面的保证而非靠纪律。
 * <p>
 * 【本类型永不作为响应体】
 * 它只在服务端内部跨域传递，绝不出现在任何 @ResponseBody 里。
 * 所以下面的 isAudience()/isOperator() 辅助判定不会被 Jackson 当成 JSON 属性泄露给客户端
 * （统一返回体上新增 public getter 会静默改变响应契约，那条教训只针对会被序列化的类型）。
 */
public record CurrentUser(Long userId, Integer role) {

    /**
     * 角色取值。唯一权威定义处，与 V1__init_schema.sql 的 user_account.role 注释同源：
     * 0 观众、1 商家、2 运营。跨域业务鉴权一律引用这里的常量，不再各处写裸数字。
     */
    public static final int ROLE_AUDIENCE = 0;
    public static final int ROLE_SELLER = 1;
    public static final int ROLE_OPERATOR = 2;

    /**
     * 观众（含 role 缺失的异常令牌）：只读，不能参与任何写操作。
     * 把 null 也归入观众，是「失败方向安全」—— 角色不明时按最小权限处置。
     */
    public boolean isAudience() {
        return role == null || role == ROLE_AUDIENCE;
    }

    /** 运营：平台审核方，可下架任何拍品，但不能替商家改内容（改价是商家的经营决策）。 */
    public boolean isOperator() {
        return role != null && role == ROLE_OPERATOR;
    }
}