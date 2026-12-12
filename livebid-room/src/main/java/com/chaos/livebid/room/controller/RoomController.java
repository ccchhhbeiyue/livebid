package com.chaos.livebid.room.controller;

import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.room.dto.RoomCreateRequest;
import com.chaos.livebid.room.dto.RoomPageQuery;
import com.chaos.livebid.room.entity.LiveRoom;
import com.chaos.livebid.room.service.RoomService;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 直播间接口。
 * <p>
 * 【路径里的标识是 roomCode，不是 roomId】
 * GET /rooms/{roomCode} —— 内部主键永不出现在 URL（防枚举 + 防业务量泄漏），
 * 这是 room 与 goods（GET /goods/{goodsId}）的第一个显性差异：
 * goods 没有对外短码，roomId 枚举风险已由"拍品必须挂房间、房间号不可猜"间接缓解；
 * room 自己是入口，必须直接设防。
 */
@Slf4j
@RestController
@RequestMapping("/rooms")
public class RoomController {

    private final RoomService roomService;

    /** 构造器注入，理由见 AuctionGoodsController */
    public RoomController(RoomService roomService) {
        this.roomService = roomService;
    }

    /**
     * 创建直播间，返回对外房间号 roomCode。
     * <p>
     * 返回 String 而非新建实体：客户端此刻只需要"拿什么去访问这个房间"，
     * 完整状态（在线数、当前拍品）应该走详情接口按需获取 ——
     * 把创建响应做肥，等于让写接口兼职读接口，两处维护同一份数据形状。
     */
    @PostMapping
    public Result<String> create(@Valid @RequestBody RoomCreateRequest request) {
        // anchorId 不在日志参数里：它不来自请求体，service 入库后自己会记
        log.info("创建直播间 roomTitle={}", request.getRoomTitle());
        return Result.success(roomService.create(request));
    }

    /**
     * 房间详情。公开读（白名单 GET /rooms/**），观众未登录也能看。
     * <p>
     * 出参暂用实体：与 goods 详情同一决策 —— 等阶段1-8 前端明确展示需求再收 VO，
     * 现在造 VO 只是照抄实体，没有信息量。
     */
    @GetMapping("/{roomCode}")
    public Result<LiveRoom> getByRoomCode(@PathVariable String roomCode) {
        return Result.success(roomService.getByRoomCode(roomCode));
    }

    /**
     * 开播。POST 而非 PUT：这是对资源的命令（动作），不是提交一份新的资源表示；
     * 动作型子资源（/start /stop）用 POST 是各大开放平台的通行做法。
     * 请求体为空：开播不需要任何参数，身份、归属、状态全部由服务端自证 ——
     * 客户端能表达的只有“我要开播”这个意图本身。
     */
    @PostMapping("/{roomCode}/start")
    public Result<Void> start(@PathVariable String roomCode) {
        log.info("开播请求 roomCode={}", roomCode);
        roomService.start(roomCode);
        return Result.success();
    }

    /** 下播。主播本人或运营强制（审核权），守卫与归因全在 service */
    @PostMapping("/{roomCode}/stop")
    public Result<Void> stop(@PathVariable String roomCode) {
        log.info("下播请求 roomCode={}", roomCode);
        roomService.stop(roomCode);
        return Result.success();
    }

    /**
     * 广场分页列表。公开读（白名单 GET /rooms）。
     * <pre>{@code GET /rooms?status=1&pageNum=1&pageSize=20}</pre>
     * @ParameterObject 把查询对象展开成独立参数写进文档，@Valid 拦 BindException 转 400 ——
     * 两者与 goods 分页接口的同款取舍，理由见 AuctionGoodsController#pageByRoom 注释。
     */
    @GetMapping
    public Result<PageResult<LiveRoom>> page(@Valid @ParameterObject RoomPageQuery query) {
        return Result.success(roomService.page(query));
    }
}
