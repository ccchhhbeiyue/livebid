package com.chaos.livebid.auction.redis;

import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.sync.RedisCommands;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 竞拍热态在 Redis 里的读写门面（b2）。
 * <p>
 * 【为什么要这一层，而不是让 service 直接操作 RedisTemplate】
 * 出价链路对 Redis 的用法很"原生"（HMSET 播种、FCALL 调函数、按位置解析返回数组），
 * 这些细节属于"如何把竞拍热态存进 Redis"，不该渗进业务编排（BidServiceImpl 只该说
 * "播种这个拍品""对这件拍品出价"）。把它们封在一个门面里，业务层读起来是意图，
 * 存储细节（键名、字段名、Lettuce 命令、返回数组下标）只有这一个类知道。
 * <p>
 * 【seed 与 bid 的失败处理为何不同】
 * seed 由"开拍"在 DB 事务提交后调用：DB 已提交是既成事实，Redis 播种失败不该、也无法
 * 回滚它——热态可由 DB + bid_record 重放重建（灾难恢复路径），所以 seed 内部吞掉异常只告警。
 * bid 是出价主链路：Redis 就是竞拍中的权威，它不可用时出价本就该失败，异常向上抛，
 * 由全局处理器兜底（生产化的降级留待 b5/后续，不在最小闭环里过度设计）。
 */
@Component
public class BidHotStateStore {

    private static final Logger log = LoggerFactory.getLogger(BidHotStateStore.class);

    private final StringRedisTemplate stringRedisTemplate;

