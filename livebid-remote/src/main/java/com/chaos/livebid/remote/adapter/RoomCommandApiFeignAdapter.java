package com.chaos.livebid.remote.adapter;

import com.chaos.livebid.api.RoomCommandApi;
import com.chaos.livebid.remote.client.RoomInternalClient;
import org.springframework.stereotype.Component;

/**
 * {@link RoomCommandApi} 的远程适配器：Feign 调用 livebid-room 的内部写接口（阶段4）。
 * <p>
 * 【事务语义的变化（照实记下）】
 * 拆分前两个写（拍品状态 + 房间当前拍品）同处一个本地事务；拆分后
 * 这里的 Feign 调用是独立 HTTP 请求，room 侧立即提交，调用方回滚不再连带撤销它。
 * 开拍场景的补偿方向：返回 0 时调用方回滚本地事务并报错，房间没被改动；
 * 若 HTTP 成功但调用方本地事务失败，房间会短暂指向一件未开拍的拍品 ——
 * 这是阶段4 有意接受的一致性窗口（无分布式事务），留给后续 Saga 化处理。
 * <p>
 * 【为什么保留 null 守卫】
 * 契约约定"参数不合法就命中 0 行"，与本地实现保持一字不差的失败方向。
 */
@Component
public class RoomCommandApiFeignAdapter implements RoomCommandApi {

    private final RoomInternalClient client;

    public RoomCommandApiFeignAdapter(RoomInternalClient client) {
        this.client = client;
    }

    @Override
    public int updateCurrentGoods(Long roomId, Long goodsId) {
        if (roomId == null || goodsId == null) {
            return 0;
        }
        return client.updateCurrentGoods(roomId, goodsId);
    }

    @Override
    public int clearCurrentGoods(Long roomId, Long goodsId) {
        if (roomId == null || goodsId == null) {
            return 0;
        }
        return client.clearCurrentGoods(roomId, goodsId);
    }
}
