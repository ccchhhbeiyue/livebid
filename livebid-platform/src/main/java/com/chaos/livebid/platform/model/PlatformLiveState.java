package com.chaos.livebid.platform.model;

/**
 * 平台直播状态（领域归一化后的二态：开播 / 下播）。
 * <p>
 * 【为什么归一成二态而不照搬平台状态枚举】
 * 各平台的状态集合不同（未开播 / 直播中 / 已结束 / 封禁 / 审核中……），且几乎每家在扩。
 * 本系统只关心"此刻能否当作直播中"，适配器在边界把平台状态翻译成这两个值：
 * 平台回包里只有明确的"在播"才是 {@link #LIVE}，其余一律归 {@link #OFFLINE}。
 * 调用本身失败（网络超时、鉴权被拒等）不走归一化 —— 适配器应抛
 * {@code PlatformResultCode} 对应的 BusinessException，不能把"查不到"伪装成"下播"。
 */
public enum PlatformLiveState {

    /** 平台侧确认直播中 */
    LIVE,

    /** 平台侧未开播 / 已下播 / 状态不属于明确的在播 */
    OFFLINE
}
