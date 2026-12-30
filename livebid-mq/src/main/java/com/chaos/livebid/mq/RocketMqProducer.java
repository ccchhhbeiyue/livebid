package com.chaos.livebid.mq;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.Message;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * RocketMQ 生产者薄封装（阶段4 新增）。
 * <p>
 * 【为什么不直接用 DefaultMQProducer】
 * 三处固定参数（nameServer、发送超时、失败不重试）散在每个调用点迟早会漏改；
 * 生命周期（start/shutdown）收在同一个对象上，由 MqConfig 的
 * {@code @Bean(initMethod = "start", destroyMethod = "shutdown")} 挂到容器生命周期。
 * <p>
 * 【为什么 sendMsgTimeout=3s、retryTimesWhenSendFailed=0】
 * 平台同步消息只是"通知外边"：发送发生在本模块发布器的独立线程里，
 * 超时只该耽误那条通知，不该长期占着线程；失败由发布器吞掉记 WARN，
 * 不做客户端自动重试 —— 平台同步本身对乱序/重复不敏感，但没必要在故障时放大流量。
 * <p>
 * 【为什么 send 把异常抛给调用方】
 * 本类是低层传输封装，不替上层决定"失败该不该影响业务"；
 * 由 PlatformSyncMqPublisher 统一 catch 记 WARN（契约：平台同步失败绝不影响主链路）。
 */
@Slf4j
public class RocketMqProducer {

    /** 同步发送超时（毫秒）：足够覆盖正常 broker 往返，又不至于让发布线程久等 */
    private static final int SEND_TIMEOUT_MILLIS = 3000;

    private final DefaultMQProducer producer;
    private final MeterRegistry meterRegistry;
    /** 阶段5-2：链路追踪（均可为 null：未接入 tracing 的上下文退回无 trace 传播模式） */
    private final Tracer tracer;
    private final Propagator propagator;

    public RocketMqProducer(LivebidMqProperties properties, MeterRegistry meterRegistry,
                            Tracer tracer, Propagator propagator) {
        this.producer = new DefaultMQProducer(properties.producerGroup());
        this.producer.setNamesrvAddr(properties.nameServer());
        this.producer.setSendMsgTimeout(SEND_TIMEOUT_MILLIS);
        this.producer.setRetryTimesWhenSendFailed(0);
        this.meterRegistry = meterRegistry;
        this.tracer = tracer;
        this.propagator = propagator;
    }

    /**
     * 启动生产者（Spring 在 Bean 初始化时调用）。
     * <p>
     * 注意：start 不校验 broker 连接是否可用，namesrv 暂时不可达不会阻塞服务启动，
     * 真正发送时才会失败 —— 这正符合"平台同步不拖累业务启动"的定位。
     */
    public void start() throws MQClientException {
        producer.start();
        log.info("RocketMQ 生产者已启动 group={}, namesrv={}",
                producer.getProducerGroup(), producer.getNamesrvAddr());
    }

    /** 关闭生产者（容器关闭时调用） */
    public void shutdown() {
        producer.shutdown();
    }

    /**
     * 同步发送一条 JSON 文本消息。
     *
     * @param topic 目标 topic
     * @param json  消息体（UTF-8 JSON）
     * @throws Exception 发送失败（网络、无路由、broker 拒绝等）
     */
    public void send(String topic, String json) throws Exception {
        Message message = new Message(topic, json.getBytes(StandardCharsets.UTF_8));
        injectTraceContext(message);
        long startNanos = System.nanoTime();
        try {
            SendResult result = producer.send(message);
            // 阶段5-1 指标：发送量按 topic/result 计数（成功/失败），配合 business 面板算发送 QoS
            meterRegistry.counter("livebid.mq.publish", "topic", topic, "result", "success").increment();
            log.debug("RocketMQ 消息已发送 topic={}, msgId={}, status={}",
                    topic, result.getMsgId(), result.getSendStatus());
        } catch (Exception e) {
            meterRegistry.counter("livebid.mq.publish", "topic", topic, "result", "failed").increment();
            throw e;
        } finally {
            // 发送耗时（含失败）统一进 timer，用于看 broker/网络抖动
            meterRegistry.timer("livebid.mq.publish.duration", "topic", topic)
                    .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        }
    }

    /**
     * 阶段5-2：把当前链路上下文写进消息用户属性（默认 W3C 即 traceparent / tracestate），
     * 消费端（platform）用同一个 Propagator 提取后即可把消费 span 挂在发送 span 下面。
     * <p>
     * 发送线程若没有当前上下文（如定时任务直接调发送），则不写属性，消费端自建根 span。
     */
    private void injectTraceContext(Message message) {
        if (tracer == null || propagator == null) {
            return;
        }
        TraceContext context = tracer.currentTraceContext().context();
        if (context == null) {
            return;
        }
        propagator.inject(context, message, (carrier, key, value) -> carrier.putUserProperty(key, value));
    }
}
