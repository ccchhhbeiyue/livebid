package com.chaos.livebid.remote.client;

import com.chaos.livebid.api.PlatformViewerEventMessage;
import com.chaos.livebid.api.internal.RoomCodeResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * room 服务的内部接口 Feign 客户端（阶段4 新增）。
 * <p>
 * 【为什么端点都在 /internal/rooms/** 下】
 * 这些接口只给服务间调用用：网关没有 /internal 路由（公网打不进来），
 * 服务侧 InternalTokenFilter 再校验 X-Internal-Token（本模块的拦截器统一加头）。
 * <p>
 * 【为什么 produces 显式声明 application/json】
 * 服务端返回 primitives（boolean / int）时，若不带 Accept: application/json，
 * Spring MVC 可能挑中 StringHttpMessageConverter 写成 text/plain "true"，
 * Feign 端按 boolean 解码就对不上。两侧都钉死 JSON，省掉一次协议协商。
 * <p>
 * 【为什么每个方法都有显式 @PathVariable("...") 名】
 * Feign 的 SpringMvcContract 编译期靠注解 value 拿路径变量名，
 * 省略后依赖 -parameters 编译参数，换个构建环境就报 "Path variable name not specified"。
 */
@FeignClient(name = "livebid-room", contextId = "roomInternalClient", path = "/internal/rooms")
public interface RoomInternalClient {

    /** 房间是否存在（RoomQueryApi.existsById） */
    @GetMapping(value = "/{roomId}/exists", produces = MediaType.APPLICATION_JSON_VALUE)
    boolean exists(@PathVariable("roomId") Long roomId);

    /** 房间是否直播中（RoomQueryApi.isLiving） */
    @GetMapping(value = "/{roomId}/living", produces = MediaType.APPLICATION_JSON_VALUE)
    boolean isLiving(@PathVariable("roomId") Long roomId);

    /** 按内部主键查对外房间号（RoomQueryApi.findRoomCodeById） */
    @GetMapping(value = "/{roomId}/room-code", produces = MediaType.APPLICATION_JSON_VALUE)
    RoomCodeResponse findRoomCode(@PathVariable("roomId") Long roomId);

    /** 回写房间当前拍品（RoomCommandApi.updateCurrentGoods，返回影响行数） */
    @PostMapping(value = "/{roomId}/current-goods", produces = MediaType.APPLICATION_JSON_VALUE)
    int updateCurrentGoods(@PathVariable("roomId") Long roomId,
                           @RequestParam("goodsId") Long goodsId);

    /** 清空房间当前拍品（RoomCommandApi.clearCurrentGoods，返回影响行数） */
    @DeleteMapping(value = "/{roomId}/current-goods", produces = MediaType.APPLICATION_JSON_VALUE)
    int clearCurrentGoods(@PathVariable("roomId") Long roomId,
                          @RequestParam("goodsId") Long goodsId);

    /** 转发平台观众事件（进房计数等，room 侧由 RoomViewerEventListener 处理） */
    @PostMapping("/viewer-events")
    void onViewerEvent(@RequestBody PlatformViewerEventMessage event);
}
