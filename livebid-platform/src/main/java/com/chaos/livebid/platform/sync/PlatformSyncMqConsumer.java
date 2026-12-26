package com.chaos.livebid.platform.sync;

import com.chaos.livebid.api.PlatformSyncMessage;
import com.chaos.livebid.mq.LivebidMqProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerOrderly;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageExt;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;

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

    public PlatformSyncMqConsumer(LivebidMqProperties properties,
                                  PlatformSyncServiceImpl syncService,
                                  JsonMapper jsonMapper) {
        this.syncService = syncService;
        this.jsonMapper = jsonMapper;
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
    }

    /** 启动消费者（Spring 在 Bean 初始化时调用） */
    public void start() throws MQClientException {
        consumer.start();
        log.info("平台同步消费者已启动 group={}", consumer.getConsumerGroup());
    }

    /** 关闭消费者（容器关闭时调用） */
    public void shutdown() {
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
        try {
            PlatformSyncMessage msg = jsonMapper.readValue(body, PlatformSyncMessage.class);
            dispatch(msg);
        } catch (Exception e) {
            log.error("平台同步消息处理失败，已丢弃 topic={}, msgId={}, 原因={}",
                    message.getTopic(), message.getMsgId(), e.getMessage(), e);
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
