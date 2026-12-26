package com.chaos.livebid.auction.controller;

import com.chaos.livebid.api.RankEntry;
import com.chaos.livebid.auction.dto.BidRequest;
import com.chaos.livebid.auction.dto.BidResultVO;
import com.chaos.livebid.auction.dto.GoodsLiveVO;
import com.chaos.livebid.auction.service.BidRankService;
import com.chaos.livebid.auction.service.BidService;
import com.chaos.livebid.common.api.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 出价接口（b2）。
 * <p>
 * 【为什么单开一个 controller，而不塞进 AuctionGoodsController】
 * 与 BidService/AuctionGoodsService 分家同理：拍品管理是商家侧低频写，出价是观众侧高频洪峰，
 * 两者鉴权语义相反（前者拒观众、后者只放观众）。分开后各自的注解、日志策略、未来的限流
 * （429 出价过于频繁）都能独立演进，不会互相牵制。共享 /goods 前缀只是 URL 归组，不代表职责相同。
 * <p>
 * 【鉴权】POST /goods/** 不在白名单（白名单只放 GET），本端点自动要求令牌；
 * 角色授权（仅观众）在 service 层，与既有写操作把授权下沉到 service 的做法一致。
 * <p>
 * 【为什么这里不打日志】出价是高频接口，每次一条 INFO 会把真正有用的日志冲走；
 * 成功与拒绝的关键信息已由 BidServiceImpl 记录（且拒绝走异常，由全局处理器统一记）。
 */
@RestController
@RequestMapping("/goods")
@Validated
public class BidController {

    private final BidService bidService;
    private final BidRankService bidRankService;

    public BidController(BidService bidService, BidRankService bidRankService) {
        this.bidService = bidService;
        this.bidRankService = bidRankService;
    }

    /**
     * 出价。
     * <pre>{@code POST /goods/{goodsId}/bid  body: {bidPrice, requestId, clientTime}}</pre>
     * goodsId 只来自路径（同 update/delete 的 IDOR 防线）；出价人来自令牌，不在 body 里。
     * {@code @Valid} 让 bidPrice/requestId 的格式校验在进方法前完成。
     */
    @PostMapping("/{goodsId}/bid")
    public Result<BidResultVO> bid(@PathVariable Long goodsId,
                                   @Valid @RequestBody BidRequest request) {
        return Result.success(bidService.bid(goodsId, request));
    }

    /**
     * 出价排名（1-4）。
     * <pre>{@code GET /goods/{goodsId}/rank?top=10}</pre>
     * <p>
     * 【鉴权】GET /goods/** 在白名单内，观众未登录也能看排行榜 ——
     * 与拍品详情同一个口径：看热闹不需要登录，出价才需要。
     * <p>
     * 【为什么 top 有上界 100】
     * 不设上界时，调用方传 top=100000 就会让 Redis 把整个 ZSet 搬出来
     * （万人级竞拍是真实场景），一次请求几十 MB 的响应体是拒绝服务而不是功能。
     * 上界写在接口契约上并由校验注解强制，存储层不做静默截断。
     * <p>
     * 【为什么类上要加 @Validated】
     * {@code @Valid} 只对"带注解的对象参数"生效；写在方法参数上的 {@code @Min/@Max}
     * 需要类级 {@code @Validated} 才会被 Spring 的方法校验切面执行。
     * 少了它，注解一个都不会跑，且没有任何报错 —— 与 @Valid 漏写同款的静默失败。
     */
    @GetMapping("/{goodsId}/rank")
    public Result<List<RankEntry>> rank(@PathVariable Long goodsId,
                                        @RequestParam(defaultValue = "10")
                                        @Min(1) @Max(100) int top) {
        return Result.success(bidRankService.top(goodsId, top));
    }

    /**
     * 竞拍热态快照（2-1）。
     * <pre>{@code GET /goods/{goodsId}/live}</pre>
     * <p>
     * 【鉴权】与 rank 同口径：GET /goods/** 在白名单内，看热闹不需要登录。
     * 中途进房/刷新的人靠它对齐当前价、领先者、结束时刻与阶段；
     * “确认期”由前端按 endTimeMillis 与 quietMillis/confirmMillis 本地推算，
     * 不新增 WebSocket 事件。
     */
    @GetMapping("/{goodsId}/live")
    public Result<GoodsLiveVO> live(@PathVariable Long goodsId) {
        return Result.success(bidService.live(goodsId));
    }
}
