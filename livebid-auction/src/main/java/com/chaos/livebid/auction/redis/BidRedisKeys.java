package com.chaos.livebid.auction.redis;

/**
 * 出价 Redis 侧的键名、hash 字段名与返回码常量。
 * <p>
 * 这是 Java 与 {@code redis/bid_functions.lua} 之间的契约：两处的字符串必须逐字一致，
 * 任何一边改了另一边不改，故障是静默的（Lua 读不到字段得到 nil，或 Java 解析错返回码）。
 * 把它们集中到一个类里，是为了让"改键名"只有一个地方可改，减少两侧漂移的机会。
 * <p>
 * 常量而非枚举：这些值是跨语言（Java/Lua）边界的字面量协议，不是 Java 内部的类型状态，
 * 用 int/String 常量比枚举更贴合"它就是协议里的那个数字/字符串"这一事实。
 */
public final class BidRedisKeys {

    private BidRedisKeys() {
    }

    /** 出价函数库名（Lua 首行 {@code #!lua name=livebid}），也是 FUNCTION LIST 里查到的名字 */
    public static final String LIBRARY_NAME = "livebid";

    /** 出价函数名（Lua 里 register_function 的 function_name），FCALL 用它 */
    public static final String FUNCTION_BID = "bid";

    /** 落锤函数名（1-6），与出价函数同处一个函数库以共享单线程串行化保证 */
    public static final String FUNCTION_SETTLE = "settle";

    /** 竞拍热态 hash 的键前缀，完整键为 {@code bid:goods:{goodsId}} */
    private static final String GOODS_STATE_PREFIX = "bid:goods:";

    /** 幂等去重键前缀，完整键为 {@code bid:req:{requestId}}（b3 SETNX 快路径） */
    private static final String REQUEST_DEDUP_PREFIX = "bid:req:";

    /** 出价排名 ZSet 的键前缀，完整键为 {@code bid:rank:{goodsId}}（1-4） */
    private static final String RANK_PREFIX = "bid:rank:";

    /**
     * 幂等去重键 TTL（秒）。只需覆盖弱网重试窗口（秒级~分钟级），远短于任何竞拍时长；
     * 过期后即便重复请求迟到，仍有 DB 的 uk_request_id 兜底（双层防线的第二层）。
     */
    public static final long REQUEST_DEDUP_TTL_SECONDS = 300L;

    /**
     * 拍品竞拍热态 hash 的键。这个 hash 是竞拍进行中的权威数据，
     * 由"开拍"动作写入（price/step/endMillis/count），出价函数只读它做校验、写它推进价格。
     */
    public static String goodsState(Long goodsId) {
        return GOODS_STATE_PREFIX + goodsId;
    }

    /**
     * 幂等去重键，完整键为 {@code bid:req:{requestId}}（b3 双层防线的第一层）。
     * <p>
     * 与热态键分属不同键空间：热态是"拍品的竞拍状态"（随开拍/落锤存亡），
     * 去重键是"某次请求是否已受理"（固定 TTL 过期即弃）。两者的生命周期与语义都不同，
     * 不该混在一个键前缀下。
     */
    public static String requestDedup(String requestId) {
        return REQUEST_DEDUP_PREFIX + requestId;
    }

    /**
     * 出价排名 ZSet 的键，完整键为 {@code bid:rank:{goodsId}}（1-4）。
     * <p>
     * member = 出价人 ID，score = 该用户在本拍品的最高出价（分）。
     * 只存有效出价：被拒的出价不进排名。
     * <p>
     * 【将来若上 Redis Cluster】出价函数要同时读写热态键与排名键，而 Lua 要求
     * 所有 key 落在同一个 hash slot，否则直接报错。届时两个键名都要改成带 hash tag
     * 的形式（如 {@code bid:goods:{105}} 与 {@code bid:rank:{105}}）。现在单机不必改，
     * 但这个约束得先记在这里 —— 等拆集群时才发现，代价是一次全量改键名。
     */
    public static String rankKey(Long goodsId) {
        return RANK_PREFIX + goodsId;
    }

    // ===== hash 字段名（与 Lua 里 HGET/HSET 的字段逐字对应）=====

    /** 当前最高价，单位：分（整数） */
    public static final String FIELD_PRICE = "price";
    /** 加价步长，单位：分（整数） */
    public static final String FIELD_STEP = "step";
    /** 计划结束时刻，epoch 毫秒 */
    public static final String FIELD_END_MILLIS = "endMillis";
    /** 有效出价次数 */
    public static final String FIELD_COUNT = "count";
    /** 当前最高出价人 ID */
    public static final String FIELD_TOP_USER_ID = "topUserId";
    /** 最新有效出价时刻，epoch 毫秒（防绝杀顺延判定依据） */
    public static final String FIELD_TOP_BID_TIME_MILLIS = "topBidTimeMillis";
    /** 防绝杀保护窗口，epoch 毫秒；0 表示不顺延（b6） */
    public static final String FIELD_PROTECT_MILLIS = "protectMillis";
    /** 顺延封顶时刻，epoch 毫秒 = 原始结束时刻 + 最大顺延；endMillis 不得超过它（b6） */
    public static final String FIELD_MAX_END_MILLIS = "maxEndMillis";
    /** 顺延生效次数，落锤时回写 auction_goods.extend_count（1-6） */
    public static final String FIELD_EXTEND_COUNT = "extendCount";

    // ===== 出价函数返回码（与 Lua 里的 local 常量逐一对应）=====

    /** 出价成功，返回数组为 {OK, 出价前价分, 新价分, 新出价次数, 受理时刻, 顺延后的结束时刻} */
    public static final int CODE_OK = 0;
    /** 拍品不在竞拍中（热态 key 不存在：未开拍或已落锤清理） */
    public static final int CODE_STATUS_NOT_ALLOW = 1;
    /** 已过计划结束时间 */
    public static final int CODE_ENDED = 2;
    /** 出价低于 当前价 + 步长 */
    public static final int CODE_PRICE_TOO_LOW = 3;

    // ===== 落锤函数返回码（1-6，与 Lua 里的 SETTLE_* 逐一对应）=====
    // 刻意从 20 起跳而不是复用 0/1/2：两个函数共用一个常量池，
    // 若落锤成功也叫 0，读代码的人会误以为它与出价成功同义。

    /** 已到期并冻结，返回 { 20, 成交价分, 最高出价人, 出价次数, 最新出价时刻, 顺延次数 } */
    public static final int CODE_SETTLE_OK = 20;
    /** 未到期（多为防绝杀顺延推后），返回 { 21, 当前 endMillis } */
    public static final int CODE_SETTLE_NOT_DUE = 21;
    /** 热态不存在或字段残缺，无法判定，返回 { 22 } */
    public static final int CODE_SETTLE_NOT_FOUND = 22;
}
