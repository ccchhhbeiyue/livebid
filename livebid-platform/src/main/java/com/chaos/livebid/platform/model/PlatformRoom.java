package com.chaos.livebid.platform.model;

/**
 * 外部平台直播间引用（防腐层对外部直播间 ID 的本地表达）。
 * <p>
 * 【为什么只保留 externalRoomId，不把平台名 / 嵌套 DTO 带进领域】
 * 运行期只有一个生效平台（{@code livebid.platform.provider}），平台归属由当前适配器决定；
 * 领域模型只需要一个稳定引用，用来查状态、取流、绑商品。
 * 平台的原始直播间对象（标题、主播、封面等几十个字段）在适配器边界被丢弃，
 * 需要什么字段再往这里加 —— 领域模型跟着真实用例长。
 *
 * @param externalRoomId 平台侧直播间 ID（非空）
 */
public record PlatformRoom(String externalRoomId) {

    public PlatformRoom {
        if (externalRoomId == null || externalRoomId.isBlank()) {
            throw new IllegalArgumentException("externalRoomId 不能为空");
        }
    }
}
