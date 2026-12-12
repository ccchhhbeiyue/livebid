package com.chaos.livebid.auction.redis;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 出价排名的读取门面（1-4）。
 * <p>
 * 与 {@link BidHotStateStore} 分开而不是塞进去：那边管"竞拍进行中的权威状态"
 * （写为主、强绑 Redis Function），这里管"排名快照的只读查询"。
 * 读写分离后，查询侧可以用 Spring Data Redis 的高层 ZSet API，
 * 不必像写侧那样绕到 Lettuce 原生命令。
 * <p>
 * 【为什么用高层 API 而不是 Lettuce 原生】
 * 写侧用原生是因为 Redis Function 没有高层抽象可用；ZSet 有，
 * 用现成的更短也更不容易写错参数顺序。
 */
@Component
public class BidRankStore {

    private final StringRedisTemplate stringRedisTemplate;

    public BidRankStore(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 取某拍品出价排名前 N 名，按出价金额降序。
     * <p>
     * 【为什么用 ZREVRANGE 而不是 ZRANGE + 倒序】
     * 排名天然是"价高者在前"，让 Redis 直接按降序返回，
     * 省掉应用层一次反转，也避免调用方误以为返回的是升序。
     * <p>
     * 【为什么这里不做"不存在的拍品"判断】
     * 排名键不存在（未开拍 / 无人出价 / 已清理）时 ZREVRANGE 返回空集，
     * 与"拍品不存在"在 Redis 侧无法区分也不需要区分 ——
     * 区分它们是 service 层的事（那里才有拍品表）。
     * <p>
     * 【为什么 topN 的上界由调用方保证】
     * 这里不做兜底裁剪：悄悄把调用方要 1000 名截成 100 名，
     * 等于让"排行榜只有前 100"这个假设在存储层被无声地固化。
     * 上界是接口契约，写在 controller 的校验注解上。
     *
     * @param goodsId 拍品 ID
     * @param topN    取前几名，调用方保证 ≥ 1
     * @return 降序排列的排名条目，键不存在时为空列表，永不为 null
     */
    public List<BidRankEntry> top(Long goodsId, int topN) {
        return read(goodsId, 1, topN);
    }

    /**
     * 取名次区间 {@code [from, to]}（1 起，含两端），按出价金额降序（1-5 推送用）。
     * <p>
     * 【为什么区间可能比请求的短】
     * 榜单总人数不足 to 时 ZREVRANGE 只返回到最后一个成员。
     * 这里<b>不</b>把实际长度补齐成 to - from + 1：让调用方拿真实条数，
     * 它才能把 diff 的区间右端收缩到实际位置，而不是给前端一个空尾巴。
     *
     * @param goodsId 拍品 ID
     * @param from    起始名次（1 起）
     * @param to      结束名次（1 起，含）
     * @return 降序排列的条目；区间为空或榜单为空时返回空列表
     */
    public List<BidRankEntry> range(Long goodsId, int from, int to) {
        if (from < 1 || to < from) {
            return List.of();
        }
        return read(goodsId, from, to);
    }

    private List<BidRankEntry> read(Long goodsId, int from, int to) {
        Set<ZSetOperations.TypedTuple<String>> tuples = stringRedisTemplate.opsForZSet()
                .reverseRangeWithScores(BidRedisKeys.rankKey(goodsId), from - 1L, to - 1L);
        if (tuples == null || tuples.isEmpty()) {
            return List.of();
        }
        // Spring Data Redis 返回 LinkedHashSet 且保持 ZREVRANGE 的顺序，
        // 所以这里可以按迭代顺序直接当排名用。
        List<BidRankEntry> entries = new ArrayList<>(tuples.size());
        for (ZSetOperations.TypedTuple<String> tuple : tuples) {
            String member = tuple.getValue();
            Double score = tuple.getScore();
            if (member == null || score == null) {
                continue;
            }
            // score 写入时就是整数分（Lua 的 bidFen），double 精确表示，
            // longValue 不会截断出错误金额 —— 与 MoneyUtils.toFen 用 longValueExact
            // 的严谨程度不同，这里刻意宽松：只读展示路径不值得为脏数据抛 500。
            entries.add(new BidRankEntry(Long.parseLong(member), score.longValue()));
        }
        return entries;
    }
}
