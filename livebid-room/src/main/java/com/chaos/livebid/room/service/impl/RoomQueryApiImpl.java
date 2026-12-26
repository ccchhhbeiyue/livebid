package com.chaos.livebid.room.service.impl;

import com.chaos.livebid.api.RoomQueryApi;
import com.chaos.livebid.room.mapper.LiveRoomMapper;
import org.springframework.stereotype.Component;

/**
 * {@link RoomQueryApi} 的房间域实现。
 * <p>
 * 与 user 域的 CurrentUserApiImpl 同一个装配模式：契约在 api、实现在数据的主人这里、
 * 运行期由 app 的组件扫描（@SpringBootApplication 在 com.chaos.livebid 根包）装配进
 * 调用方的构造器。业务模块之间编译期互不可见，依赖方向永远指向 api。
 * <p>
 * 刻意薄：一行转调 + 计数转布尔，没有任何业务规则 ——
 * 跨域契约的实现层只该是"数据主人的一次代言"，规则属于调用方自己的域。
 */
@Component
public class RoomQueryApiImpl implements RoomQueryApi {

    private final LiveRoomMapper liveRoomMapper;

    public RoomQueryApiImpl(LiveRoomMapper liveRoomMapper) {
        this.liveRoomMapper = liveRoomMapper;
    }

    @Override
    public boolean existsById(Long roomId) {
        // null 视同不存在：契约的失败方向是"查不到就当没有"，
        // 让调用方拿到 false 去报 400，而不是把 NPE 抛回它域里变成 500。
        if (roomId == null) {
            return false;
        }
        return liveRoomMapper.countById(roomId) > 0;
    }

    @Override
    public boolean isLiving(Long roomId) {
        // 同 existsById 的 null 守卫：参数不合法就当"不在直播中"，交调用方去报 409。
        if (roomId == null) {
            return false;
        }
        return liveRoomMapper.countLivingById(roomId) > 0;
    }

    @Override
    public String findRoomCodeById(Long roomId) {
        // 同款 null 守卫：参数不合法就当"查不到"，返回 null 交调用方跳过。
        if (roomId == null) {
            return null;
        }
        return liveRoomMapper.selectRoomCodeById(roomId);
    }
}
