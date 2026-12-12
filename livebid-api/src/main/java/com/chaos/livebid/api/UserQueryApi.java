package com.chaos.livebid.api;

import java.util.Collection;
import java.util.Map;

/**
 * 跨域契约：查询用户展示信息。user 域实现，其他业务域注入使用。
 * <p>
 * 与 {@link RoomQueryApi} 同一个模式：契约立在 api（只依赖 common、零实现），
 * 数据的主人提供实现，运行期由 app 的组件扫描装配，阶段4 一对一换 Feign Client。
 * <p>
 * 【为什么是批量而不是单个】
 * 真实调用方是出价排行榜（1-4）：一次要前 N 名出价人的昵称。
 * 若只提供"按单个 ID 查昵称"，排行榜就得循环 N 次 —— 现在是 N 次 DB 往返，
 * 阶段4 拆服务后变成 N 次跨网络 RPC。批量让调用方恒定一次调用。
 * <p>
 * 【为什么只返回昵称，不返回 UserBrief 之类的宽对象】
 * 契约暴露调用方真正需要的最小语义（与 RoomQueryApi 同一个纪律）。
 * 排行榜只用到昵称；把 avatar / credit / phone 一并放出去，
 * 等于让 auction 域在编译期就与 user 域的字段定义耦合 ——
 * user 域加删字段会牵动所有跨域调用方。
 * <p>
 * 【为什么不承诺"查不到就报错"】
 * 排行榜是展示型数据：某个 ID 查不到（脏数据、极小概率的账号缺失）时，
 * 让整个排行榜接口 500 是最坏的结果。缺失的 ID 不出现在返回的 Map 里，
 * 由调用方自行兜底成占位昵称 —— 契约的失败方向必须是"降级"而不是"抛错"。
 */
public interface UserQueryApi {

    /**
     * 按用户 ID 批量查展示昵称。
     * <p>
     * 返回 {@code userId -> nickname} 映射，只包含确实查到的用户；
     * 查不到的 ID 不出现在 Map 里（不是抛异常，也不返回 null 值）。
     * <p>
     * 入参为空集合时直接返回空 Map，不触达 DB：
     * MyBatis 的 {@code IN ()} 是语法错误，调用方少传一个元素就 500 是不可接受的脆弱性。
     *
     * @param userIds 用户 ID 集合，允许为空
     * @return 昵称映射，永不为 null
     */
    Map<Long, String> findNicknamesByIds(Collection<Long> userIds);
}
