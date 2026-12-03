package com.chaos.livebid.auction.dto;

import com.chaos.livebid.common.api.PageQuery;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

/**
 * 拍品列表的分页查询条件。
 * <p>
 * 【这是一个"查询参数对象"，不是 JSON 请求体】
 * Controller 上写 {@code @Valid AuctionGoodsPageQuery query}，<b>不带 @RequestBody</b>，
 * 于是 Spring 用 ModelAttribute 机制把 URL 查询参数按名字绑定到 setter：
 * <pre>{@code GET /goods?roomId=1&status=0&pageNum=2&pageSize=20}</pre>
 * 字段名就是参数名，改名即改接口契约。GET 请求不该有 body
 * （HTTP 语义上 GET 的 body 无定义行为，部分代理与网关会直接丢弃它），
 * 所以查询条件只能走 URL —— 这也是它用对象绑定而非 @RequestBody 的原因。
 * <p>
 * 校验失败的异常类型与 body 场景<b>不同</b>：查询参数绑定抛 {@code BindException}，
 * @RequestBody 抛 {@code MethodArgumentNotValidException}。
 * 两者都已在 GlobalExceptionHandler 里登记为 400/40000，
 * 但新增别的绑定方式时要记得确认对应异常类型有没有被接住
 * （兜底的 Exception handler 会把它变成 500，见阶段0-4 的坑）。
 * <p>
 * 【为什么继承 PageQuery 而不是把分页参数拆成方法参数】
 * 见 {@link PageQuery} 的类注释。落到本类的直接收益是：
 * MyBatis 的 parameterType 就是它自己，XML 里 {@code #{roomId}}、{@code #{status}}、
 * {@code #{offset}}、{@code #{pageSize}} 全部平级可取，一个 @Param 都不用写。
 * <p>
 * 【刻意不用 @Data】父类字段的 equals/hashCode 陷阱，理由同 PageQuery。
 */
@Getter
@Setter
public class AuctionGoodsPageQuery extends PageQuery {

    /**
     * 所属直播间，必填。
     * <p>
     * 为什么是 @NotNull 而不是像旧实现那样用 {@code @RequestParam Long roomId}：
     * 两者都会返回 400，但走的是不同路径 —— @RequestParam 缺参数时
     * Spring 抛 MissingServletRequestParameterException（在绑定阶段），
     * 而 @NotNull 是让绑定先完成、再由校验器判定（在 @Valid 阶段）。
     * 选后者的理由是它能与 status、分页参数一起收进同一个对象，
     * 让"这个接口的全部输入"有一个单一的类型来描述，
     * 而不是散落在方法签名的五个参数里。
     * <p>
     * 即使将来有人绕过 Controller 直接调 service 并传了 null，也不会出故障：
     * SQL 会拼成 {@code room_id = NULL}，在 SQL 三值逻辑里恒为 UNKNOWN，
     * 结果是空集而非全表 —— 失败方向是安全的。
     */
    @NotNull(message = "必须指定直播间")
    private Long roomId;

    /**
     * 拍品状态筛选，可选。
     * <p>
     * 用 {@code Integer} 而不是 {@code int}：这里的 null 承载了真实语义 ——
     * "不按状态过滤"。用 int 就只能拿 -1 之类的哨兵值兼职表达"没传"，
     * 而哨兵值会泄漏到 SQL 里（{@code status = -1}），既查不到数据又看不出意图。
     * <p>
     * 所以：不传 == 查全部，传 0 == 只查未开始。
     * 这个"缺省即不过滤"是刻意选择，因为前端首屏要一次拿到全部拍品卡片自己分组。
     * 它的另一面是<b>无法表达"我要 status 为 NULL 的记录"</b> ——
     * 本表 status 是 NOT NULL 所以当前无影响，但若将来某个可空列也要做筛选，
     * 正解是引入显式的查询标记（如 {@code statusIn=[0,1]} 或 {@code includeNullStatus}），
     * 而不是继续往可选参数上堆语义。
     * <p>
     * 顺带一个绑定行为：{@code ?status=}（空值）会被 Spring 转成 null，
     * 等价于不传。这对 Integer 成立，对 int 则会抛类型转换异常。
     */
    private Integer status;
}
