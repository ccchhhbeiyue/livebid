package com.chaos.livebid.platform.adapter.douyin;

import com.chaos.livebid.platform.config.PlatformProperties;
import com.chaos.livebid.platform.gateway.LivePlatformGateway;
import com.chaos.livebid.platform.model.PlatformBidResult;
import com.chaos.livebid.platform.model.PlatformLiveState;
import com.chaos.livebid.platform.model.PlatformProductRef;
import com.chaos.livebid.platform.model.PlatformRoom;
import com.chaos.livebid.platform.model.PlatformStreamInfo;

/**
 * 抖音开放平台适配器插槽（3-2 只留插槽，不引入任何真实平台 SDK）。
 * <p>
 * 【为什么每个方法都直接抛未接入，还要先把这个类写出来】
 * 1. <b>编译期锚点</b>：LivePlatformGateway 将来增改方法，这里必须跟着实现 ——
 *    插槽会提醒"真实平台也要兑现这个能力"；
 * 2. <b>装配期可切换</b>：livebid.platform.provider=douyin 时由 PlatformConfig 装配本类
 *    （凭证已在启动期校验），调用时立刻得到明确中文错误，而不是启动成功却在某处静默失败或 NPE；
 * 3. <b>真实接入只改这个类</b>：请求签名、平台 DTO 翻译、错误码映射、平台时间戳换算全部挡在这里，
 *    领域模型和业务调用方一行不改。
 * <p>
 * 【凭证】来自 PlatformProperties.douyin()，值由环境变量 DOUYIN_APP_ID / DOUYIN_APP_SECRET 注入，
 * 仓库内不出现任何真实凭证；缺失时 PlatformProperties 在启动期已 fail-fast，走不到这里。
 * 凭证是敏感信息，本类不提供 getter、不打日志。
 */
public class DouyinPlatformAdapter implements LivePlatformGateway {

    /** 留给 3-3 之后的真实接入构造签名客户端；当前插槽只持有不暴露 */
    private final PlatformProperties.DouyinCredentials credentials;

    public DouyinPlatformAdapter(PlatformProperties.DouyinCredentials credentials) {
        if (credentials == null) {
            throw new IllegalArgumentException("抖音开放平台凭证不能为空（应由 PlatformProperties 校验后传入）");
        }
        this.credentials = credentials;
    }

    @Override
    public PlatformLiveState queryLiveState(PlatformRoom room) {
        throw notImplemented("查询直播状态");
    }

    @Override
    public PlatformStreamInfo getStreamInfo(PlatformRoom room) {
        throw notImplemented("获取推拉流信息");
    }

    @Override
    public PlatformProductRef bindProduct(PlatformRoom room, long goodsId) {
        throw notImplemented("绑定竞拍商品");
    }

    @Override
    public void unbindProduct(PlatformRoom room, PlatformProductRef productRef) {
        throw notImplemented("解绑竞拍商品");
    }

    @Override
    public void reportBidResult(PlatformBidResult result) {
        throw notImplemented("回传竞拍结果");
    }

    /** 统一的"未接入"错误：信息里点明插槽状态与动作，避免调用方以为是网络问题去重试 */
    private UnsupportedOperationException notImplemented(String action) {
        return new UnsupportedOperationException(
                "抖音开放平台适配器尚未接入（3-2 仅预留插槽），无法" + action);
    }
}