    public BidHotStateStore(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 开拍时播种一件拍品的竞拍热态（2-1 新规则）：price/step 单位分、endMillis 为首手窗口截止时刻、
     * count=0，以及静默/确认两段规则时长（出价后每手重置结束时刻的模型靠它们计算）。
     * <p>
     * 先 DEL 再 HMSET：开播是"从干净状态起算"，若上次异常残留了同键（例如未落锤就重启），
     * 直接覆盖字段会留下脏的 topUserId 等旧值。DEL + HMSET 保证热态只反映本次开播。
     * <p>
     * 【规则时长为何在这里播种（2-1）】
     * Lua 只能读 Redis、读不到应用配置；且静默/确认时长与加价校验一样属于"平台规则"，
     * 绝不能由调用方传入——能传就能无限续命。所以开拍时一次性写进热态，Lua 自己读。
     * <p>
     * 失败只告警不抛：调用方（开拍）的 DB 事务已提交，播种失败靠流水重放补偿（见类注释）。
     */
    public void seed(Long goodsId, long startPriceFen, long stepPriceFen, long endMillis,
                     long quietMillis, long confirmMillis) {
        byte[] key = utf8(BidRedisKeys.goodsState(goodsId));
        byte[] rankKey = utf8(BidRedisKeys.rankKey(goodsId));
        try {
            stringRedisTemplate.execute((RedisCallback<Object>) connection -> {
                RedisCommands<byte[], byte[]> cmd = LettuceNative.sync(connection);
                cmd.del(key);
                // 排名同样"从干净状态起算"：上一次开播若异常未落锤，残留的排名会把
                // 根本没参与本次竞拍的人排进来。清空后由出价函数逐条重建。
                cmd.del(rankKey);
                Map<byte[], byte[]> state = new HashMap<>();
                state.put(utf8(BidRedisKeys.FIELD_PRICE), utf8(Long.toString(startPriceFen)));
                state.put(utf8(BidRedisKeys.FIELD_STEP), utf8(Long.toString(stepPriceFen)));
                state.put(utf8(BidRedisKeys.FIELD_END_MILLIS), utf8(Long.toString(endMillis)));
                state.put(utf8(BidRedisKeys.FIELD_COUNT), utf8("0"));
                state.put(utf8(BidRedisKeys.FIELD_QUIET_MILLIS), utf8(Long.toString(quietMillis)));
                state.put(utf8(BidRedisKeys.FIELD_CONFIRM_MILLIS), utf8(Long.toString(confirmMillis)));
                cmd.hmset(key, state);
                return null;
            });
            log.info("竞拍热态已播种 goodsId={}, 起拍={}分, 步长={}分, 首手截止epochMillis={}, 静默窗口={}ms, 确认窗口={}ms",
                    goodsId, startPriceFen, stepPriceFen, endMillis, quietMillis, confirmMillis);
        } catch (Exception e) {
            log.error("竞拍热态播种失败 goodsId={}，该拍品暂不可出价（热态可由 bid_record 重放重建）：{}",
                    goodsId, e.getMessage());
        }
    }

    /**
     * 读取一件拍品的竞拍热态快照（2-1）：{@code GET /goods/{id}/live} 的数据源。
     * 热态不存在（未开拍 / 已落锤）或字段残缺（旧规则播种）返回 null。
     * <p>
     * 【为什么用 HGETALL 整取而不是字段逐个 HGET】
     * 逐个 HGET 之间会被别的出价插队，拼出的"价格是新的、结束时刻是旧的"快照没有意义；
     * HGETALL 在单条命令内原子返回整组字段，与出价/落锤的整组语义一致。
     */
    public GoodsHotSnapshot snapshot(Long goodsId) {
        Map<Object, Object> raw = stringRedisTemplate.opsForHash().entries(BidRedisKeys.goodsState(goodsId));
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Long price = parseLong(raw.get(BidRedisKeys.FIELD_PRICE));
        Long step = parseLong(raw.get(BidRedisKeys.FIELD_STEP));
        Long end = parseLong(raw.get(BidRedisKeys.FIELD_END_MILLIS));
        Long quiet = parseLong(raw.get(BidRedisKeys.FIELD_QUIET_MILLIS));
        Long confirm = parseLong(raw.get(BidRedisKeys.FIELD_CONFIRM_MILLIS));
        if (price == null || step == null || end == null || quiet == null || confirm == null) {
            return null;
        }
        Long count = parseLong(raw.get(BidRedisKeys.FIELD_COUNT));
        Long topUserId = parseLong(raw.get(BidRedisKeys.FIELD_TOP_USER_ID));
        return new GoodsHotSnapshot(price, step, end, count == null ? 0 : count.intValue(),
                topUserId, quiet, confirm);
    }

    private static Long parseLong(Object o) {
        if (o == null) {
            return null;
        }
        String s = o.toString();
        return s.isEmpty() ? null : Long.valueOf(s);
    }

    /**
     * 对一件拍品出价：FCALL bid，原子完成"竞拍中?→未过期?→加价够?→推进热态"。
     *
     * @param bidFen    本次出价金额（分）
     * @param userId    出价人
     * @param nowMillis 服务端受理时刻（epoch 毫秒）
     * @return 解析后的结果；{@link BidOutcome#isOk()} 为真表示出价被接受并推进
     */
    public BidOutcome bid(Long goodsId, long bidFen, Long userId, long nowMillis) {
        byte[] key = utf8(BidRedisKeys.goodsState(goodsId));
        byte[] rankKey = utf8(BidRedisKeys.rankKey(goodsId));
        return stringRedisTemplate.execute((RedisCallback<BidOutcome>) connection -> {
            RedisCommands<byte[], byte[]> cmd = LettuceNative.sync(connection);
            List<Object> raw = cmd.fcall(BidRedisKeys.FUNCTION_BID, ScriptOutputType.MULTI,
                    new byte[][]{key, rankKey},
                    new byte[][]{
                            utf8(Long.toString(bidFen)),
                            utf8(Long.toString(userId)),
                            utf8(Long.toString(nowMillis))
                    });
            return parse(raw);
        });
    }

    /**
     * 把 Lua 的位置数组翻译成 {@link BidOutcome}。
     * 成功 {OK, prev, new, count, now, end, prevRank, newRank}；拒绝 {code, current}。
     * 下标语义只在此处出现一次。
     */
    private BidOutcome parse(List<Object> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalStateException("出价函数返回空数组，FCALL 链路异常");
        }
        int code = ((Number) raw.get(0)).intValue();
        if (code == BidRedisKeys.CODE_OK) {
            long prev = num(raw.get(1));
            long next = num(raw.get(2));
            long count = num(raw.get(3));
            long now = raw.size() > 4 ? num(raw.get(4)) : 0L;
            long end = raw.size() > 5 ? num(raw.get(5)) : 0L;
            // 名次是 1-5 才加的两位：老版本的 Lua 不返回它们，缺位时当"不在榜"处理，
            // 而不是抛异常 —— 热态里正在竞拍的拍品不能因为应用滚动升级而突然不可出价。
            int prevRank = raw.size() > 6 ? (int) num(raw.get(6)) : -1;
            int newRank = raw.size() > 7 ? (int) num(raw.get(7)) : -1;
            return new BidOutcome(code, prev, next, count, now, end, prevRank, newRank);
        }
        long current = raw.size() > 1 ? num(raw.get(1)) : 0L;
        return new BidOutcome(code, current, 0L, 0L, 0L, 0L, -1, -1);
    }

