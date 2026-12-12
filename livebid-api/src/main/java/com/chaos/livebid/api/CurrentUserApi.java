package com.chaos.livebid.api;

/**
 * 跨域取「当前登录人」的契约。
 * <p>
 * 【为什么是接口而不是让 auction 自己读请求属性】
 * 「调用者是谁」由认证层（user 域的 JWT 过滤器）写进请求属性，解读它是 user 域的职责。
 * auction 若自己去 RequestContextHolder 里掏，就得知道 user 域的 LoginUser 类型与属性键 ——
 * 那等于把两个域焊死。改为依赖本接口：auction 只认契约，运行期由 livebid-app
 * 把 user 域的实现注入进来。这正是 api 模块存在的理由（见 package-info）。
 * <p>
 * 【为什么只暴露 require()，不暴露可空的 get()】
 * api 的硬规则之一是「只放跨域才需要的东西」。当前唯一的跨域调用方是拍品写操作，
 * 它们必然在鉴权之后，匿名即非法 —— 只需要 require()。
 * 将来若出现「游客也能做某事」的跨域场景，再补 get()，不预留用不到的方法。
 * <p>
 * 【阶段4 的兑现】拆微服务时本接口一对一换成 Feign Client，
 * 或改为从网关透传的身份头解析，auction 的业务代码不动。
 */
public interface CurrentUserApi {

    /**
     * 取当前请求的登录人，必定非空。
     *
     * @throws com.chaos.livebid.common.exception.BusinessException 当前请求未经认证时（401）
     */
    CurrentUser require();
}