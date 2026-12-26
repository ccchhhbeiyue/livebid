package com.chaos.livebid.auction.dto;

import java.math.BigDecimal;

/**
 * 拍品竞拍热态快照（2-1）。
 * <p>
 * 【为什么需要这个接口，而不是只靠 WebSocket 推送】
 * 新规则的"确认期"（最后一手 + 静默窗口后进入确认倒计时）由前端按 endTimeMillis 本地推算；
 * 但中途进房、刷新页面的人手里只有商品列表的冷快照（开拍价与开拍时写的 planned_end_time），
 * 看不到当前价、领先者与真实的结束时刻。本 VO 是 {@code GET /goods/{id}/live} 的响应：
 * 让任何一个后到的人也能立刻对齐热态、算出自己看到的倒计时。
 * <p>
 * 【phase 为什么由服务端算好，而不是让前端判断】
 * 判定规则依赖 quietMillis/confirmMillis 与 endTimeMillis 的服务端时钟对齐；
 * "现在是否已进入确认期"是竞拍规则的语义，只有服务端手里有权威的 now 与热态，
 * 前端只负责按 phase 展示与倒数。
 *
 * @param running       热态是否存在（false 表示未开拍 / 已落锤 / 热态丢失，只有一个状态为真）
 * @param currentPrice  当前最高价（元）；running=false 时为 null
 * @param bidCount      累计有效出价次数；running=false 时为 null
 * @param endTimeMillis 当前结束时刻（epoch 毫秒）；running=false 时为 null
 * @param topUserId     当前最高出价人；无人出价或 running=false 时为 null
 * @param phase         竞拍阶段，见 {@link #PHASE_WAITING_FIRST_BID} 等常量；running=false 时为 null
 * @param quietMillis   静默窗口（毫秒）：最后一手出价后的等待期，期间加价会再次重置
 * @param confirmMillis 确认窗口（毫秒）：静默期满后的成交倒计时长度
 * @param serverTimeMillis 服务端生成快照的时刻（epoch 毫秒，3-1 时钟对齐）：
 *                         前端拿它校准本机时钟偏移，使倒计时以服务端时钟为准（不受观众本机时间不准影响）
 */
public record GoodsLiveVO(boolean running,
                          BigDecimal currentPrice,
                          Integer bidCount,
                          Long endTimeMillis,
                          Long topUserId,
                          String phase,
                          long quietMillis,
                          long confirmMillis,
                          long serverTimeMillis) {

    /** 首手窗口：开拍后尚无人出价，本手之前到期即流拍 */
    public static final String PHASE_WAITING_FIRST_BID = "waiting_first_bid";

    /** 静默期：已有人出价且尚未进入确认期，倒计时走完（endMillis）即成交 */
    public static final String PHASE_QUIET = "quiet";

    /** 确认期：静默期满无人加价，前端提示「N 秒后商品将被 xxx 获取」并倒数 confirmMillis */
    public static final String PHASE_CLOSING = "closing";
}
