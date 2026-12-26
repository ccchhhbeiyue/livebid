package com.chaos.livebid.room.controller;

import com.chaos.livebid.api.PlatformViewerEventMessage;
import com.chaos.livebid.api.RoomCommandApi;
import com.chaos.livebid.api.RoomQueryApi;
import com.chaos.livebid.api.internal.RoomCodeResponse;
import com.chaos.livebid.room.listener.RoomViewerEventListener;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * room 服务的内部接口控制器（阶段4 新增）：Feign 调用入口，只暴露 /internal/rooms/**。
 * <p>
 * 【为什么直接返回裸数据而不是 Result&lt;T&gt;】
 * 网关没有 /internal 路由，调用方只有 livebid-remote 的 Feign 客户端，
 * 不需要外层错误码信封；业务异常照旧由 GlobalExceptionHandler 翻译成 Result + HTTP 状态，
 * Feign 端以 FeignException 抛出（例如记录不存在返回非 2xx）。内部契约以 HTTP 语义为准。
 * 【为什么委托给 RoomQueryApi / RoomCommandApi 的本地实现】
 * 与拆分前的调用链一字不差：onViewerEvent 委托给 RoomViewerEventListener（进房计数），
 * 查询/命令委托给本地 Impl —— 远程调用只是把「同进程注入」换成了「HTTP 转发」，
 * 业务规则仍然只住在数据的主人这里。
 * <p>
 * 【安全兜底】
 * 外部无法直达本组接口：网关路由表里没有 /internal/**；
 * 即使有人绕过网关直连 8082 端口，InternalTokenFilter 也会校验 X-Internal-Token（401 拒绝）。
 */
@RestController
@RequestMapping("/internal/rooms")
public class RoomInternalController {

    private final RoomQueryApi roomQueryApi;
    private final RoomCommandApi roomCommandApi;
    private final RoomViewerEventListener roomViewerEventListener;

    public RoomInternalController(RoomQueryApi roomQueryApi,
                                  RoomCommandApi roomCommandApi,
                                  RoomViewerEventListener roomViewerEventListener) {
        this.roomQueryApi = roomQueryApi;
        this.roomCommandApi = roomCommandApi;
        this.roomViewerEventListener = roomViewerEventListener;
    }

    /** 房间是否存在（GET /internal/rooms/{roomId}/exists） */
    @GetMapping(value = "/{roomId}/exists", produces = MediaType.APPLICATION_JSON_VALUE)
    public boolean exists(@PathVariable("roomId") Long roomId) {
        return roomQueryApi.existsById(roomId);
    }

    /** 房间是否直播中（GET /internal/rooms/{roomId}/living） */
    @GetMapping(value = "/{roomId}/living", produces = MediaType.APPLICATION_JSON_VALUE)
    public boolean living(@PathVariable("roomId") Long roomId) {
        return roomQueryApi.isLiving(roomId);
    }

    /** 按内部主键查对外房间号（GET /internal/rooms/{roomId}/room-code） */
    @GetMapping(value = "/{roomId}/room-code", produces = MediaType.APPLICATION_JSON_VALUE)
    public RoomCodeResponse roomCode(@PathVariable("roomId") Long roomId) {
        return new RoomCodeResponse(roomQueryApi.findRoomCodeById(roomId));
    }

    /** 回写当前拍品（POST /internal/rooms/{roomId}/current-goods?goodsId=） */
    @PostMapping(value = "/{roomId}/current-goods", produces = MediaType.APPLICATION_JSON_VALUE)
    public int updateCurrentGoods(@PathVariable("roomId") Long roomId,
                                  @RequestParam("goodsId") Long goodsId) {
        return roomCommandApi.updateCurrentGoods(roomId, goodsId);
    }

    /** 清空当前拍品（DELETE /internal/rooms/{roomId}/current-goods?goodsId=） */
    @DeleteMapping(value = "/{roomId}/current-goods", produces = MediaType.APPLICATION_JSON_VALUE)
    public int clearCurrentGoods(@PathVariable("roomId") Long roomId,
                                 @RequestParam("goodsId") Long goodsId) {
        return roomCommandApi.clearCurrentGoods(roomId, goodsId);
    }

    /** 转发平台观众事件（POST /internal/rooms/viewer-events）→ 房间域监听者 */
    @PostMapping("/viewer-events")
    public void viewerEvent(@RequestBody PlatformViewerEventMessage event) {
        roomViewerEventListener.onViewerEvent(event);
    }
}
