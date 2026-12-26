package com.chaos.livebid.platform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code livebid.platform.*} 配置段的绑定对象（3-2 直播平台接入）。
 * <p>
 * 【provider 为什么必填、非法值启动期就拒】
 * 它是"唯一生效的平台适配器"的选择开关；写错或漏配时若静默回退，
 * 运行期会拿错适配器，比启动失败难排查得多。取值绑定到枚举（忽略大小写），
 * PlatformConfig 的 switch 也受益于枚举 —— 新增平台时编译期就提醒补分支。
 * <p>
 * 【凭证为什么放在 douyin 子段且按 provider 条件校验】
 * 默认 simulated 不需要真实凭证，不能因为它没配置就让本地开发起不来；
 * 但一旦 provider=douyin，缺失凭证必须在启动期 fail-fast（绝不能带着占位符原文去请求平台）。
 * 与 jwt.secret 同一路数：@ConfigurationProperties 对解析不了的占位符是【静默保留原文】的
 * （"${DOUYIN_APP_ID}" 原样进字段），这里显式识别 ${ 开头的占位符原文并翻译成可读中文错误。
 * <p>
 * 【simulated.callback-secret（3-3）】
 * 模拟平台回调的 HMAC 验签密钥，provider=simulated 时必填（缺失 / 占位符未解析启动期拒）。
 * 它是本地自造的模拟协议密钥、不是真实平台凭证，因此 yml 给它一个开发默认值
 * （${SIMULATED_CALLBACK_SECRET:simulated-callback-secret}），共享环境再用环境变量覆盖；
 * 但校验仍然存在：把 yml 里默认值删掉或改成无默认值的占位符，启动立刻报错而不是运行期用空密钥验签。
 * <p>
 * 【为什么不加 @Component】与 JwtProperties 同款：由 {@link PlatformConfig} 经
 * {@code @EnableConfigurationProperties} 显式登记，不做全局扫描。
 *
 * @param provider  生效的平台适配器：simulated（默认模拟）/ douyin（真实平台插槽）
 * @param douyin    抖音开放平台凭证（仅 provider=douyin 时必填）
 * @param simulated 模拟平台配置（仅 provider=simulated 时必填：回调验签密钥）
 */
@ConfigurationProperties(prefix = "livebid.platform")
public record PlatformProperties(Provider provider, DouyinCredentials douyin, Simulated simulated) {

    /** 平台适配器枚举：与 livebid.platform.provider 的取值一一对应（绑定忽略大小写） */
    public enum Provider {
        /** 本地模拟平台（3-3 已补齐状态驱动、回调与联动） */
        SIMULATED,
        /** 抖音开放平台（3-2 只留适配器插槽） */
        DOUYIN
    }

    /**
     * 抖音开放平台凭证。
     * <p>
     * 配置文件里只写环境变量占位符（${DOUYIN_APP_ID} / ${DOUYIN_APP_SECRET}），仓库内无任何凭证；
     * 本记录本身不做校验 —— 是否必填取决于 provider，由外层的紧凑构造器统一判定。
     */
    public record DouyinCredentials(String appId, String appSecret) {
    }

    /**
     * 模拟平台配置（3-3）：回调验签 HMAC-SHA256 密钥。
     * 只给模拟平台自己的回调协议用，不是真实平台凭证。
     */
    public record Simulated(String callbackSecret) {
    }

    public PlatformProperties {
        if (provider == null) {
            throw new IllegalArgumentException(
                    "livebid.platform.provider 必须配置（simulated 或 douyin）");
        }
        if (provider == Provider.DOUYIN
                && (douyin == null || isMissing(douyin.appId()) || isMissing(douyin.appSecret()))) {
            throw new IllegalArgumentException(
                    "livebid.platform.provider=douyin 时必须通过环境变量 DOUYIN_APP_ID / DOUYIN_APP_SECRET "
                            + "提供抖音开放平台凭证（当前缺失或占位符未解析）");
        }
        if (provider == Provider.SIMULATED
                && (simulated == null || isMissing(simulated.callbackSecret()))) {
            throw new IllegalArgumentException(
                    "livebid.platform.provider=simulated 时必须配置 livebid.platform.simulated.callback-secret "
                            + "（模拟平台回调验签密钥，可经环境变量 SIMULATED_CALLBACK_SECRET 覆盖；"
                            + "当前缺失或占位符未解析）");
        }
    }

    private static boolean isMissing(String value) {
        return value == null || value.isBlank() || value.startsWith("${");
    }
}
