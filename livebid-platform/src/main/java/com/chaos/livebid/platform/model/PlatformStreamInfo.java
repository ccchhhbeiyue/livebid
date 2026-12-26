package com.chaos.livebid.platform.model;

/**
 * 平台分配的推拉流信息（流地址 + 内嵌凭证）。
 * <p>
 * 【为什么地址里可能带凭证、且不能打日志】
 * 真实平台（如抖音开放平台）的推流地址通常内嵌签名 token / 推流密钥，本身就是凭证。
 * 本记录允许携带完整地址供推拉流端直接使用，但它是敏感信息：
 * 不要打日志明文、不要回显给与推流无关的调用方。
 * <p>
 * 【为什么只有 pushUrl / pullUrl】
 * 骨架期只抽象推流端与拉流端两个入口；平台若还要下发 OBS 配置、备用线路、流 ID 等，
 * 等真实适配器出现对应需求再扩字段 —— 不为想象中的平台协议提前建模。
 *
 * @param pushUrl 推流地址（推流端使用，含凭证）
 * @param pullUrl 拉流地址（观众播放使用，含凭证）
 */
public record PlatformStreamInfo(String pushUrl, String pullUrl) {

    public PlatformStreamInfo {
        if (pushUrl == null || pushUrl.isBlank()) {
            throw new IllegalArgumentException("pushUrl 不能为空");
        }
        if (pullUrl == null || pullUrl.isBlank()) {
            throw new IllegalArgumentException("pullUrl 不能为空");
        }
    }
}
