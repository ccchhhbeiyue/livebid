package com.chaos.livebid.auction.redis;

import io.lettuce.core.SetArgs;
import io.lettuce.core.api.sync.RedisCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 出价幂等的第一道防线：Redis SETNX 快路径（b3）。
 * <p>
 * 【为什么单独一个类，而不塞进 {@link BidHotStateStore}】
 * 热态门面管的是"拍品的竞拍状态"（price/step/count，随开拍落锤存亡）；这里管的是
 * "某次请求是否已受理"（固定 TTL 的去重键）。两者键空间不同、生命周期不同、语义不同，
 * 混在一个类里会让"热态"这个清晰的职责被稀释。分开后各自的键名、TTL、失败处理都能独立演进。
 * <p>
 * 【为什么这是"快"防线而不是"可靠"防线】
 * SETNX 命中即秒拒，扛住弱网猛点带来的绝大部分重复，且发生在 FCALL 推进热态<b>之前</b>——
 * 顺序很关键：若先推进再发现重复，价格与出价次数已被错误抬高。但 Redis 是异步复制，
 * 主从切换会丢 key、TTL 过期后重复请求会被放行，所以它只负责"快"，正确性由
 * bid_record 的 uk_request_id（DB 唯一索引）兜底。<b>缓存提供性能，数据库唯一索引提供正确性。</b>
 * <p>
 * 【Redis 不可用时为何直接抛，而不降级放行】
 * 出价主链路本就强依赖 Redis（紧接着的 FCALL 也要读写热态），Redis 挂了 FCALL 同样失败。
 * 让 SETNX 的异常如实上抛，与 {@link BidHotStateStore#bid} 的失败语义一致；
 * 生产化的降级（Redis 熔断后仅靠 DB 唯一键保幂等）留待后续，不在最小闭环里过度设计。
 */
@Component
public class BidIdempotencyGuard {

    private final StringRedisTemplate stringRedisTemplate;

    public BidIdempotencyGuard(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 尝试为一次出价请求打上"已受理"标记：{@code SET bid:req:{requestId} 1 NX EX 300}。
     * <p>
     * NX 保证只有第一个到达的请求能写成功；后来者写不进，即判定为重复。value 用 "1" 占位即可
     * ——去重只关心"键在不在"，不关心值。
     *
     * @param requestId 客户端幂等号（一次点击一个 UUID）
     * @return {@code true} 表示首次见到该 requestId（可继续出价）；{@code false} 表示重复请求（应秒拒）
     */
    public boolean tryAcquire(String requestId) {
        byte[] key = utf8(BidRedisKeys.requestDedup(requestId));
        Boolean first = stringRedisTemplate.execute((RedisCallback<Boolean>) connection -> {
            RedisCommands<byte[], byte[]> cmd = LettuceNative.sync(connection);
            // SET key val NX EX ttl：写入成功返回 "OK"，因 NX 未抢到（键已存在）返回 null。
            String r = cmd.set(key, utf8("1"),
                    SetArgs.Builder.nx().ex(BidRedisKeys.REQUEST_DEDUP_TTL_SECONDS));
            return "OK".equals(r);
        });
        return Boolean.TRUE.equals(first);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
