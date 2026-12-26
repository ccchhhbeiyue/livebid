package com.chaos.livebid.api.internal;

/**
 * 内部接口响应体：按内部主键查对外房间号（{@code GET /internal/rooms/{roomId}/room-code}）。
 * <p>
 * 【为什么用包装 record 而不是直接返回 String】
 * room 不存在时 ResponseBody 需要表达"没有"：裸 String 返回 null 在 HTTP 层是空响应体，
 * Feign 解码成 null 还是 "" 依赖协商细节，容易在调用方悄悄变成空串判断。
 * 包一层 record 后 JSON 永远是 {@code {"roomCode": null}}，null 语义明确。
 * <p>
 * 【为什么放在 livebid-api 的 internal 子包】
 * 这个 DTO 同时被被调用方（livebid-room 的 RoomInternalController）
 * 与调用方（livebid-remote 的 RoomInternalClient）引用；room 不依赖 livebid-remote，
 * 所以只能放在双方共同可见的契约层。
 */
public record RoomCodeResponse(String roomCode) {
}
