package com.chaos.livebid.platform.gateway;

import com.chaos.livebid.platform.model.PlatformBidResult;
import com.chaos.livebid.platform.model.PlatformLiveState;
import com.chaos.livebid.platform.model.PlatformProductRef;
import com.chaos.livebid.platform.model.PlatformRoom;
import com.chaos.livebid.platform.model.PlatformStreamInfo;

/**
 * 出站端口（本系统 → 外部直播平台）：平台能力的统一抽象（3-2 防腐层）。
 * <p>
 * 【为什么要有这个端口】
 * 业务代码不应该认识任何一家开放平台的 SDK、URL、签名算法和字段命名。
 * 它只对本接口说"查这个直播间在播吗 / 取推拉流 / 绑商品 / 回传结果"，
 * 换平台（模拟 → 抖音 → 其它）只是换一个实现 Bean（{@code livebid.platform.provider}），
 * 上层一行不改 —— 这就是防腐层（Anti-Corruption Layer）的兑现方式。
 * <p>
 * 【契约纪律（实现方必须遵守）】
 * 1. 只收发 {@code model} 包里的领域类型 —— 平台原始 DTO 不得出现在签名或返回值里；
 * 2. 平台错误码 / 异常在实现内翻译为 {@code BusinessException} + {@code PlatformResultCode}，
 *    不向上透传外部错误码、平台报错文案；
 * 3. 平台时间戳在实现内经 {@code PlatformClockAligner} 换算成本地时钟时刻，不进入领域模型；
 * 4. 网络 / 协议细节（鉴权签名、超时、重试）全部留在实现里，业务调用方只看到本地语义。
 * <p>
 * 【幂等】上行通知（解绑、回传结果）语义上应可安全重试：调用方可能因超时重发，
 * 实现需自行保证幂等或与平台约定幂等键。
 * <p>
 * 【入站不走本接口】平台回调 / 观众事件走独立的 {@link LivePlatformInbound}，
 * 两个方向的故障方向与安全要求不同，不混在一个接口里。
 */
public interface LivePlatformGateway {

    /**
     * 查询平台侧某直播间当前是否在播。
     * <p>
     * 平台回包的状态在适配器内归一化：只有明确的"在播"才是 {@link PlatformLiveState#LIVE}，
     * 其余归 {@link PlatformLiveState#OFFLINE}；调用失败（网络 / 鉴权 / 限流等）
     * 抛对应 {@code PlatformResultCode} 的 BusinessException，不伪装成 OFFLINE。
     *
     * @param room 外部直播间引用
     * @return 归一化后的直播状态
     */
    PlatformLiveState queryLiveState(PlatformRoom room);

    /**
     * 获取平台侧该直播间的推拉流信息（含凭证）。
     * <p>
     * 返回的地址可能含推流密钥 / 签名 token，调用方不得打日志明文。
     *
     * @param room 外部直播间引用
     * @return 推流与拉流地址
     */
    PlatformStreamInfo getStreamInfo(PlatformRoom room);

    /**
     * 把本系统拍品绑定为平台侧竞拍商品。
     * <p>
     * 幂等约定：同一房间同一 goodsId 重复绑定应返回同一个引用，调用方可安全重试。
     *
     * @param room    拍品所属直播间
     * @param goodsId 本系统拍品 ID（> 0）
     * @return 平台侧商品引用，供解绑与结果回传使用
     */
    PlatformProductRef bindProduct(PlatformRoom room, long goodsId);

    /**
     * 解绑平台侧竞拍商品。
     * <p>
     * 幂等约定：重复解绑或绑定本就不存在时视为成功（不抛错）。
     *
     * @param room       拍品所属直播间
     * @param productRef 绑定后返回的平台商品引用
     */
    void unbindProduct(PlatformRoom room, PlatformProductRef productRef);

    /**
     * 回传竞拍结果（成交 / 流拍）。
     * <p>
     * 调用方可能在超时后重试，实现需保证或与平台约定幂等（同一 goodsId + 同一结果不产生副作用）。
     *
     * @param result 竞拍结果（本地领域模型，时间已是本地时钟时刻）
     */
    void reportBidResult(PlatformBidResult result);
}
