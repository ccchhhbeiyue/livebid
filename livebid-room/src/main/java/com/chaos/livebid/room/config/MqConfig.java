package com.chaos.livebid.room.config;

import com.chaos.livebid.api.PlatformSyncApi;
import com.chaos.livebid.mq.LivebidMqProperties;
import com.chaos.livebid.mq.PlatformSyncMqPublisher;
import com.chaos.livebid.mq.RocketMqProducer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * 直播间服务的 MQ 装配点（阶段4 新增）：开播/下播的平台同步从同进程调用改为发 MQ 消息。
 * <p>
 * 【为什么要在 room 里显式装配，而不是让 livebid-mq 自动装配】
 * livebid-mq 同时被生产方（room/auction）和消费方（platform）依赖，
 * 如果它自带自动配置，platform 服务也会被拉进一个 RocketMQ Producer（多余的连接）。
 * 谁需要什么 Bean，谁在自己的 @Configuration 里 new 出来 —— 与 AuctionConfig 同款纪律。
 * <p>
 * 【PlatformSyncApi 注入点不变】
 * RoomServiceImpl 构造器仍然注入 PlatformSyncApi，只是运行期拿到的是
 * PlatformSyncMqPublisher（发 LIVEBID_PLATFORM_SYNC 消息），而不是 platform 的同进程实现。
 */
@Configuration
@EnableConfigurationProperties(LivebidMqProperties.class)
public class MqConfig {

    /** RocketMQ 生产者：initMethod 启动、destroyMethod 关闭，生命周期挂到容器上 */
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public RocketMqProducer rocketMqProducer(LivebidMqProperties properties, MeterRegistry meterRegistry,
                                             ObjectProvider<Tracer> tracerProvider,
                                             ObjectProvider<Propagator> propagatorProvider) {
        // 阶段5-2：Tracer/Propagator 由 Boot tracing 自动配置提供；缺失时为 null（不传播 trace）
        return new RocketMqProducer(properties, meterRegistry,
                tracerProvider.getIfAvailable(), propagatorProvider.getIfAvailable());
    }

    /** 平台同步发布器：调用线程只入队，独立线程序列化并发到 topic；异常全吞 */
    @Bean(destroyMethod = "shutdown")
    public PlatformSyncApi platformSyncApi(RocketMqProducer rocketMqProducer,
                                           LivebidMqProperties properties,
                                           JsonMapper jsonMapper,
                                           ObjectProvider<Tracer> tracerProvider) {
        return new PlatformSyncMqPublisher(rocketMqProducer, properties.platformSyncTopic(), jsonMapper,
                tracerProvider.getIfAvailable());
    }
}
