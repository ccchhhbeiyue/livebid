package com.chaos.livebid.auction.entity;

import com.chaos.livebid.auction.redis.BidRedisKeys;

/**
 * {@code bid_record.reject_reason} 列的取值：出价被拒的原因（b4）。
 * <p>
 * 【为什么是枚举，而不是散落的字符串常量】
 * 这个值要落进 DB 的字符串列。用枚举的 {@code name()} 落库，既免去手写字符串的拼写错误，
 * 又让「当前到底有哪些拒绝原因」在这个类里一次穷举——新增拒绝码时这里会立刻提醒你补齐映射。
 * <p>
 * 【为什么只有三个】
 * 枚举值与 Lua 出价函数的三个拒绝码一一对应（见 {@link BidRedisKeys} 的 CODE_* 常量）。
 * DDL 注释里还预留了另外两个值，<b>当前都不会被写入</b>，说明如下：
 * <ul>
 *   <li>{@code STEP_INVALID}：建模时设想「出价须为加价幅度的整数倍」，但 Lua 现在只校验
 *       {@code bid >= price + step}、不要求整倍数——是否加这条是业务规则变更，不在 b4「归因与落库」范围内。</li>
 *   <li>{@code DUPLICATE}：重复请求（40908）<b>不落库</b>——该 requestId 已被首次请求占用，
 *       再插会撞 {@code uk_request_id}，反而破坏幂等的 DB 防线。</li>
 * </ul>
 * 【为什么没有顺手把 DDL 注释改齐】
 * V1 migration 已应用，Flyway 会校验 checksum；改已应用 migration 的内容（哪怕只改注释）
 * 会让启动时的 Validate 失败。列本身是 {@code VARCHAR(32)}、无 DB 枚举约束，注释只是说明，
 * 所以差异记在这里，而不是去动已生效的 migration。
 */
public enum BidRejectReason {

    /** 出价低于「当前价 + 加价幅度」（对应 Lua 的 CODE_PRICE_TOO_LOW） */
    PRICE_TOO_LOW,

    /**
     * 拍品不在竞拍中：热态 key 不存在，且 DB 未落锤——即未开拍、已取消，或热态丢失
     * （对应 Lua 的 CODE_STATUS_NOT_ALLOW）。
     */
    STATUS_NOT_ALLOW,

    /**
     * 本场已结束：热态仍在但已过结束时刻（Lua 的 CODE_ENDED），
     * 或拍品已落锤——结算中/已成交/已流拍（1-6 起由 service 按 DB status 归到这一支）。
     */
    ENDED;

    /**
     * 把 Lua 的拒绝码映射成落库的拒绝原因。
     * <p>
     * default 抛 {@link IllegalStateException}：出现未知码是 Lua 与 Java 的契约漂移，
     * 属程序错误，必须炸出来而非静默——与 {@code BidServiceImpl.rejectException} 的处理一致。
     *
     * @param luaCode Lua 返回的拒绝码（{@link BidRedisKeys} 的 CODE_* 常量）
     * @return 对应的拒绝原因
     */
    public static BidRejectReason fromLuaCode(int luaCode) {
        return switch (luaCode) {
            case BidRedisKeys.CODE_PRICE_TOO_LOW -> PRICE_TOO_LOW;
            case BidRedisKeys.CODE_STATUS_NOT_ALLOW -> STATUS_NOT_ALLOW;
            case BidRedisKeys.CODE_ENDED -> ENDED;
            default -> throw new IllegalStateException("未知的出价拒绝码，无法映射 reject_reason：" + luaCode);
        };
    }
}
