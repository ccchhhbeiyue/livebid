package com.chaos.livebid.auction.redis;

/**
 * 一件拍品竞拍热态的一次性快照（2-1）。
 * <p>
 * 【为什么需要它】
 * 新规则的"确认期"（最后一手 + 5s 静默后进入 5s 确认倒计时）由前端按 endMillis 推算，
 * 但中途进房/刷新的人手里只有 DB 冷快照（开拍价、开拍时写的 planned_end_time），
 * 与 Redis 里的真实热态差得很远。这个快照就是 {@code GET /goods/{id}/live} 的数据来源：
 * 让任何一个新进房的人也能看到当前价、领先者、真实结束时刻与规则时长。
 * <p>
 * 【为什么 topUserId 可空】
 * 还没人出价时热态里没有 topUserId 字段 —— null 就是"尚无领先者"，
 * 是确认期推算的前提（无人出价只有首手窗口，不存在确认期）。
 *
 * @param priceFen     当前最高价（分）
 * @param stepFen      加价步长（分）
 * @param endMillis    当前结束时刻（epoch 毫秒）
 * @param count        有效出价次数
 * @param topUserId    当前最高出价人；无人出价时为 null
 * @param quietMillis  静默窗口（毫秒）
 * @param confirmMillis 确认窗口（毫秒）
 */
public record GoodsHotSnapshot(long priceFen,
                               long stepFen,
                               long endMillis,
                               int count,
                               Long topUserId,
                               long quietMillis,
                               long confirmMillis) {
}
