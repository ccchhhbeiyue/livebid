package com.chaos.livebid.room.service.impl;

import com.chaos.livebid.api.RoomCommandApi;
import com.chaos.livebid.room.mapper.LiveRoomMapper;
import org.springframework.stereotype.Component;

/**
 * {@link RoomCommandApi} 的房间域实现（写侧）。
 * <p>
 * 与 {@link RoomQueryApiImpl} 同一个装配模式：契约在 api、实现在数据主人这里、
 * 运行期由 app 组件扫描装配进调用方构造器。业务模块之间编译期互不可见。
 * <p>
 * 【刻意不加 @Transactional】
 * 本方法是跨域命令，调用方（auction 开拍）已在自己的 @Transactional 里。
 * 默认传播行为 REQUIRED 会让这里的 Mapper 调用自然加入调用方事务 ——
 * 两个写（拍品状态 + 房间当前拍品）同处一个本地事务，要么都成要么都滚。
 * 若在这里标 REQUIRES_NEW 反而开出独立事务，破坏原子性。
 * 阶段4 拆服务后本地事务失效，这里换成发命令消息 + 幂等消费（Saga），契约不变。
 */
@Component
public class RoomCommandApiImpl implements RoomCommandApi {

    private final LiveRoomMapper liveRoomMapper;

    public RoomCommandApiImpl(LiveRoomMapper liveRoomMapper) {
        this.liveRoomMapper = liveRoomMapper;
    }

    @Override
    public int updateCurrentGoods(Long roomId, Long goodsId) {
        // null 守卫：契约的失败方向是"参数不合法就命中 0 行"，
        // 让调用方拿到 0 去回滚，而不是把 NPE 抛回它域里变成 500。
        if (roomId == null || goodsId == null) {
            return 0;
        }
        return liveRoomMapper.updateCurrentGoods(roomId, goodsId);
    }

    @Override
    public int clearCurrentGoods(Long roomId, Long goodsId) {
        // 与 updateCurrentGoods 同一个 null 守卫：契约的失败方向是"参数不合法就命中 0 行"，
        // 而不是把 NPE 抛回调用方域里变成 500。
        if (roomId == null || goodsId == null) {
            return 0;
        }
        return liveRoomMapper.clearCurrentGoods(roomId, goodsId);
    }
}