    /**
     * 对一件拍品做落锤判定：FCALL settle，到期则原子冻结（删热态键）并取回结算快照（1-6）。
     * <p>
     * 【为什么判定不能提到 Java 侧】
     * 落锤与出价是一对互斥判定，拆开就有一货卖两人的窗口。
     * 这里与 {@link #bid} 调用的是同一个函数库里的两个函数，共享 Redis 单线程的串行化保证。
     * <p>
     * 【为什么冻结后不靠 DB 状态拦出价】
     * 出价函数第一件事就是 EXISTS 热态键，删除即"不再接受出价"，
     * 不需要往热态里加一个两边都要读的"已结算"标记字段。
     *
     * @param goodsId        拍品
     * @param nowMillis      判定时刻，必须与出价用同一时钟源
     * @param rankTtlSeconds 排名键保留秒数，<=0 表示不设过期
     * @return 三态之一，见 {@link SettleOutcome}
     */
    public SettleOutcome settle(Long goodsId, long nowMillis, long rankTtlSeconds) {
        byte[] key = utf8(BidRedisKeys.goodsState(goodsId));
        byte[] rankKey = utf8(BidRedisKeys.rankKey(goodsId));
        return stringRedisTemplate.execute((RedisCallback<SettleOutcome>) connection -> {
            RedisCommands<byte[], byte[]> cmd = LettuceNative.sync(connection);
            List<Object> raw = cmd.fcall(BidRedisKeys.FUNCTION_SETTLE, ScriptOutputType.MULTI,
                    new byte[][]{key, rankKey},
                    new byte[][]{
                            utf8(Long.toString(nowMillis)),
                            utf8(Long.toString(rankTtlSeconds))
                    });
            return parseSettle(raw);
        });
    }

    /**
     * 把落锤函数的位置数组翻译成 {@link SettleOutcome}。下标语义只在此处出现一次。
     * <p>
     * 【为什么未知码要抛异常而不是当成"未到期"或"不存在"】
     * 出现未知码只可能是 Lua 与 Java 的契约漂移（应用与函数库版本不一致）。
     * 静默当成某种已知情形会让它伪装成业务现象，调度器就会拿一个错误的结论去写库。
     */
    private SettleOutcome parseSettle(List<Object> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalStateException("落锤函数返回空数组，FCALL 链路异常");
        }
        int code = ((Number) raw.get(0)).intValue();
        return switch (code) {
            case BidRedisKeys.CODE_SETTLE_OK -> new SettleOutcome(code,
                    num(raw.get(1)), parseUserId(raw.get(2)), (int) num(raw.get(3)),
                    num(raw.get(4)), (int) num(raw.get(5)), 0L);
            case BidRedisKeys.CODE_SETTLE_NOT_DUE -> new SettleOutcome(code, 0L, null, 0, 0L, 0, num(raw.get(1)));
            case BidRedisKeys.CODE_SETTLE_NOT_FOUND -> new SettleOutcome(code, 0L, null, 0, 0L, 0, 0L);
            default -> throw new IllegalStateException("落锤函数返回未知码 " + code + "，Lua 与 Java 契约漂移");
        };
    }

    /**
     * 最高出价人：Lua 返回字符串（空串表示无人出价），这里翻译成 null。
     * <p>
     * 【为什么 Lua 不直接返回 nil】Lua 数组里的 nil 会让返回数组在此处截断，后面的元素全丢。
     */
    private static Long parseUserId(Object o) {
        if (o == null) {
            return null;
        }
        String s = o instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : o.toString();
        return s.isEmpty() ? null : Long.valueOf(s);
    }

    private static long num(Object o) {
        return ((Number) o).longValue();
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
