package com.chaos.livebid.auction.controller;

import com.chaos.livebid.auction.dto.AuctionGoodsSaveRequest;
import com.chaos.livebid.auction.entity.AuctionGoods;
import com.chaos.livebid.auction.service.AuctionGoodsService;
import com.chaos.livebid.common.api.Result;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/goods")
public class AuctionGoodsController {

    /** 与 service 层一致采用构造器注入，理由见 AuctionGoodsServiceImpl */
    private final AuctionGoodsService auctionGoodsService;

    public AuctionGoodsController(AuctionGoodsService auctionGoodsService) {
        this.auctionGoodsService = auctionGoodsService;
    }

    /**
     * 新增拍品。
     * <p>
     * 返回新建的 goodsId，而不是空 Result.success()。
     * 旧实现丢弃了业务数据，前端创建完只能重新拉列表找自己那条 ——
     * 多一次往返，且在并发下可能定位错（列表按时间排序时刚插入的位置不确定）。
     * <p>
     * 【为什么不用严格的 REST（201 + Location 头）】
     * 这是一个有意识的偏离，不是没做到。Location 头的价值在于"客户端可以拿着它
     * 去 GET 新资源"，而 SPA 前端创建成功后通常直接用手里的 id 更新本地状态或跳转，
     * 不会去解析这个头。代价（多一个需要构造 URI 的环节、前端多一种响应形态）
     * 换不到实际收益，所以统一走 200 + Result。将来若开放给第三方调用，再补 201。
     * <p>
     * 【@Valid 到底做了什么】
     * 它让 Spring 在<b>进方法之前</b>就把请求体交给校验器跑一遍 DTO 上的注解，
     * 不通过则抛 MethodArgumentNotValidException，由全局处理器转成 400。
     * 所以 controller 方法体里看不到一行校验代码 —— 参数能进来就已经是合法的。
     * 注意：少了 @Valid，注解写得再全也不会执行，且没有任何报错。
     */
    @PostMapping
    public Result<Long> add(@Valid @RequestBody AuctionGoodsSaveRequest request) {
        // 只记关键字段而不是整个对象：detail 可能是十几 KB 的图文，
        // 整个打进日志会把真正有用的信息冲走
        log.info("新增拍品 roomId={}, sellerId={}, goodsName={}",
                request.getRoomId(), request.getSellerId(), request.getGoodsName());
        return Result.success(auctionGoodsService.add(request));
    }

    /**
     * 编辑拍品。
     * <p>
     * 【ID 只能来自路径】
     * 旧实现里 controller 要写一行 setGoodsId(路径值) 去覆盖 body 里的 ID，
     * 因为当路径和请求体都能表达 ID 时，两者不一致就是一处越权漏洞（IDOR）——
     * 攻击者把 URL 指向自己的拍品、body 里塞别人的 ID，后端只读 body 就会改到别人的数据。
     * 那行覆盖是对的，但它依赖"有人记得写"。
     * 现在 AuctionGoodsSaveRequest 里根本没有 goodsId 字段，
     * body 无处存放一个可能与路径冲突的 ID —— 规则从"记得覆盖"升级为"无法表达"。
     */
    @PutMapping("/{goodsId}")
    public Result<Void> update(@PathVariable Long goodsId,
                               @Valid @RequestBody AuctionGoodsSaveRequest request) {
        log.info("编辑拍品 goodsId={}", goodsId);
        auctionGoodsService.update(goodsId, request);
        return Result.success();
    }

    /**
     * 删除拍品（仅未开始状态可删）。
     * <p>
     * 参数类型从 Integer 改为 Long：必须与实体主键类型一致。
     * 用 Integer 接收 BIGINT 时，ID 超过 21 亿会直接 400，
     * 而这类问题往往到线上、且只在个别大 ID 上复现，排查成本极高。
     */
    @DeleteMapping("/{goodsId}")
    public Result<Void> delete(@PathVariable Long goodsId) {
        log.info("删除拍品 goodsId={}", goodsId);
        auctionGoodsService.delete(goodsId);
        return Result.success();
    }

    /** 拍品详情。竞拍中数据以 Redis 为权威，本接口返回的是 MySQL 快照，阶段1-3 会补实时字段 */
    @GetMapping("/{goodsId}")
    public Result<AuctionGoods> getById(@PathVariable Long goodsId) {
        return Result.success(auctionGoodsService.getById(goodsId));
    }

    /**
     * 按房间查拍品列表，status 可选。
     * <p>
     * 注意：status 不传 == 查全部，传 0 == 只查未开始。
     * 这里"缺省即不过滤"是刻意选择，因为前端首屏要一次拿到全部拍品卡片自己分组；
     * 但要清楚它的另一面：无法表达"我要 status 为 NULL 的记录"。
     * 当这两种需求同时存在时，正解是引入显式的查询对象（statusIn=[0,1] 之类），
     * 而不是把可选参数堆到七个。阶段1-2 房间接口会有这个改造。
     */
    @GetMapping
    public Result<List<AuctionGoods>> listByRoom(@RequestParam Long roomId,
                                                 @RequestParam(required = false) Integer status) {
        List<AuctionGoods> list = auctionGoodsService.listByRoom(roomId, status);
        return Result.success(list);
    }
}
