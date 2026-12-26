package com.chaos.livebid.api;

/**
 * 跨域契约：平台观众事件的业务域监听者（入站分发，3-3）。
 * <p>
 * 与 {@code RoomEventPublisher} 方向相反：那是业务域发事件、notify 域消费；
 * 本接口是 platform 域收到外部平台的回调后，把归一化事件送达关心它的业务域。
 * 业务域实现本接口并注册为 Bean，platform 的发布实现（{@code LivePlatformInbound}）
 * 运行期注入全部实现并逐个分发 —— 仍然没有任何业务模块反向依赖 platform。
 * <p>
 * 【阶段4 拆分后的送达方式】
 * room 成为独立服务后，platform 不再能经组件扫描注它的实现；
 * platform 侧改为 Feign 调 {@code POST /internal/rooms/viewer-events}，
 * room 的 RoomInternalController 把消息交给实现了本接口的本地监听者。
 * 接口本身保留在 api（room 的实现仍以它为语义契约）。
 * <p>
 * 【实现纪律】
 * <ul>
 *   <li>分发发生在平台回调的 HTTP 请求线程上（同步），实现必须快速返回，不得做慢 I/O；</li>
 *   <li>分发方对每个监听者单独 try-catch，一个监听者失败不影响其他监听者，
 *       也不影响回调响应；但实现仍应自行收敛预期内的失败，不要用异常做控制流。</li>
 * </ul>
 */
public interface PlatformViewerEventListener {

    /**
     * 处理一条平台观众事件。
     *
     * @param event 归一化事件消息，非 null
     */
    void onViewerEvent(PlatformViewerEventMessage event);
}
