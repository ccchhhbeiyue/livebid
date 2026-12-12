package com.chaos.livebid.api;

import java.math.BigDecimal;

/**
 * 排名条目：跨域共享的载荷形状（1-4 排名 + 1-5 推送）。
 * <p>
 * 同一个类型同时服务两条出口：REST 排行榜接口的响应元素、
 * WebSocket 推送里 {@link RankDiff} 的元素。两者字段完全一致，
 * 就没有理由维护两套 —— 少一个类型就少一处会漂移的契约。
 * <p>
 * 【为什么带 userId 而不只给昵称】前端要用它判断"我排第几"，
 * 昵称会改、也可能重名，只有 ID 是稳定的身份标识。
 * <p>
 * 【为什么金额是 BigDecimal 元】对外契约用元，Redis/Lua 内部用整数分，
 * 换算只发生在 auction 域的 {@code MoneyUtils} 一处。
 *
 * @param rank     名次，从 1 开始
 * @param userId   出价人 ID
 * @param nickname 出价人昵称；查不到时为占位昵称
 * @param bidPrice 该用户在本拍品的最高出价，单位元
 */
public record RankEntry(int rank, long userId, String nickname, BigDecimal bidPrice) {
}
