package com.chaos.livebid.platform.inbound;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * {@link PlatformCallbackGuardStore} 的 Redis 实现（3-3）：SET key 1 NX EX ttl。
 * <p>
 * 【为什么用 setIfAbsent 而不是 EXISTS + SET】
 * 两步写法在两个并发回调之间留有竞态窗口：同时 EXISTS=false 时都去 SET，重放就漏过去了。
 * SETNX 单命令原子完成"判断不存在 + 占位 + 设过期"。
 * <p>
 * 【Redis 异常不吞】连接失败 / 超时直接抛出（上层 500，平台会重试）——
 * 安全闸门存储故障时 fail closed，理由见接口 javadoc。
 */
@Component
public class RedisPlatformCallbackGuardStore implements PlatformCallbackGuardStore {

    private final StringRedisTemplate redisTemplate;

    public RedisPlatformCallbackGuardStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public boolean tryOccupy(String key, Duration ttl) {
        Boolean occupied = redisTemplate.opsForValue().setIfAbsent(key, "1", ttl);
        // setIfAbsent 在连接异常时抛异常；能正常返回 null 的情况按"未占到"处理（保守拒绝）
        return Boolean.TRUE.equals(occupied);
    }
}
