package com.chaos.livebid.api;

import java.util.List;

/**
 * 排名增量 diff（1-4 收尾）：本次出价导致名次发生变化的<b>连续区间</b>快照。
 * <p>
 * 【为什么推区间而不是整榜】
 * 每次出价只有一段连续名次会变：出价人自己上移，原来排在他前面的人各降一位。
 * 推整榜等于每次都把 topN 全量重发一遍，洪峰期是几百 KB/s 的无谓流量；
 * 推区间则带宽与「名次变化幅度」成正比，而竞争越激烈价格涨得越快、
 * 名次变动越大 —— 也就是说 diff 在最需要它的时刻收益最小，
 * 这是本设计的诚实边界：它保证正确与省流量，但别指望它把洪峰期的流量压掉一个数量级。
 * <p>
 * 【为什么区间从 newRank 开始、到 oldRank 结束】
 * 出价人从 oldRank 升到 newRank（newRank &lt; oldRank）：
 * 区间 {@code [newRank, oldRank]} 内的名次全部重排，区间外一个都没动。
 * 出价人原本不在榜（oldRank = -1，等价于"在榜外"）：他插入到 newRank，
 * 则区间 {@code [newRank, topN]} 内的人各降一位。
 * <p>
 * 【前端怎么用】
 * 收到后用 entries 替换本地榜单的 {@code [from, to]} 这一段，再把尾部截断到 topN。
 * 不需要自己排序、不需要自己算名次 —— 名次由服务端算好，前端只做区间替换。
 *
 * @param from    区间起始名次（含，1-based）
 * @param to      区间结束名次（含，1-based）
 * @param entries 区间内按名次升序排列的条目，长度恒为 {@code to - from + 1}
 */
public record RankDiff(int from, int to, List<RankEntry> entries) {
}
