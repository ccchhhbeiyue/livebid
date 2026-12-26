package com.chaos.livebid.remote.adapter;

import com.chaos.livebid.api.RoomQueryApi;
import com.chaos.livebid.api.internal.RoomCodeResponse;
import com.chaos.livebid.remote.client.RoomInternalClient;
import org.springframework.stereotype.Component;

/**
 * {@link RoomQueryApi} 的远程适配器：同进程契约实现换成 Feign 调用 livebid-room（阶段4）。
 * <p>
 * 【为什么保留 null 守卫】
 * 单体内的 RoomQueryApiImpl 对 null 入参的语义是"查不到就当没有"（false / null），
 * 契约的失败方向不能因为换了传输层而改变 —— 否则调用方原以为会拿到 false 的分支
 * 会变成 Feign 发 /internal/rooms/null/exists 触发 400 异常。
 * <p>
 * 【为什么没有被调用方（room）也注册它】
 * 本类在 livebid-remote 模块里，只有依赖远程调用的服务（auction / notify / platform）
 * 才把本模块打进 classpath；room 自己保留本地 RoomQueryApiImpl，不会与它冲突。
 */
@Component
public class RoomQueryApiFeignAdapter implements RoomQueryApi {

    private final RoomInternalClient client;

    public RoomQueryApiFeignAdapter(RoomInternalClient client) {
        this.client = client;
    }

    @Override
    public boolean existsById(Long roomId) {
        if (roomId == null) {
            return false;
        }
        return client.exists(roomId);
    }

    @Override
    public boolean isLiving(Long roomId) {
        if (roomId == null) {
            return false;
        }
        return client.isLiving(roomId);
    }

    @Override
    public String findRoomCodeById(Long roomId) {
        if (roomId == null) {
            return null;
        }
        RoomCodeResponse response = client.findRoomCode(roomId);
        return response == null ? null : response.roomCode();
    }
}
