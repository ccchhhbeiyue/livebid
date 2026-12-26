package com.chaos.livebid.platform.sync;

import com.chaos.livebid.api.PlatformBidResultCommand;
import com.chaos.livebid.api.PlatformSyncApi;
import com.chaos.livebid.api.RoomQueryApi;
import com.chaos.livebid.platform.gateway.LivePlatformGateway;
import com.chaos.livebid.platform.gateway.PlatformLiveStateDriver;
import com.chaos.livebid.platform.model.PlatformBidResult;
import com.chaos.livebid.platform.model.PlatformProductRef;
import com.chaos.livebid.platform.model.PlatformRoom;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Executor;

/**
 * 平台出站联动实现（3-3）：把 room / auction 的业务事实同步到直播平台。
 * <p>
 * 【为什么必须异步 + 吞异常】
 * 开播、开拍、落锤是本系统的核心事实，已经提交进 DB；平台同步只是"通知外边"。
 * 平台的限流、超时、未接入（douyin 插槽）如果反向阻塞或打爆业务请求，
 * 等于让外部依赖的故障升级成核心链路故障。所以：
 * 调用线程上只做 {@code executor.execute} 入队，真正的平台调用在独立单线程上执行；
 * 入队被拒（线程池已关停）也只记 WARN，不向调用方抛异常。
 * <p>
 * 【为什么单线程 FIFO】
 * 开播 → 开拍绑定 → 落锤回传 → 下播 有天然的时间顺序，单线程保证它们按业务发生的顺序到达平台；
 * 而平台调用本身是低频动作，单线程吞吐足够，不值得为并行引入乱序与并发冲突。
 * <p>
 * 【失败重试】
 * 每个平台动作最多尝试 {@value #MAX_ATTEMPTS} 次（首次 + 2 次重试，间隔
 * {@value #RETRY_DELAY_MILLIS}ms），全部失败后由任务壳记 ERROR 并带堆栈，调用方无感知。
 * 重试的前提是端口语义幂等（bindProduct / unbindProduct / reportBidResult 的约定见 LivePlatformGateway）。
 * <p>
 * 【状态驱动是可选的】
 * 开播 / 下播同步需要 {@link PlatformLiveStateDriver}（仅模拟适配器实现）：真实平台的直播状态由平台决定，
 * 本地驱动不了，stateDriver 为 null 时该两步直接跳过（DEBUG）；
 * 绑商品 / 回传结果等平台真实支持的能力仍照常走 {@link LivePlatformGateway}。
 */
@Slf4j
public class PlatformSyncServiceImpl implements PlatformSyncApi {

    /** 单个平台动作最多尝试次数（首次 + 2 次重试） */
    static final int MAX_ATTEMPTS = 3;

    /** 两次尝试之间的间隔（毫秒）：在平台同步线程上等待，不占用任何业务线程 */
    static final long RETRY_DELAY_MILLIS = 100L;

    private final LivePlatformGateway gateway;
    private final PlatformLiveStateDriver stateDriver;
    private final RoomQueryApi roomQueryApi;
    private final Executor outboundExecutor;

    /**
     * @param gateway          平台出站端口（必填）
     * @param stateDriver      模拟平台状态驱动能力；真实平台适配器不实现，传 null 表示跳过开播/下播状态同步
     * @param roomQueryApi     按内部 roomId 反查对外 roomCode（必填）
     * @param outboundExecutor 平台同步所用线程池（必填；单测可传同线程 Executor 同步执行）
     */
    public PlatformSyncServiceImpl(LivePlatformGateway gateway,
                                   PlatformLiveStateDriver stateDriver,
                                   RoomQueryApi roomQueryApi,
                                   Executor outboundExecutor) {
        if (gateway == null) {
            throw new IllegalArgumentException("gateway 不能为空");
        }
        if (roomQueryApi == null) {
            throw new IllegalArgumentException("roomQueryApi 不能为空");
        }
        if (outboundExecutor == null) {
            throw new IllegalArgumentException("outboundExecutor 不能为空");
        }
        this.gateway = gateway;
        this.stateDriver = stateDriver;
        this.roomQueryApi = roomQueryApi;
        this.outboundExecutor = outboundExecutor;
    }

