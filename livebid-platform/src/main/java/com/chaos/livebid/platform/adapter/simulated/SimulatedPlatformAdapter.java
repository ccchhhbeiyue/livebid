package com.chaos.livebid.platform.adapter.simulated;

import com.chaos.livebid.platform.acl.PlatformClockAligner;
import com.chaos.livebid.platform.gateway.LivePlatformGateway;
import com.chaos.livebid.platform.gateway.PlatformLiveStateDriver;
import com.chaos.livebid.platform.model.PlatformBidResult;
import com.chaos.livebid.platform.model.PlatformLiveState;
import com.chaos.livebid.platform.model.PlatformProductRef;
import com.chaos.livebid.platform.model.PlatformRoom;
import com.chaos.livebid.platform.model.PlatformStreamInfo;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 模拟平台适配器（3-3 完整实现：状态驱动 + 商品绑定 + 结果回传记录）。
 * <p>
 * 【为什么需要模拟适配器】
 * 在没有真实平台凭证 / 沙箱前，用它把整条链路跑通并可重复测试；
 * 同时它也是回归测试的"假平台"：不依赖网络与第三方状态，行为确定、可重复。
 * <p>
 * 【状态驱动（3-3）】
 * 直播状态由内存状态表 {@code liveStates} 驱动，未出现的房间默认 {@link PlatformLiveState#OFFLINE}：
 * 本地开播 / 下播同步（PlatformSyncServiceImpl）经 {@link PlatformLiveStateDriver} 把它切到 LIVE / OFFLINE，
 * 于是 {@link #queryLiveState} 的返回值真实反映本系统的开播动作 —— 冒烟可据此验证出站联动。
 * （3-2 骨架曾恒返回 LIVE，3-3 起改为状态表驱动，默认 OFFLINE。）
 * <p>
 * 【入站面】模拟平台回调的验签协议在 {@link SimulatedCallbackSigner}，
 * 回调处理在 inbound 包的 SimulatedCallbackService —— 本类只管出站端口 + 状态驱动。
 * <p>
 * 【线程安全】所有状态保存在 ConcurrentHashMap —— 出站调用可能来自请求线程与平台同步线程（3-3 异步联动）。
 */
@Slf4j
public class SimulatedPlatformAdapter implements LivePlatformGateway, PlatformLiveStateDriver {

    /** 模拟流地址前缀：一眼可辨"这是模拟平台"，不会误当真实 CDN 地址 */
    private static final String STREAM_BASE_URL = "http://simulated.platform.local/live/";

    /** 直播状态表：externalRoomId → 直播状态；未出现过的房间按 OFFLINE 处理 */
    private final Map<String, PlatformLiveState> liveStates = new ConcurrentHashMap<>();

    /** 已绑定的商品：externalRoomId → (goodsId → 平台商品引用) */
    private final Map<String, Map<Long, PlatformProductRef>> boundProducts = new ConcurrentHashMap<>();

    /** 已回传的竞拍结果：goodsId → (结果, 本地接收时刻)；后写覆盖先写 */
    private final Map<Long, ReportedResult> reportedResults = new ConcurrentHashMap<>();

    private final PlatformClockAligner clockAligner;

    public SimulatedPlatformAdapter(PlatformClockAligner clockAligner) {
        if (clockAligner == null) {
            throw new IllegalArgumentException("clockAligner 不能为空（应注入 3-1 统一时钟对齐器）");
        }
        this.clockAligner = clockAligner;
    }

    /**
     * 查询房间在模拟平台上的直播状态：状态表驱动，未出现过的房间默认 OFFLINE。
     * 开播 / 下播同步（markLive / markOffline）会改写这张表。
     */
    @Override
    public PlatformLiveState queryLiveState(PlatformRoom room) {
        return liveStates.getOrDefault(room.externalRoomId(), PlatformLiveState.OFFLINE);
    }

    /** 本地开播成功 → 模拟平台置为 LIVE */
    @Override
    public void markLive(PlatformRoom room) {
        liveStates.put(room.externalRoomId(), PlatformLiveState.LIVE);
        log.info("模拟平台直播状态置为 LIVE room={}", room.externalRoomId());
    }

    /** 本地下播成功 → 模拟平台置为 OFFLINE */
    @Override
    public void markOffline(PlatformRoom room) {
        liveStates.put(room.externalRoomId(), PlatformLiveState.OFFLINE);
        log.info("模拟平台直播状态置为 OFFLINE room={}", room.externalRoomId());
    }

    /**
     * 返回按房间号可辨的模拟推拉流地址（token 固定 "simulated"，不是真凭证）。
     * 真实平台的地址常带时效签名，属于敏感信息，本实现与日志都不输出明文地址。
     */
    @Override
    public PlatformStreamInfo getStreamInfo(PlatformRoom room) {
        String roomId = room.externalRoomId();
        return new PlatformStreamInfo(
                STREAM_BASE_URL + roomId + "/push?token=simulated-push",
                STREAM_BASE_URL + roomId + "/play?token=simulated-play");
    }

    /**
     * 绑定竞拍商品：同一房间同一 goodsId 重复绑定返回同一个 ref（幂等，调用方可安全重试）。
     * 用 "sim-product-{房间号}-{goodsId}" 作为平台侧商品 ID。
     */
    @Override
    public PlatformProductRef bindProduct(PlatformRoom room, long goodsId) {
        if (goodsId <= 0) {
            throw new IllegalArgumentException("goodsId 必须为正数");
        }
        PlatformProductRef ref = new PlatformProductRef(
                "sim-product-" + room.externalRoomId() + "-" + goodsId);
        boundProducts
                .computeIfAbsent(room.externalRoomId(), k -> new ConcurrentHashMap<>())
                .put(goodsId, ref);
        log.info("模拟平台绑定商品 room={}, goodsId={}, ref={}",
                room.externalRoomId(), goodsId, ref.externalProductId());
        return ref;
    }

    /** 解绑：幂等，重复解绑 / 从未绑定都视为成功（与真实平台"删除不存在资源"的兜底语义一致） */
    @Override
    public void unbindProduct(PlatformRoom room, PlatformProductRef productRef) {
        Map<Long, PlatformProductRef> roomProducts = boundProducts.get(room.externalRoomId());
        if (roomProducts != null) {
            roomProducts.values().remove(productRef);
        }
    }

    /**
     * 回传竞拍结果：记录结果与本地接收时刻（取自 3-1 统一时钟对齐器）。
     * 3-3 起由落锤同步任务调用；诊断端点与单测据此观察回传是否到达。
     */
    @Override
    public void reportBidResult(PlatformBidResult result) {
        reportedResults.put(result.goodsId(), new ReportedResult(result, clockAligner.nowMillis()));
        log.info("模拟平台收到竞拍结果回传 goodsId={}, sold={}, finalPrice={}, winnerUserId={}",
                result.goodsId(), result.sold(), result.finalPrice(), result.winnerUserId());
    }

    /** 当前绑定在房间上的商品 ID 快照（诊断端点 / 单测用），只读不可变 */
    public Set<Long> boundGoodsIds(PlatformRoom room) {
        Map<Long, PlatformProductRef> roomProducts = boundProducts.get(room.externalRoomId());
        return roomProducts == null ? Set.of() : Set.copyOf(roomProducts.keySet());
    }

    /** 读取某拍品最近一次回传的结果；从未回传返回 null（诊断端点 / 单测用） */
    public PlatformBidResult reportedResult(long goodsId) {
        ReportedResult reported = reportedResults.get(goodsId);
        return reported == null ? null : reported.result();
    }

    /** 读取某拍品最近一次回传在本地时钟下的接收时刻；从未回传返回 0（诊断端点 / 单测用） */
    public long reportedAtMillis(long goodsId) {
        ReportedResult reported = reportedResults.get(goodsId);
        return reported == null ? 0L : reported.receivedAtMillis();
    }

    private record ReportedResult(PlatformBidResult result, long receivedAtMillis) {
    }
}
