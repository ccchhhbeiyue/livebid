package com.chaos.livebid.notify.config;

import com.chaos.livebid.notify.redis.RoomEventChannel;
import com.chaos.livebid.notify.redis.RoomEventSubscriber;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Redis Pub/Sub 订阅容器（1-5/w2）。
 * <p>
 * 【为什么把执行器换成虚拟线程】
 * 扇出的本质是"遍历连接逐条写 socket"，写是阻塞的：
 * 某条连接对端网络卡住，就会把处理这条消息的线程一直占着。
 * 默认执行器是每任务一个平台线程，洪峰期每秒几百条事件会瞬间建出几百个线程；
 * 换成虚拟线程后，阻塞不再消耗 OS 线程，成本降到可以忽略，
 * 而 JDK 21 的虚拟线程正是为这种"高并发阻塞 IO"设计的。
 * <p>
 * 【为什么容器交给 Spring 管而不是自己 start】
 * 它本身是 InitializingBean + DisposableBean：作为 Bean 注册后，
 * 启动时自动 afterPropertiesSet + start，关闭时自动 destroy，
 * 不需要自己写生命周期代码，也就少一处"忘了关容器"的泄漏。
 */
@Configuration
public class RedisPubSubConfig {

    @Bean
    public RedisMessageListenerContainer roomEventListenerContainer(RedisConnectionFactory connectionFactory,
                                                                   RoomEventSubscriber roomEventSubscriber) {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("room-event-");
        executor.setVirtualThreads(true);

        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setTaskExecutor(executor);
        container.addMessageListener(roomEventSubscriber::onMessage, new PatternTopic(RoomEventChannel.PATTERN));
        return container;
    }
}
