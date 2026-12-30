package com.chaos.livebid.platform.config;

import com.chaos.livebid.api.RoomQueryApi;
import com.chaos.livebid.mq.LivebidMqProperties;
import com.chaos.livebid.platform.acl.PlatformClockAligner;
import com.chaos.livebid.platform.adapter.douyin.DouyinPlatformAdapter;
import com.chaos.livebid.platform.adapter.simulated.SimulatedPlatformAdapter;
import com.chaos.livebid.platform.gateway.LivePlatformGateway;
import com.chaos.livebid.platform.gateway.PlatformLiveStateDriver;
import com.chaos.livebid.platform.sync.PlatformSyncMqConsumer;
import com.chaos.livebid.platform.sync.PlatformSyncServiceImpl;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 直播平台适配域 Bean 的装配点（3-2 网关 + 3-3 同步线程与平台同步实现）。
 * <p>
 * 【为什么用枚举 switch 而不是在适配器类上标 @ConditionalOnProperty】
 * 条件注解的失败方式是"两个条件都不命中 → 容器里根本没有 LivePlatformGateway Bean"，
 * 要到某个业务 Bean 注入时才报缺失，报错链条绕远；枚举 switch 由编译器保证穷尽，
 * 新增平台取值不补分支直接编译失败，装配规则集中在这一个方法里，读代码即得。
 * <p>
 * 【为什么适配器是 @Bean 而不是 @Component】
 * 与 JwtTokenProvider 同款纪律：纯组件由配置类显式 new，构造参数就是它的依赖契约；
 * 同时 provider 只有一个生效实现，不该让组件扫描把两个适配器都捞进容器。
 * <p>
 * 【平台专用时钟对齐器】
 * PlatformClockAligner 复用 3-1 的统一 Clock Bean（由 livebid-common 的 ClockConfig 提供），
 * 所有适配器共享同一个实例 —— 最近偏差观测也汇总在同一处。
 * <p>
 * 【阶段4：PlatformSyncApi 的装配与状态驱动判定（改为 MQ 消费入口）】
 * 拆分前 PlatformSyncServiceImpl 直接作为 PlatformSyncApi Bean 供 room/auction 注入；
 * 拆分后 room/auction 在各自服务里发 RocketMQ 消息，platform 侧由
 * {@link PlatformSyncMqConsumer} 消费 LIVEBID_PLATFORM_SYNC 后调用本类装配的
 * PlatformSyncServiceImpl —— 因此 @Bean 返回具体类型（消费入口直接注入），
 * 不再对外暴露 PlatformSyncApi 接口。
 * stateDriver 不入容器：它只是模拟适配器的附加能力，装配时用 instanceof 从网关实例判定；
 * 真实平台适配器不实现该接口 → stateDriver 为 null → 开播/下播同步自动跳过（详见实现类 javadoc）。
 */
@Configuration
@EnableConfigurationProperties({PlatformProperties.class, LivebidMqProperties.class})
public class PlatformConfig {

    @Bean
    public PlatformClockAligner platformClockAligner(Clock clock) {
        return new PlatformClockAligner(clock);
    }

    @Bean
    public LivePlatformGateway livePlatformGateway(PlatformProperties properties,
                                                   PlatformClockAligner clockAligner) {
        return switch (properties.provider()) {
            case SIMULATED -> new SimulatedPlatformAdapter(clockAligner);
            case DOUYIN -> new DouyinPlatformAdapter(properties.douyin());
        };
    }

    /**
     * 平台出站同步线程：单线程 + FIFO + daemon。
     * <p>
     * 单线程保证"开播 → 绑商品 → 落锤回传 → 下播"按业务发生顺序到达平台（理由见 PlatformSyncServiceImpl）；
     * daemon 让 JVM 退出时不被它拖住，destroyMethod 让容器关闭时及时收尾。
     */
    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService platformOutboundExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "platform-outbound-1");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Bean
    public PlatformSyncServiceImpl platformSyncService(LivePlatformGateway gateway,
                                                       RoomQueryApi roomQueryApi,
                                                       ExecutorService platformOutboundExecutor) {
        PlatformLiveStateDriver stateDriver =
                gateway instanceof PlatformLiveStateDriver driver ? driver : null;
        return new PlatformSyncServiceImpl(gateway, stateDriver, roomQueryApi, platformOutboundExecutor);
    }

    /**
     * 平台同步消息消费者：消费 LIVEBID_PLATFORM_SYNC → 调 PlatformSyncServiceImpl 四个方法。
     * initMethod 启动 PushConsumer、destroyMethod 关闭；启动不阻塞（后台线程拉消息），
     * namesrv 暂时不可达时由 RocketMQ 客户端内部重连，不影响本服务其他功能。
     */
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public PlatformSyncMqConsumer platformSyncMqConsumer(LivebidMqProperties properties,
                                                         PlatformSyncServiceImpl platformSyncService,
                                                         JsonMapper jsonMapper,
                                                         MeterRegistry meterRegistry,
                                                         ObjectProvider<Tracer> tracerProvider,
                                                         ObjectProvider<Propagator> propagatorProvider) {
        // 阶段5-2：Tracer/Propagator 由 Boot tracing 自动配置提供；缺失时为 null（不产生消费 span）
        return new PlatformSyncMqConsumer(properties, platformSyncService, jsonMapper, meterRegistry,
                tracerProvider.getIfAvailable(), propagatorProvider.getIfAvailable());
    }
}
