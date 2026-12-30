package com.chaos.livebid.auction.config;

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
 * 竞拍服务的 MQ 装配点（阶段4 新增）：开拍绑定/落锤回传的平台同步改为发 MQ 消息。
 * <p>
 * 与 room 的 MqConfig 同构：livebid-mq 不做自动装配，本服务显式声明
 * RocketMqProducer 与 PlatformSyncApi（PlatformSyncMqPublisher 实现）。
 * AuctionGoodsServiceImpl / AuctionSettleServiceImpl 注入 PlatformSyncApi 的代码零改动。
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
