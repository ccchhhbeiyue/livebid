package com.chaos.livebid.platform.sync;

import com.chaos.livebid.api.PlatformSyncMessage;
import com.chaos.livebid.mq.LivebidMqProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerOrderly;
import org.apache.rocketmq.client.consumer.store.OffsetStore;
import org.apache.rocketmq.client.consumer.store.ReadOffsetType;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.impl.consumer.DefaultMQPushConsumerImpl;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 平台同步消息消费者（阶段4 新增）：订阅 LIVEBID_PLATFORM_SYNC，把消息翻译回
 * {@link PlatformSyncServiceImpl} 的四个方法调用。
 * <p>
 * 【为什么用 MessageListenerOrderly（顺序消费）】
 * 生产方用单线程发布保证「开播 → 开拍 → 落锤 → 下播」按业务顺序发出；
 * 消费端若并发消费，两条消息的先后可能被打乱（比如落锤回传先于开拍绑定到平台）。
 * 顺序监听器对同一队列逐条消费，与生产者的单线程 FIFO 首尾呼应。
 * <p>
 * 【为什么处理失败也返回 SUCCESS（丢弃而非重投）】
 * 平台同步是"通知外边"的尽力送达：反序列化失败（格式坏消息）重投一千次也还是坏；
 * 业务处理本身在 PlatformSyncServiceImpl 内部已完成异步入队 + 重试三次 + 吞异常，
 * 这里不会收到业务异常 —— 真正能抛到这里的是消息格式问题，记 ERROR 后丢弃，
 * 绝不能让一条坏消息卡住整个顺序队列（后面的开播/落锤都跟着堵死）。
 * <p>
 * 【为什么这里只做反序列化与手动 switch】
 * 与生产侧的 PlatformSyncMessage 工厂方法一一对应，新增事件类型时编译器不会提醒，
 * 所以 default 分支记 WARN（消息来自更新版本的生产者等场景）。
 */
@Slf4j
public class PlatformSyncMqConsumer {

    private final DefaultMQPushConsumer consumer;
    private final PlatformSyncServiceImpl syncService;
    private final JsonMapper jsonMapper;
    private final MeterRegistry meterRegistry;
    /** 阶段5-2：链路追踪（均可为 null：未接入 tracing 时不产生消费 span） */
    private final Tracer tracer;
    private final Propagator propagator;
    private final String topic;
    /** 阶段5-1：消费堆积缓存（Gauge 只读这个值，后台线程定期刷新） */
    private final AtomicLong lagMessages = new AtomicLong(0L);
    private volatile ScheduledExecutorService lagRefresher;

    public PlatformSyncMqConsumer(LivebidMqProperties properties,
                                  PlatformSyncServiceImpl syncService,
                                  JsonMapper jsonMapper,
                                  MeterRegistry meterRegistry,
                                  Tracer tracer,
                                  Propagator propagator) {
        this.syncService = syncService;
        this.jsonMapper = jsonMapper;
        this.meterRegistry = meterRegistry;
        this.tracer = tracer;
        this.propagator = propagator;
        this.topic = properties.platformSyncTopic();
        this.consumer = new DefaultMQPushConsumer(properties.consumerGroup());
        this.consumer.setNamesrvAddr(properties.nameServer());
        try {
            this.consumer.subscribe(properties.platformSyncTopic(), "*");
        } catch (MQClientException e) {
            // 订阅参数非法（topic 为空/含非法字符）属于配置错误，启动即炸比运行期静默丢消息好
            throw new IllegalStateException(
                    "订阅平台同步 topic 失败 topic=" + properties.platformSyncTopic(), e);
        }
        this.consumer.setMessageListener((MessageListenerOrderly) this::consume);
        Gauge.builder("livebid.mq.consumer.lag", lagMessages, AtomicLong::doubleValue)
                .description("平台同步消费组堆积消息数（各队列 maxOffset - consumerOffset 之和）")
                .tag("topic", topic)
                .tag("group", properties.consumerGroup())
                .register(meterRegistry);
    }

