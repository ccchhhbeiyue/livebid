package com.chaos.livebid.auction.redis;

/**
 * 排名 ZSet 里的一条记录（1-4）：某个出价人在该拍品的最高出价。
 * <p>
 * 【为什么不让上层直接消费 Spring 的 TypedTuple】
 * {@code ZSetOperations.TypedTuple} 是 Spring Data Redis 的类型，
 * 让它流进 service 层等于把"数据来自 Redis ZSet、score 是 double"这个存储细节
 * 泄漏到业务代码里 —— 将来换存储或换客户端时，上层全部要跟着改。
 * 这里转成 {@code long} 分的纯值对象，Redis 的痕迹止步于 {@link BidRankStore}。
 *
 * @param userId   出价人 ID
 * @param priceFen 该用户在本拍品的最高出价，单位分
 */
public record BidRankEntry(long userId, long priceFen) {
}
