package com.chaos.livebid.platform.gateway;

import com.chaos.livebid.platform.model.PlatformViewerEvent;

/**
 * 入站端口（外部直播平台 → 本系统）：平台回调 / 观众事件的独立适配入口（3-2 定义契约）。
 * <p>
 * 【为什么与 LivePlatformGateway 分成两个端口】
 * 出站是"我们主动调平台"（同步请求-响应，超时由我们控制）；
 * 入站是"平台主动调我们"（异步回调，安全要求是验签 / 防重放 / 幂等，故障方向是拒绝非法来源）。
 * 两者的调用方、生命周期和失败处理完全不同，混在一个接口里会让"哪些方法会被平台直接触达"变得含糊 ——
 * 安全审计时这一点最要紧。
 * <p>
 * 【入站路径】
 * 平台原始回调（JSON / 表单）→ 平台特有的入站适配器（验签 HMAC、时间戳防重放、幂等键去重、
 * 字段与时间戳翻译；3-3 落地）→ 本接口的 {@link #receive(PlatformViewerEvent)}。
 * 外部载荷、错误码、平台时间戳止步于适配器，本接口只接收归一化后的本地事件模型。
 */
public interface LivePlatformInbound {

    /**
     * 接收一条已验签、已去重、已归一化的平台观众事件，分发给本地业务域。
     * <p>
     * 3-2 只定义契约与事件模型；分发实现（经 livebid-api 契约送达 room / auction）与
     * Webhook 端点在 3-3 落地。
     *
     * @param event 归一化事件，非 null
     */
    void receive(PlatformViewerEvent event);
}
