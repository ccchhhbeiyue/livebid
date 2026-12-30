package com.chaos.livebid.mq;

import com.chaos.livebid.api.PlatformBidResultCommand;
import com.chaos.livebid.api.PlatformSyncApi;
import com.chaos.livebid.api.PlatformSyncMessage;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * {@link PlatformSyncApi} 的 MQ 实现（阶段4 新增）：把平台同步调用翻译成 RocketMQ 消息。
 * <p>
 * 【为什么用 MQ 而不是 Feign 直调 platform】
 * 契约硬约束"平台同步失败绝不能让开播/开拍/落锤失败"。直调 Feign 时 platform 宕机
 * 或变慢会拖住业务请求（即使 catch 也要付出超时等待）；发 MQ 后生产方只在本地线程
 * 入队 + 一次短超时发送，platform 在不在线都不影响业务主链路，消息由 broker 暂存。
 * <p>
 * 【为什么自己建单线程 daemon executor】
 * 1) 契约要求"调用线程上只做提交"：RocketMQ 的同步发送是阻塞的，绝不能在业务线程上跑；
 * 2) 单线程 FIFO 保证"开播 → 开拍 → 落锤 → 下播"按业务发生顺序进入 topic；
 * 3) daemon 让 JVM 退出时不被它拖住，shutdown 让容器关闭时及时收尾。
 * <p>
 * 【异常全吞】
 * 序列化失败 / 发送失败 / 线程池已关闭 —— 一律 WARN 记录，方法本身永不向调用方抛异常。
 * 与同进程实现 PlatformSyncServiceImpl 的契约完全一致，业务代码零改动。
 */
@Slf4j
public class PlatformSyncMqPublisher implements PlatformSyncApi {

    private final RocketMqProducer producer;
    private final String topic;
    private final JsonMapper jsonMapper;
    /** 阶段5-2：链路追踪（可为 null：未接入 tracing 时不产生发送 span，消息也不带 trace 属性） */
    private final Tracer tracer;
    private final ExecutorService executor;

    public PlatformSyncMqPublisher(RocketMqProducer producer, String topic, JsonMapper jsonMapper, Tracer tracer) {
        this.producer = producer;
        this.topic = topic;
        this.jsonMapper = jsonMapper;
        this.tracer = tracer;
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "platform-sync-publisher");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public void onRoomLiveStarted(String roomCode) {
        publish("开播状态同步", PlatformSyncMessage.roomLiveStarted(roomCode));
    }

    @Override
    public void onRoomLiveStopped(String roomCode) {
        publish("下播状态同步", PlatformSyncMessage.roomLiveStopped(roomCode));
    }

    @Override
    public void onGoodsAuctionStarted(long roomId, long goodsId) {
        publish("开拍绑定商品", PlatformSyncMessage.goodsAuctionStarted(roomId, goodsId));
    }

    @Override
    public void onGoodsAuctionSettled(PlatformBidResultCommand command) {
        if (command == null) {
            log.warn("平台同步落锤收到空命令，忽略");
            return;
        }
        publish("落锤回传", PlatformSyncMessage.goodsAuctionSettled(command));
    }

    /**
     * 提交到独立线程发送。
     * 调用线程只做 executor.execute 入队（O(1) 不阻塞），异常全部在任务壳里吞掉。
     */
    private void publish(String action, PlatformSyncMessage message) {
        // 阶段5-2：在调用线程捕获当前 trace 上下文 —— 进入单线程 executor 后当前上下文为空，
        // 不在这里捕获的话，MQ 发送 span 会与触发它的 HTTP 请求断成两条链路。
        TraceContext parent = tracer != null ? tracer.currentTraceContext().context() : null;
        try {
            executor.execute(() -> {
                Span span = startPublishSpan(parent, message.type());
                try (Tracer.SpanInScope ignored = (tracer != null && span != null) ? tracer.withSpan(span) : null) {
                    try {
                        String json = jsonMapper.writeValueAsString(message);
                        producer.send(topic, json);
                    } catch (Exception e) {
                        if (span != null) {
                            span.error(e);
                        }
                        log.warn("平台同步消息发送失败（不影响业务主链路）{} type={} 原因={}",
                                action, message.type(), e.getMessage());
                    }
                } finally {
                    if (span != null) {
                        span.end();
                    }
                }
            });
        } catch (Exception e) {
            // 线程池已关闭（容器正在停机）时 execute 抛 RejectedExecutionException
            log.warn("平台同步消息提交被拒绝 {} type={} 原因={}",
                    action, message.type(), e.getMessage());
        }
    }

    /**
     * 阶段5-2：创建「发送」span。父上下文来自调用线程捕获值；捕获不到时自建一条根 span
     * （如落锤调度器线程触发发送），保证「发送 → 消费」至少串成同一条链路。
     */
    private Span startPublishSpan(TraceContext parent, String messageType) {
        if (tracer == null) {
            return null;
        }
        Span.Builder builder = parent != null ? tracer.spanBuilder().setParent(parent) : tracer.spanBuilder();
        return builder.name(topic + " publish")
                .tag("messaging.system", "rocketmq")
                .tag("messaging.destination.name", topic)
                .tag("messaging.operation", "publish")
                .tag("livebid.platform.sync.type", messageType == null ? "unknown" : messageType)
                .start();
    }

    /** 关闭发布线程（容器关闭时调用，由 MqConfig 的 @Bean(destroyMethod = "shutdown") 触发） */
    public void shutdown() {
        executor.shutdownNow();
    }
}
