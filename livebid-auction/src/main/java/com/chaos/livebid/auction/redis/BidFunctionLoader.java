package com.chaos.livebid.auction.redis;

import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.sync.RedisCommands;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;

/**
 * 启动时把出价函数库加载进 Redis，并自测一次 FCALL 链路（b1）。
 * <p>
 * 【为什么用 FUNCTION LOAD REPLACE，且在应用启动时做】
 * 出价校验以函数库形式常驻 Redis：随 RDB/AOF 持久化、随主从复制传播，重启与切主后仍在
 * （这是不用 EVALSHA 的原因，详见 bid_functions.lua 头注）。REPLACE 语义让"应用重启即重新
 * 加载最新版本"天然幂等——改了 Lua 重启就生效，不会因同名库已存在而报错。
 * <p>
 * 【为什么走 Lettuce 原生命令而不是 RedisTemplate 的高层 API】
 * Spring Data Redis 对 Redis Function（FUNCTION LOAD / FCALL）没有高层抽象，
 * 只能从连接里取出 Lettuce 原生 {@link RedisCommands} 执行。连接仍复用 Spring 管理的
 * 连接工厂（不另建），符合"运行期连接由 app 统一装配"的约定。
 * <p>
 * 【为什么带一段启动自测】
 * b1 的唯一目的就是验证"应用 ↔ Redis 函数库"这条链路真的通（Lettuce 版本、连接形态、
 * FCALL 编解码、Lua 逻辑都对）。与其等 b2 写出价 service 时才发现链路某处不兼容，
 * 不如在启动时用一把临时键自测：合法加价被接受并推进、加价不足被拒。用真实调用验证，
 * 与本项目"不信任未经验证的代码"的一贯做法一致。自测失败只告警、不阻断启动
 * （Redis 未就绪时应用仍应能起，与既有 /actuator/health 容忍 Redis DOWN 的行为一致）。
 */
@Component
public class BidFunctionLoader {

    private static final Logger log = LoggerFactory.getLogger(BidFunctionLoader.class);

    /** 出价函数库脚本在 classpath 上的位置（跟着 auction 模块的资源走） */
    private static final String LUA_RESOURCE = "redis/bid_functions.lua";

    /** 自测专用的临时键，与真实拍品键空间（bid:goods:*）隔离，用完即删 */
    private static final byte[] SELFTEST_KEY = "bid:selftest:tmp".getBytes(StandardCharsets.UTF_8);

    /** 自测专用的临时排名键，与真实排名键空间（bid:rank:*）隔离，用完即删 */
    private static final byte[] SELFTEST_RANK_KEY = "bid:selftest:rank:tmp".getBytes(StandardCharsets.UTF_8);

    /** 走 Java 门面自测用的临时拍品 ID，与真实拍品键空间隔离，用完即删 */
    private static final Long SELFTEST_GOODS_ID = 9_000_001L;

    private final StringRedisTemplate stringRedisTemplate;
    private final BidHotStateStore bidHotStateStore;
    private final Clock clock;

    public BidFunctionLoader(StringRedisTemplate stringRedisTemplate, BidHotStateStore bidHotStateStore, Clock clock) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.bidHotStateStore = bidHotStateStore;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void loadAndSelfTest() {
        String lua;
        try {
            lua = readLua();
        } catch (IOException e) {
            log.error("读取出价函数库 {} 失败，出价核心将不可用", LUA_RESOURCE, e);
            return;
        }
        try {
            stringRedisTemplate.execute((RedisCallback<Object>) connection -> {
                // functionLoad(code, replace=true)：replace 语义等价于 FUNCTION LOAD REPLACE，
                // 同名库已存在时覆盖而非报错，让"重启即加载最新 Lua"天然幂等。
                LettuceNative.sync(connection).functionLoad(lua, true);
                return null;
            });
        } catch (Exception e) {
            log.warn("加载出价函数库到 Redis 跳过（Redis 不可用？）：{}", e.getMessage());
            return;
        }
        log.info("出价函数库 [{}] 已加载到 Redis，函数 [{}]、[{}] 常驻可用",
                BidRedisKeys.LIBRARY_NAME, BidRedisKeys.FUNCTION_BID, BidRedisKeys.FUNCTION_SETTLE);
        selfTest();
    }

