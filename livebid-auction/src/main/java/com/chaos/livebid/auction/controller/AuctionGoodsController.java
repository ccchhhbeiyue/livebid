package com.chaos.livebid.auction.controller;

import com.chaos.livebid.auction.dto.AuctionGoodsPageQuery;
import com.chaos.livebid.auction.dto.AuctionGoodsSaveRequest;
import com.chaos.livebid.auction.entity.AuctionGoods;
import com.chaos.livebid.auction.service.AuctionGoodsService;
import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.common.api.Result;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.web.bind.annotation.*;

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
        // 整个打进日志会把真正有用的信息冲走。
        // sellerId 不再在这里记：它已不来自请求体，由 service 从当前登录人取并在入库后记录。
        log.info("新增拍品 roomId={}, goodsName={}",
                request.getRoomId(), request.getGoodsName());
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

    /**
     * 开拍（r5）。动作端点用 POST、请求体为空 ——
     * 客户端只能表达"我要开拍这个拍品"的意图，身份（卖家）、归属、状态、房间是否直播中
     * 全部由服务端自证，body 里没有任何字段能影响这个决定（与 r2 的 /rooms/{code}/start 同款）。
     * 路径沿用既有的 /goods/{goodsId}（与 getById/update/delete 一致）。
     * <p>
     * POST /goods/** 不在鉴权白名单内（白名单只放 GET），所以本端点自动要求令牌；
     * 角色与归属授权在 service 层（requireNonAudience + 只认卖家），与既有写操作一致。
     */
    @PostMapping("/{goodsId}/start")
    public Result<Void> start(@PathVariable Long goodsId) {
        log.info("开拍 goodsId={}", goodsId);
        auctionGoodsService.start(goodsId);
        return Result.success();
    }

    /** 拍品详情。竞拍中数据以 Redis 为权威，本接口返回的是 MySQL 快照，阶段1-3 会补实时字段 */
    @GetMapping("/{goodsId}")
    public Result<AuctionGoods> getById(@PathVariable Long goodsId) {
        return Result.success(auctionGoodsService.getById(goodsId));
    }

    /**
     * 分页查该房间下的拍品列表。
     * <pre>{@code GET /goods?roomId=1&status=0&pageNum=2&pageSize=20}</pre>
     * 上一次改这个接口时留下的注释是："当需要表达更复杂的筛选时，正解是引入
     * 显式的查询对象，而不是把可选参数堆到七个" —— 本方法就是那个承诺的兑现：
     * 四个输入（roomId / status / pageNum / pageSize）已经收进一个类型了。
     * <p>
     * 【入参没有 @RequestBody，也没有 @RequestParam】
     * 不加任何 <b>Spring</b> 注解的 POJO 参数会被 Spring 当作 {@code @ModelAttribute}，
     * 按名字把 URL 查询参数绑定到 setter。GET 的条件只能走 URL：
     * HTTP 语义上 GET 的 body 属无定义行为，部分代理与网关会直接丢弃它。
     * <p>
     * 【那 @ParameterObject 算不算打破了上面这句话】
     * 不算。它是 springdoc 的注解，不是 Spring 的，对运行期的参数绑定
     * <b>没有任何影响</b> —— 它只改变文档的生成方式：把 POJO 里的字段
     * <b>展开成一个个独立的查询参数</b>（pageNum / pageSize / roomId / status），
     * 而不是当成一个名叫 query 的对象。
     * <p>
     * 不加它的后果是实测过的：/v3/api-docs 里 GET /goods 只有一个
     * {@code {name:"query", in:"query", schema:{$ref:...AuctionGoodsPageQuery}}}，
     * 而查询串里传不了对象，Swagger UI 只给一个文本框 —— 前端无从知道该发什么。
     * 本项目所有分页列表接口都继承 PageQuery，所以这个注解会在后续模块里反复出现，
     * 它属于分页接口的标配而不是可选装饰。
     * <p>
     * 【@Valid 在这里拦的是 BindException】
     * 与 POST 的 @RequestBody 场景不同（那里抛 MethodArgumentNotValidException）。
     * 两者已在全局处理器里都映射为 400/40000，所以 pageSize=1000 与 roomId 缺失
     * 对外表现一致。但异常类型不同意味着：新增其他绑定方式时要确认对应异常已被登记，
     * 否则会被兜底的 Exception handler 变成 500（阶段0-4 的坑）。
     * <p>
     * 【返回 Result&lt;PageResult&lt;T&gt;&gt; 而不是 Result&lt;List&lt;T&gt;&gt;】
     * 旧的 List 返回值让前端无从知道"还有没有下一页"，
     * 只能一直翻到某次返回空数组为止 —— 那意味着永远要多发一次请求。
     * 现在 total 与 pages 随数据一起下发，分页控件能直接渲染。
     */
    @GetMapping
    public Result<PageResult<AuctionGoods>> pageByRoom(@Valid @ParameterObject AuctionGoodsPageQuery query) {
        return Result.success(auctionGoodsService.pageByRoom(query));
    }
}