    /** 启动消费者（Spring 在 Bean 初始化时调用） */
    public void start() throws MQClientException {
        consumer.start();
        log.info("平台同步消费者已启动 group={}", consumer.getConsumerGroup());
        // 阶段5-1：独立 daemon 线程每 15s 刷新一次消费堆积，Gauge 采集时不访问 broker
        lagRefresher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "platform-sync-mq-lag");
            thread.setDaemon(true);
            return thread;
        });
        lagRefresher.scheduleWithFixedDelay(this::refreshLag, 5, 15, TimeUnit.SECONDS);
    }

    /** 关闭消费者（容器关闭时调用） */
    public void shutdown() {
        if (lagRefresher != null) {
            lagRefresher.shutdownNow();
        }
        consumer.shutdown();
    }

    private ConsumeOrderlyStatus consume(List<MessageExt> messages, ConsumeOrderlyContext context) {
        for (MessageExt message : messages) {
            handle(message);
        }
        return ConsumeOrderlyStatus.SUCCESS;
    }

    private void handle(MessageExt message) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        Span span = startConsumeSpan(message);
        try (Tracer.SpanInScope ignored = (tracer != null && span != null) ? tracer.withSpan(span) : null) {
            try {
                PlatformSyncMessage msg = jsonMapper.readValue(body, PlatformSyncMessage.class);
                dispatch(msg);
                // 阶段5-1 指标：消费量按 topic/group/result 计数
                meterRegistry.counter("livebid.mq.consume", "topic", topic,
                        "group", consumer.getConsumerGroup(), "result", "success").increment();
            } catch (Exception e) {
                if (span != null) {
                    span.error(e);
                }
                meterRegistry.counter("livebid.mq.consume", "topic", topic,
                        "group", consumer.getConsumerGroup(), "result", "failed").increment();
                log.error("平台同步消息处理失败，已丢弃 topic={}, msgId={}, 原因={}",
                        message.getTopic(), message.getMsgId(), e.getMessage(), e);
            }
        } finally {
            if (span != null) {
                span.end();
            }
        }
    }

    /**
     * 阶段5-2：从消息用户属性提取发送端上下文并创建消费 span（parent = 发送 span）；
     * 消息未带 trace 属性时（旧版本生产者/外部投递）退回创建根 span，不影响业务处理。
     */
    private Span startConsumeSpan(MessageExt message) {
        if (tracer == null || propagator == null) {
            return null;
        }
        Span.Builder builder = propagator.extract(message, (carrier, key) -> carrier.getUserProperty(key));
        if (builder == null || builder == Span.Builder.NOOP) {
            builder = tracer.spanBuilder();
        }
        return builder.name(topic + " process")
                .tag("messaging.system", "rocketmq")
                .tag("messaging.destination.name", topic)
                .tag("messaging.operation", "process")
                .tag("messaging.message.id", message.getMsgId())
                .start();
    }

    /**
     * 阶段5-1：用客户端内部 offset 统计估算消费堆积（所有订阅队列 maxOffset - consumedOffset 之和）。
     * <p>
     * 【为什么不用 RocketMQ Admin 工具】
     * 引 rocketmq-tools 只为一个数字太重；DefaultMQPushConsumerImpl 已暴露
     * fetchSubscribeMessageQueues / maxOffset / OffsetStore，直接用现有客户端即可。
     * 【为什么失败保留上次值】
     * namesrv/broker 短暂不可达时若写成 0，会与「真的追平了」混淆；留旧值更安全。
     */
    private void refreshLag() {
        try {
            DefaultMQPushConsumerImpl impl = consumer.getDefaultMQPushConsumerImpl();
            Set<MessageQueue> queues = impl.fetchSubscribeMessageQueues(topic);
            OffsetStore offsetStore = impl.getOffsetStore();
            long total = 0L;
            for (MessageQueue queue : queues) {
                long maxOffset = impl.maxOffset(queue);
                long consumedOffset = offsetStore.readOffset(queue, ReadOffsetType.MEMORY_FIRST_THEN_STORE);
                if (consumedOffset < 0) {
                    // 尚未提交过 offset：把队列已有的消息都算作待消费
                    consumedOffset = impl.minOffset(queue);
                }
                if (maxOffset > consumedOffset) {
                    total += maxOffset - consumedOffset;
                }
            }
            lagMessages.set(total);
        } catch (Exception e) {
            log.debug("平台同步消费堆积刷新失败（保留上次值）：{}", e.getMessage());
        }
    }

    private void dispatch(PlatformSyncMessage msg) {
        if (msg == null || msg.type() == null) {
            log.warn("平台同步消息缺少 type，忽略");
            return;
        }
        switch (msg.type()) {
            case PlatformSyncMessage.TYPE_ROOM_LIVE_STARTED -> {
                if (msg.roomCode() == null) {
                    log.warn("开播同步消息缺少 roomCode，忽略");
                    return;
                }
                syncService.onRoomLiveStarted(msg.roomCode());
            }
            case PlatformSyncMessage.TYPE_ROOM_LIVE_STOPPED -> {
                if (msg.roomCode() == null) {
                    log.warn("下播同步消息缺少 roomCode，忽略");
                    return;
                }
                syncService.onRoomLiveStopped(msg.roomCode());
            }
            case PlatformSyncMessage.TYPE_GOODS_AUCTION_STARTED -> {
                if (msg.roomId() == null || msg.goodsId() == null) {
                    log.warn("开拍同步消息缺少 roomId/goodsId，忽略");
                    return;
                }
                syncService.onGoodsAuctionStarted(msg.roomId(), msg.goodsId());
            }
            case PlatformSyncMessage.TYPE_GOODS_AUCTION_SETTLED -> {
                if (msg.command() == null) {
                    log.warn("落锤同步消息缺少 command，忽略");
                    return;
                }
                syncService.onGoodsAuctionSettled(msg.command());
            }
            default -> log.warn("未知的平台同步消息类型 type={}，忽略", msg.type());
        }
    }
}
