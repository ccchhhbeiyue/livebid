package com.chaos.livebid.mq;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * RocketMQ 连接与命名配置（阶段4 新增）。
 * <p>
 * 【为什么不写成 @Component】
 * 本模块刻意不做自动装配（见模块 pom 注释）：room/auction 的生产者与 platform 的消费者
 * 各自在 MqConfig 里 {@code @EnableConfigurationProperties(LivebidMqProperties.class)} 显式启用，
 * 避免消费方被拖进 Producer 连接、生产方被拖进 PushConsumer。
 * <p>
 * 【默认值与 livebid-shared.yml 的关系】
 * nameServer 在 shared yml 里是 {@code ${ROCKETMQ_NAME_SERVER:127.0.0.1:9876}}；
 * 其余三项（topic、group）没有环境差异，用 @DefaultValue 内建默认，
 * 需要改时仍可在各服务 application.yml 覆盖。
 *
 * @param nameServer        RocketMQ NameServer 地址（host:port）
 * @param platformSyncTopic 平台同步事件 topic（容器里已创建 LIVEBID_PLATFORM_SYNC，r=1,w=1）
 * @param producerGroup     生产者组名（room/auction 共用；不同进程同组无冲突）
 * @param consumerGroup     消费者组名（platform 消费用）
 */
@ConfigurationProperties(prefix = "livebid.mq")
public record LivebidMqProperties(
        @DefaultValue("127.0.0.1:9876") String nameServer,
        @DefaultValue("LIVEBID_PLATFORM_SYNC") String platformSyncTopic,
        @DefaultValue("livebid-platform-producer") String producerGroup,
        @DefaultValue("livebid-platform-sync-consumer") String consumerGroup) {
}
