package com.chaos.livebid.platform.web;

import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.platform.adapter.simulated.SimulatedPlatformAdapter;
import com.chaos.livebid.platform.api.PlatformResultCode;
import com.chaos.livebid.platform.config.PlatformProperties;
import com.chaos.livebid.platform.gateway.LivePlatformGateway;
import com.chaos.livebid.platform.model.PlatformBidResult;
import com.chaos.livebid.platform.model.PlatformRoom;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;

/**
 * 模拟平台诊断端点（3-3）：只读观察模拟适配器内部状态，供冒烟与排查使用。
 * <p>
 * 【为什么不放白名单】它暴露的是模拟平台的内存状态（绑定关系、回传结果），
 * 不是面向匿名观众的公开数据 —— 需登录令牌才能访问（JwtAuthFilter 默认拒绝即覆盖）。
 * 换成真实平台（provider=douyin）时端点明确返回 409 / 40901，而不是 500 或空数据。
 * <p>
 * 【为什么直接读 SimulatedPlatformAdapter 的实例方法】
 * 它是模拟平台专属的诊断口，字段（liveStates / boundProducts / reportedResults）
 * 都在适配器内部；诊断控制器与适配器同模块，直接读只读方法即可，
 * 不为它往防腐层端口上加"只有模拟平台才用的方法"（那会污染真实平台的实现面）。
 */
@RestController
@RequestMapping("/platform/simulated")
public class PlatformDiagnosticsController {

    private final LivePlatformGateway gateway;
    private final PlatformProperties properties;

    public PlatformDiagnosticsController(LivePlatformGateway gateway, PlatformProperties properties) {
        this.gateway = gateway;
        this.properties = properties;
    }

    /**
     * 查看房间在模拟平台上的状态：liveState（LIVE / OFFLINE）与当前绑定的商品 ID 列表。
     * 开播 → LIVE、开拍 → boundGoodsIds 出现 goodsId、落锤 → 解绑、下播 → OFFLINE，
     * 这些状态变化正是出站联动是否生效的可观察证据。
     */
    @GetMapping("/rooms/{roomCode}")
    public Result<RoomStateVO> roomState(@PathVariable String roomCode) {
        SimulatedPlatformAdapter adapter = requireSimulatedAdapter();
        PlatformRoom room = new PlatformRoom(roomCode);
        return Result.success(new RoomStateVO(
                properties.provider().name(),
                roomCode,
                adapter.queryLiveState(room).name(),
                adapter.boundGoodsIds(room)));
    }

    /**
     * 查看某拍品最近一次回传的竞拍结果（null 表示从未回传）与本地接收时刻。
     * 落锤回传校验：reported 非空且 sold / winnerUserId / finalPrice / bidCount 与落锤一致，
     * reportedAtMillis > 0（取自统一时钟）。
     */
    @GetMapping("/goods/{goodsId}/result")
    public Result<GoodsResultVO> goodsResult(@PathVariable long goodsId) {
        SimulatedPlatformAdapter adapter = requireSimulatedAdapter();
        return Result.success(new GoodsResultVO(
                properties.provider().name(),
                goodsId,
                adapter.reportedResult(goodsId),
                adapter.reportedAtMillis(goodsId)));
    }

    private SimulatedPlatformAdapter requireSimulatedAdapter() {
        if (gateway instanceof SimulatedPlatformAdapter adapter
                && properties.provider() == PlatformProperties.Provider.SIMULATED) {
            return adapter;
        }
        throw new BusinessException(PlatformResultCode.PLATFORM_OPERATION_REJECTED,
                "当前生效的平台适配器不是模拟平台，诊断端点不可用");
    }

    /** 房间在模拟平台上的状态快照 */
    public record RoomStateVO(String provider, String roomCode, String liveState, Set<Long> boundGoodsIds) {
    }

    /** 拍品在模拟平台上的回传结果快照 */
    public record GoodsResultVO(String provider, long goodsId, PlatformBidResult reported, long reportedAtMillis) {
    }
}
