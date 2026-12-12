package com.chaos.livebid.auction.redis;

import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.api.sync.RedisCommands;
import org.springframework.data.redis.connection.RedisConnection;

/**
 * 从 Spring 管理的 Redis 连接里取出 Lettuce 原生同步命令。
 * <p>
 * 【为什么要这个工具】
 * Spring Data Redis 对 Redis Function（FUNCTION LOAD / FCALL）没有高层抽象，
 * 只能从连接里掏出 Lettuce 原生命令执行。b1 的 {@link BidFunctionLoader} 与 b2 的
 * {@link BidHotStateStore} 都要做这件事，把取命令的逻辑收到一处，避免三处各写一遍
 * 又各自漂移（尤其是下面这个"版本相关的坑"，只应在一个地方修一次）。
 * <p>
 * 【Spring Data Redis 4.x 的坑，b1 踩过】
 * {@code connection.getNativeConnection()} 返回的是 {@link RedisAsyncCommands}（异步命令对象），
 * <b>不是</b>状态化连接 {@code StatefulRedisConnection} 本身——直接强转会 ClassCastException。
 * 须经 {@code getStatefulConnection().sync()} 才拿到同步命令。Lettuce 的 sync 命令对象线程安全，可复用。
 * <p>
 * 【getStatefulConnection() 的 deprecation 警告，为何抑制而非绕开】
 * 该 API 自 Lettuce 6.2 起标记 deprecated（官方不再鼓励命令对象反向暴露连接），但没有替代：
 * Spring Data Redis 4.x 的 {@code getNativeConnection()} 只给出 {@link RedisAsyncCommands}，要拿同步命令
 * 就必须经它回到 {@code StatefulRedisConnection}。改成"用 async 命令 + future.get() 阻塞"能绕开警告，
 * 代价是引入 checked 异常处理与手动阻塞语义，代码更绕、更易错。权衡下保留 sync 写法并抑制警告，
 * 功能已由 b1 启动自测验证稳定。
 */
public final class LettuceNative {

    private LettuceNative() {
    }

    @SuppressWarnings({"unchecked", "deprecation"})
    public static RedisCommands<byte[], byte[]> sync(RedisConnection connection) {
        Object nativeConnection = connection.getNativeConnection();
        if (nativeConnection instanceof RedisAsyncCommands<?, ?>) {
            return ((RedisAsyncCommands<byte[], byte[]>) nativeConnection).getStatefulConnection().sync();
        }
        throw new IllegalStateException("未知的 Lettuce 原生连接类型：" + nativeConnection.getClass().getName());
    }
}