    /**
     * 播种一把"竞拍中"的临时热态，验证出价函数的三条主路径后清理。
     * 起拍价 100 元(10000 分)、步长 10 元(1000 分)、结束时刻设为 1 小时后。
     */
    private void selfTest() {
        try {
            stringRedisTemplate.execute((RedisCallback<Object>) connection -> {
                RedisCommands<byte[], byte[]> cmd = LettuceNative.sync(connection);
                cmd.del(SELFTEST_KEY);
                cmd.del(SELFTEST_RANK_KEY);
                cmd.hset(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_PRICE), utf8("10000"));
                cmd.hset(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_STEP), utf8("1000"));
                cmd.hset(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_END_MILLIS),
                        utf8(String.valueOf(clock.millis() + 3_600_000L)));
                cmd.hset(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_COUNT), utf8("0"));
                // 2-1 新规则的两段规则时长（与 application.yml 默认 5s/5s 一致）
                cmd.hset(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_QUIET_MILLIS), utf8("5000"));
                cmd.hset(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_CONFIRM_MILLIS), utf8("5000"));

                // 用例1：合法加价 110 元(11000) >= 10000 + 1000 → 接受并推进。
                // 首次出价的人原本不在榜，所以 prevRank=-1、newRank=1；
                // 且结束时刻被重置为受理时刻 + quiet + confirm（≈ now + 10s，容差 2s）。
                long beforeFirst = clock.millis();
                List<Object> ok = callBid(cmd, "11000", "9001");
                boolean okPass = ok != null && ok.size() >= 8
                        && asInt(ok.get(0)) == BidRedisKeys.CODE_OK
                        && asLong(ok.get(1)) == 10000L
                        && asLong(ok.get(2)) == 11000L
                        && asLong(ok.get(3)) == 1L
                        && Math.abs(asLong(ok.get(5)) - (beforeFirst + 10_000L)) < 2_000L
                        && asLong(ok.get(6)) == -1L
                        && asLong(ok.get(7)) == 1L;

                // 用例1b（1-4 排名）：成功出价后 ZSet 里应有该用户且 score=11000，成员数恰 1。
                Double score = cmd.zscore(SELFTEST_RANK_KEY, utf8("9001"));
                Long card = cmd.zcard(SELFTEST_RANK_KEY);
                boolean rankPass = score != null && score.longValue() == 11000L
                        && card != null && card == 1L;

                // 用例1c（1-5 名次）：已在榜的人再出价，prevRank 应是他原来的名次 1；
                // 且 ZSet 成员数不变 —— ZADD 对已存在的 member 是覆盖 score。
                List<Object> again = callBid(cmd, "12000", "9001");
                boolean rankMovePass = again != null && again.size() >= 8
                        && asInt(again.get(0)) == BidRedisKeys.CODE_OK
                        && asLong(again.get(6)) == 1L
                        && asLong(again.get(7)) == 1L
                        && cmd.zcard(SELFTEST_RANK_KEY) != null && cmd.zcard(SELFTEST_RANK_KEY) == 1L;

                // 用例2：加价不足 115 元(11500) < 12000 + 1000 → 拒绝，并回带当前价 12000
                List<Object> low = callBid(cmd, "11500", "9002");
                boolean lowPass = low != null && low.size() >= 2
                        && asInt(low.get(0)) == BidRedisKeys.CODE_PRICE_TOO_LOW
                        && asLong(low.get(1)) == 12000L;

                // 用例2b：被拒的出价不进排名——9002 不在 ZSet 里，成员数仍是 1。
                boolean rankRejectPass = cmd.zscore(SELFTEST_RANK_KEY, utf8("9002")) == null
                        && cmd.zcard(SELFTEST_RANK_KEY) != null && cmd.zcard(SELFTEST_RANK_KEY) == 1L;

                // 用例3（2-1 每手重置结束时刻）：把结束时刻改到 1 秒后（首手窗口快到期），
                // 出一手合法加价 130 元(13000) → 结束时刻应被无条件重置为 now + 5000 + 5000 = now + 10s，
                // 即返回数组第 6 位 ≈ 受理时刻 + 10000。容差 2 秒。
                long now = clock.millis();
                cmd.hset(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_END_MILLIS), utf8(String.valueOf(now + 1_000L)));
                List<Object> ext = callBid(cmd, "13000", "9003");
                boolean extPass = ext != null && ext.size() >= 6
                        && asInt(ext.get(0)) == BidRedisKeys.CODE_OK
                        && Math.abs(asLong(ext.get(5)) - (now + 10_000L)) < 2_000L;

                // 用例3b（2-1）：重置后的结束时刻已写回热态，与返回值一致（落锤/直播快照都读它）。
                boolean resetStoredPass = asLongText(cmd.hget(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_END_MILLIS)))
                        == asLong(ext.get(5));

                // 用例4（1-6 未到期）：此刻 endMillis 已被重置到 now+10s，尚未到期 → NOT_DUE，
                // 且回带的 endMillis 必须等于出价函数返回的那个 ——
                // 扫描器靠它区分"没扫到"与"扫到了但真的还没到"。
                long dueEnd = asLong(ext.get(5));
                List<Object> notDue = callSettle(cmd, clock.millis(), 0L);
                boolean notDuePass = notDue != null && notDue.size() >= 2
                        && asInt(notDue.get(0)) == BidRedisKeys.CODE_SETTLE_NOT_DUE
                        && asLong(notDue.get(1)) == dueEnd;

                // 用例5（1-6 到期冻结）：把结束时刻改到 1 秒前 → SETTLED 并回带快照。
                // 三件事必须同时成立：热态键已被删（冻结）、排名键拿到过期时间而不是被删、
                // 快照里的价/人/次数与前面用例累出来的结果一致（extendCount 恒 0：新规则无顺延）。
                cmd.hset(SELFTEST_KEY, utf8(BidRedisKeys.FIELD_END_MILLIS),
                        utf8(String.valueOf(clock.millis() - 1_000L)));
                List<Object> settled = callSettle(cmd, clock.millis(), 3_600L);
                Long rankTtl = cmd.ttl(SELFTEST_RANK_KEY);
                boolean settlePass = settled != null && settled.size() >= 6
                        && asInt(settled.get(0)) == BidRedisKeys.CODE_SETTLE_OK
                        && asLong(settled.get(1)) == 13000L
                        && "9003".equals(asText(settled.get(2)))
                        && asLong(settled.get(3)) == 3L
                        && asLong(settled.get(5)) == 0L
                        && cmd.exists(SELFTEST_KEY) == 0L
                        && rankTtl != null && rankTtl > 0L;

                // 用例6（1-6 幂等）：再落一次锤 → NOT_FOUND。多实例并发落锤时只有一个实例能拿到快照，
                // 其余拿到 NOT_FOUND 后必须放弃而不是报错；这条用例就是那个"其余"的预演。
                List<Object> twice = callSettle(cmd, clock.millis(), 3_600L);
                boolean settleIdemPass = twice != null && !twice.isEmpty()
                        && asInt(twice.get(0)) == BidRedisKeys.CODE_SETTLE_NOT_FOUND;

                cmd.del(SELFTEST_KEY);
                cmd.del(SELFTEST_RANK_KEY);

                if (okPass && lowPass && extPass && rankPass && rankRejectPass && rankMovePass
                        && resetStoredPass && notDuePass && settlePass && settleIdemPass) {
                    log.info("出价与落锤函数自测通过：合法加价被接受(prev=10000分→new=11000分,count=1)、加价不足被拒(code={})、每手出价重置结束时刻(now+10s)并写回热态、排名与名次同步更新、落锤三态(未到期/到期冻结/重复落锤)正确，FCALL 链路可用",
                            BidRedisKeys.CODE_PRICE_TOO_LOW);
                } else {
                    log.error("出价与落锤函数自测未通过：okPass={} lowPass={} extPass={} rankPass={} rankRejectPass={} rankMovePass={} resetStoredPass={} notDuePass={} settlePass={} settleIdemPass={} ok={} again={} low={} ext={} notDue={} settled={} twice={}",
                            okPass, lowPass, extPass, rankPass, rankRejectPass, rankMovePass,
                            resetStoredPass, notDuePass, settlePass, settleIdemPass,
                            ok, again, low, ext, notDue, settled, twice);
                }
                return null;
            });
        } catch (Exception e) {
            log.error("出价函数自测异常：Redis Function 链路可能与当前 Lettuce/连接形态不兼容", e);
        }
        selfTestFacade();
    }

    /**
     * 经 Java 门面（{@link BidHotStateStore}）再走一遍落锤，验位置数组到 {@link SettleOutcome} 的翻译。
     * <p>
     * 【为什么前面的用例不够】
     * 它们直接看 Lua 返回的原始数组，验的是 Lua 语义；而"空串要翻译成 null"
     * （无人出价时最高出价人是空串）是 Java 侧的翻译规则，恰好最容易写错的地方。
     * <p>
     * 【为什么单独一个方法、不写进上面那个回调】
     * 上面是在 {@code stringRedisTemplate.execute} 的回调里持有连接，
     * 在回调内再调另一个同样要拿连接的模板方法属于嵌套获取连接，
     * 行为依赖连接工厂的实现细节 —— 自测不该建立在这种不确定性上。
     */
    private void selfTestFacade() {
        try {
            // 结束时刻设为过去 → 第一次 settle 立即到期并冻结；播种的是"无人出价"的热态。
            bidHotStateStore.seed(SELFTEST_GOODS_ID, 10_000L, 1_000L,
                    clock.millis() - 1_000L, 5_000L, 5_000L);
            SettleOutcome settled = bidHotStateStore.settle(SELFTEST_GOODS_ID, clock.millis(), 60L);
            // 无人出价：topUserId 必须翻译成 null 而不是 0 或空串本身。
            boolean facadePass = settled.isSettled()
                    && settled.priceFen() == 10_000L
                    && !settled.hasBidder()
                    && settled.topUserId() == null
                    && settled.bidCount() == 0
                    && settled.extendCount() == 0;

            SettleOutcome twice = bidHotStateStore.settle(SELFTEST_GOODS_ID, clock.millis(), 60L);
            boolean facadeIdemPass = twice.isNotFound();

            stringRedisTemplate.delete(BidRedisKeys.goodsState(SELFTEST_GOODS_ID));
            stringRedisTemplate.delete(BidRedisKeys.rankKey(SELFTEST_GOODS_ID));

            if (facadePass && facadeIdemPass) {
                log.info("落锤门面自测通过：到期快照翻译正确（无人出价时最高出价人为 null）、重复落锤返回 NOT_FOUND");
            } else {
                log.error("落锤门面自测未通过：facadePass={} facadeIdemPass={} settled={} twice={}",
                        facadePass, facadeIdemPass, settled, twice);
            }
        } catch (Exception e) {
            log.error("落锤门面自测异常", e);
        }
    }

    /** 以 MULTI（数组）输出调用出价函数：keys=[热态键, 排名键]，args=[出价分, 出价人, 受理时刻毫秒]。 */
    private List<Object> callBid(RedisCommands<byte[], byte[]> cmd, String bidFen, String userId) {
        return cmd.fcall(BidRedisKeys.FUNCTION_BID, ScriptOutputType.MULTI,
                new byte[][]{SELFTEST_KEY, SELFTEST_RANK_KEY},
                new byte[][]{utf8(bidFen), utf8(userId), utf8(String.valueOf(clock.millis()))});
    }

    /** 以 MULTI 输出调用落锤函数：keys=[热态键, 排名键]，args=[判定时刻毫秒, 排名保留秒数]。 */
    private List<Object> callSettle(RedisCommands<byte[], byte[]> cmd, long nowMillis, long rankTtlSeconds) {
        return cmd.fcall(BidRedisKeys.FUNCTION_SETTLE, ScriptOutputType.MULTI,
                new byte[][]{SELFTEST_KEY, SELFTEST_RANK_KEY},
                new byte[][]{utf8(Long.toString(nowMillis)), utf8(Long.toString(rankTtlSeconds))});
    }

    private String readLua() throws IOException {
        try (InputStream in = new ClassPathResource(LUA_RESOURCE).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static int asInt(Object o) {
        return ((Number) o).intValue();
    }

    private static long asLong(Object o) {
        return ((Number) o).longValue();
    }

    /** Lua 返回的字符串在 MULTI 输出里是 byte[]；数字才是 Number。两者不能共用一个转换方法。 */
    private static String asText(Object o) {
        return o instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(o);
    }

    private static long asLongText(Object o) {
        return Long.parseLong(asText(o));
    }
}
