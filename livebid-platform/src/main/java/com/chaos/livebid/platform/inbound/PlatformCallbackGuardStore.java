package com.chaos.livebid.platform.inbound;

import java.time.Duration;

/**
 * 回调防重放 / 幂等占位存储（3-3）。
 * <p>
 * 【为什么抽接口而不是直接调用 StringRedisTemplate】
 * 语义只有一句话："这个 key 在 ttl 内第一次出现返回 true，否则返回 false"（SET NX EX）。
 * 生产实现用 Redis（跨实例共享，重放请求打到另一个实例也拦得住）；
 * 单测用内存实现即可，不必引入 Redis 依赖 —— 与 Mapper/Portal 同一个测试友好度思路。
 * <p>
 * 【纪律】实现不做异常吞没：Redis 不可用时应抛出，让回调返回 5xx 由平台重试 ——
 * 验签 / 防重放是安全闸门，存储故障时宁可拒绝（fail closed），不能放行。
 */
public interface PlatformCallbackGuardStore {

    /**
     * 尝试占用一个 key。
     *
     * @param key 完整的 Redis key（调用方自带业务前缀）
     * @param ttl 占位有效期；到期后同一 key 可再次占用
     * @return true 表示本次是首次占用；false 表示窗口内已被占用（重复 nonce / 已处理的 eventId）
     */
    boolean tryOccupy(String key, Duration ttl);
}
