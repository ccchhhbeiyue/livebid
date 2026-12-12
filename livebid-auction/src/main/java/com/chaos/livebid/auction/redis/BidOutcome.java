package com.chaos.livebid.auction.redis;

/**
 * 一次 FCALL bid 的结果封装（把 Lua 返回的紧凑整数数组翻译成一个有名字的 Java 值）。
 * <p>
 * 【为什么不让 service 直接读 List&lt;Object&gt;】
 * Lua 返回的是位置数组（{code, prev, new, count, now, end}），service 里写 {@code r.get(2)}
 * 既没有语义、又与 Lua 的返回顺序死死耦合。用 record 把"第几位是什么"固化成字段名，
 * 调用方读 {@code outcome.newPriceFen()} 一目了然；将来 Lua 调整返回顺序，只改
 * {@link BidHotStateStore} 的解析一处。
 * <p>
 * 【成功与拒绝的字段复用】
 * 成功时 prevPriceFen/newPriceFen/count/nowMillis/endMillis 均有效；
 * 拒绝时 Lua 只回带"当前价"，落在数组第 2 位（与成功的 prevPriceFen 同一位置），
 * 用 {@link #currentPriceFen()} 读取——它本质就是"出价被拒时的当前价"，供组装提示语。
 * <p>
 * 【为什么把 endMillis 一并带回（b6）】
 * 防绝杀顺延会改结束时刻，前端倒计时必须知道新值；不返回的话顺延对用户不可见，
 * 功能等于没做。未顺延时它就是原结束时刻，前端拿到即可直接用。
 * <p>
 * 【为什么带上出价前后的名次（1-5）】
 * 推送排名增量 diff 需要"谁从第几升到第几"。这两个值只能由 Lua 在同一个原子操作里读：
 * Java 侧"先 FCALL 再查名次"之间会被别的出价插队，算出的变化区间就会把不该动的人算进来。
 * 拒绝时两个名次都无意义，统一置 -1。
 */
public record BidOutcome(int code, long prevPriceFen, long newPriceFen, long count,
                         long nowMillis, long endMillis, int prevRank, int newRank) {

    /** 出价是否被接受 */
    public boolean isOk() {
        return code == BidRedisKeys.CODE_OK;
    }

    /** 拒绝时的当前价（分）。成功时无意义。 */
    public long currentPriceFen() {
        return prevPriceFen;
    }
}
