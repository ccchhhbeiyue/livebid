package com.chaos.livebid.notify.redis;

import java.nio.charset.StandardCharsets;

/**
 * 房间事件的 Redis 频道名（1-5/w2）。
 * <p>
 * 【为什么频道按房间拆，而不是全站一个频道】
 * 全站一个频道意味着每次出价所有实例都要收一遍、再按 roomId 过滤掉绝大部分。
 * 按房间拆配合模式订阅 {@code livebid:events:room:*}，
 * 收下来直接就是本房间的，不必再解析一次再丢弃。
 * <p>
 * 【为什么用模式订阅而不是逐个房间订阅】
 * 房间是动态开出来的，逐个订阅就要在"房间开播"时发一条订阅指令、
 * 下播时退订 —— 而退订失败的房间会一直收到事件，内存里慢慢堆满没人看的连接。
 * 模式订阅是一次性的，房间增减不需要任何协调。
 */
public final class RoomEventChannel {

    /** 频道前缀，完整频道为 {@code livebid:events:room:{roomId}}。 */
    private static final String PREFIX = "livebid:events:room:";

    /** 模式订阅用的通配频道。 */
    public static final String PATTERN = PREFIX + "*";

    private RoomEventChannel() {
    }

    /**
     * 某房间的事件频道。
     *
     * @param roomId 房间内部主键
     */
    public static String of(long roomId) {
        return PREFIX + roomId;
    }

    /**
     * 从频道名反解 roomId。
     *
     * @param channel Redis 收到的频道名（字节）
     * @return 解析不出合法 roomId 时返回 null（频道被别处写入、格式变了）
     */
    public static Long roomIdOf(byte[] channel) {
        if (channel == null) {
            return null;
        }
        String name = new String(channel, StandardCharsets.UTF_8);
        if (!name.startsWith(PREFIX)) {
            return null;
        }
        try {
            return Long.valueOf(name.substring(PREFIX.length()));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