    @Override
    public void onRoomLiveStarted(String roomCode) {
        dispatch("开播状态同步", roomCode, () -> {
            if (stateDriver == null) {
                log.debug("当前平台适配器不支持本地状态驱动，跳过开播同步 roomCode={}", roomCode);
                return;
            }
            PlatformRoom room = new PlatformRoom(roomCode);
            retry("驱动模拟平台开播态", () -> stateDriver.markLive(room));
        });
    }

    @Override
    public void onRoomLiveStopped(String roomCode) {
        dispatch("下播状态同步", roomCode, () -> {
            if (stateDriver == null) {
                log.debug("当前平台适配器不支持本地状态驱动，跳过下播同步 roomCode={}", roomCode);
                return;
            }
            PlatformRoom room = new PlatformRoom(roomCode);
            retry("驱动模拟平台下播态", () -> stateDriver.markOffline(room));
        });
    }

    @Override
    public void onGoodsAuctionStarted(long roomId, long goodsId) {
        dispatch("开拍绑定商品", goodsId, () -> {
            String roomCode = roomQueryApi.findRoomCodeById(roomId);
            if (roomCode == null || roomCode.isBlank()) {
                log.warn("平台同步开拍绑定跳过：房间不存在 roomId={}, goodsId={}", roomId, goodsId);
                return;
            }
            PlatformRoom room = new PlatformRoom(roomCode);
            retry("绑定平台商品", () -> gateway.bindProduct(room, goodsId));
        });
    }

    @Override
    public void onGoodsAuctionSettled(PlatformBidResultCommand command) {
        if (command == null) {
            log.warn("平台同步落锤收到空命令，忽略");
            return;
        }
        dispatch("落锤回传", command.goodsId(), () -> {
            String roomCode = roomQueryApi.findRoomCodeById(command.roomId());
            if (roomCode == null || roomCode.isBlank()) {
                log.warn("平台同步落锤回传跳过：房间不存在 roomId={}, goodsId={}",
                        command.roomId(), command.goodsId());
                return;
            }
            PlatformRoom room = new PlatformRoom(roomCode);
            // 三步放在同一个重试动作里：任一步失败就整段重跑。
            // bindProduct 幂等（开拍时已绑过，这里重取同一个 ref 同时兜底"开拍同步失败"的情况），
            // reportBidResult / unbindProduct 同样幂等 —— 真实平台适配器须兑现同样的幂等约定。
            retry("回传竞拍结果并解绑商品", () -> {
                PlatformProductRef ref = gateway.bindProduct(room, command.goodsId());
                gateway.reportBidResult(new PlatformBidResult(
                        room, ref, command.goodsId(), command.sold(), command.winnerUserId(),
                        command.finalPrice(), command.bidCount(), command.settledAtMillis()));
                gateway.unbindProduct(room, ref);
            });
        });
    }

    /**
     * 把平台动作提交到独立线程。调用线程只做入队：
     * 任务体异常在壳里记 ERROR 吞掉，入队被拒（如线程池已关停）记 WARN 吞掉 —— 调用方永远不感知失败。
     */
    private void dispatch(String action, Object detail, Runnable task) {
        try {
            outboundExecutor.execute(() -> {
                try {
                    task.run();
                } catch (Exception e) {
                    log.error("平台同步失败（不影响业务主链路）{} detail={} 原因={}",
                            action, detail, e.getMessage(), e);
                }
            });
        } catch (Exception e) {
            log.warn("平台同步任务提交被拒绝 {} detail={} 原因={}", action, detail, e.getMessage());
        }
    }

    /**
     * 最多尝试 {@link #MAX_ATTEMPTS} 次的立即重试（间隔 {@link #RETRY_DELAY_MILLIS}ms）。
     * 最终失败抛出，由 {@link #dispatch} 的任务壳统一记 ERROR —— 异常不出任务体。
     */
    private void retry(String action, Runnable op) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                op.run();
                return;
            } catch (Exception e) {
                if (attempt == MAX_ATTEMPTS) {
                    throw new IllegalStateException(action + " 重试 " + MAX_ATTEMPTS + " 次仍失败", e);
                }
                log.warn("{} 第 {}/{} 次失败，将重试：{}", action, attempt, MAX_ATTEMPTS, e.getMessage());
                sleepQuietly();
            }
        }
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(RETRY_DELAY_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("平台同步重试等待被中断", e);
        }
    }
}
