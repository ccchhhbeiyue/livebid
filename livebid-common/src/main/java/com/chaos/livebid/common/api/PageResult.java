package com.chaos.livebid.common.api;

import lombok.Getter;

import java.util.List;

/**
 * 分页结果。
 * <p>
 * 【与 {@link Result} 是嵌套关系，不是替代关系】
 * 响应形状是 {@code Result<PageResult<T>>}：
 * <pre>{@code
 * {"code":20000, "msg":"操作成功",
 *  "data":{"list":[...], "total":42, "pageNum":1, "pageSize":20, "pages":3}}
 * }</pre>
 * Result 回答"这次调用成功了吗"，PageResult 回答"数据长什么样"。
 * 让 PageResult 自己带 code/msg 会造成两处真相 —— 失败时到底看哪个 code？
 * <p>
 * 【★ 本类的每一个 public getter 都是一个对外承诺的字段】
 * Jackson 把任意 public getter 当作可序列化属性（阶段0-4 的真实事故：
 * 一个 {@code getHttpStatus()} 让响应体凭空多出 {@code httpStatus}，
 * 编译通过、启动通过、既有断言全绿）。所以这里只保留 {@code @Getter} 生成的
 * 五个字段访问器，<b>任何"顺手加个便捷方法"的冲动都等于改一次 API 契约</b>。
 * 需要派生值（比如"还有没有下一页"）时不要加方法，见 {@link #pages} 的说明。
 * <p>
 * 【为什么不可变】
 * 与 Result 同理：字段全 final、无 setter、构造私有、只能经工厂方法产生。
 * 分页结果会被塞进响应、可能被缓存、可能被多个线程读取，
 * 可变对象在这些场景下要求每个持有者都"记得别改"，而不可变让这类 bug 无法编译通过。
 */
@Getter
public final class PageResult<T> {

    /**
     * 当前页数据。
     * <p>
     * 用 {@code List.copyOf} 而不是 {@code Collections.unmodifiableList}：
     * 后者只是一个视图，底层 List 被改动它也跟着变；前者是真副本，
     * 拿到这个对象之后就没人能再动它。副本代价是最多 100 个引用的数组复制，可忽略。
     * <p>
     * 前置条件：入参 list 非 null 且不含 null 元素（{@code List.copyOf} 会拒绝 null）。
     * MyBatis 的契约恰好满足这两条 —— 查不到数据时它返回<b>空 List 而不是 null</b>，
     * 这正是"返回集合的方法永远不要返回 null"这条规范在框架层的体现。
     */
    private final List<T> list;

    /**
     * 满足条件的总行数，来自独立的 {@code SELECT COUNT(*)}。
     * <p>
     * 用 long 而不是 int：{@code COUNT(*)} 在 JDBC 里天然是 BIGINT，
     * 用 int 接收意味着将来某张表超过 21 亿行时静默溢出成负数。
     * 现实中拍品表到不了那个量级，但类型选对了就不需要"将来再改"。
     * <p>
     * 代价必须写在这里，否则会被忘掉：<b>InnoDB 的 COUNT(*) 不是常数时间</b>，
     * 它要沿着最小的二级索引扫一遍。百万行的表上这条 count 可能比数据查询本身还慢。
     * 真成为瓶颈时的出路（按代价从低到高）：
     * ① 前端改成"下一页"模式，不显示总页数，于是根本不需要 count；
     * ② count 结果按查询条件缓存几十秒（能接受总数轻微滞后）；
     * ③ 换游标分页，它从设计上就不需要 count。
     * 注意"维护一个计数字段"是最后手段 —— 它引入了一处需要与真实数据对账的冗余。
     */
    private final long total;

    /** 当前页码，回显给前端。取自入参，不是服务端重新算的，便于前端校验自己的请求 */
    private final int pageNum;

    /** 每页条数，回显给前端。与 total 一起让前端能复算出 pages，用于交叉验证 */
    private final int pageSize;

    /**
     * 总页数，服务端算好。
     * <p>
     * 【为什么不让前端自己算】
     * {@code Math.ceil(total / pageSize)} 在 JS 里是对的，但同一个逻辑
     * 会在管理后台、H5、小程序、将来的 App 里各写一遍，
     * 而其中只要有一处用了整数除法（{@code total / pageSize}，Java 与 JS 的 {@code |0} 都会截断）
     * 就会少一页 —— 42 条 / 20 每页算成 2 页，第 3 页的 2 条数据永远看不到。
     * 这类 bug 只在"总数恰好不是整页倍数"时出现，测试数据凑成 40 条就永远发现不了。
     * <b>一个值只应该有一个权威计算处</b>，这里就是那一处。
     * <p>
     * 【为什么刻意不提供 hasNext / hasPrevious】
     * 有了 pages 和 pageNum，"有没有下一页"是 {@code pageNum < pages} 的直接推论。
     * 再存一个字段就是第二处真相，两者不一致时前端该信谁？
     * 真正需要 hasNext 的是<b>游标分页</b> —— 那种模式下没有 total 也没有 pages，
     * "还有没有"只能由"这次是否取满了 pageSize"或"多取一条探测"来判断。
     * 阶段1-3 引入游标分页时会另建一个结果类型，不在本类上加字段。
     */
    private final int pages;

    /**
     * 私有构造：外部只能经 {@link #of} / {@link #empty} 产生实例。
     * <p>
     * 把 pages 的计算收在构造里，是为了让"total/pageSize 推出 pages"这条规则
     * 只有这一个实现点 —— 若开放构造，调用方就可能传入自相矛盾的组合
     * （total=42、pageSize=20、pages=99），而这个对象是要直接发给前端的。
     */
    private PageResult(List<T> list, long total, int pageNum, int pageSize) {
        this.list = list;
        this.total = total;
        this.pageNum = pageNum;
        this.pageSize = pageSize;
        // 向上取整的标准写法：total=0 时得 0，total=41..60 且 pageSize=20 时得 3。
        // 不会除零 —— pageSize >= 1 由 PageQuery 上的 @Min(1) 在 Controller 边界保证，
        // 且它的字段初始值是 20，要触发除零必须有人显式 setPageSize(0) 并绕过校验，
        // 那属于编程错误，让它当场抛 ArithmeticException 比静默返回错误的 pages 好。
        this.pages = (int) ((total + pageSize - 1) / pageSize);
    }

    /**
     * 由查询结果构造分页对象。
     *
     * @param list  当前页数据，通常是 Mapper 的返回值（非 null，可为空）
     * @param total 满足条件的总行数，来自独立的 count 查询
     * @param query 本次查询的分页入参，用于回显 pageNum/pageSize
     */
    public static <T> PageResult<T> of(List<T> list, long total, PageQuery query) {
        return new PageResult<>(List.copyOf(list), total, query.getPageNum(), query.getPageSize());
    }

    /**
     * 空结果。
     * <p>
     * 存在的理由是一次真实的查询优化：<b>先 count，total 为 0 就直接返回，不再执行数据查询</b>。
     * <pre>{@code
     * long total = mapper.countByQuery(query);
     * if (total == 0) {
     *     return PageResult.empty(query);   // 省掉一次必然返回空集的扫描 + 排序
     * }
     * List<AuctionGoods> list = mapper.selectPage(query);
     * return PageResult.of(list, total, query);
     * }</pre>
     * 空条件下的 ORDER BY 加 LIMIT 依然要建索引扫描，这一次往返是纯浪费。
     * 提供 empty 工厂是为了让调用方不必写 {@code of(List.of(), 0, query)} ——
     * 那串字面量里"0 该放哪、要不要写 0L"每次都得想一遍。
     * <p>
     * 注意 total 为 0 只意味着"这一页没有数据"的前提是<b>查询条件本身没数据</b>。
     * 若是 pageNum 超出总页数（共 3 页却请求第 99 页），count 会返回 42 而非 0，
     * 此时应走 of 分支，让 list 为空但 total/pages 照实返回 ——
     * 前端需要知道"数据还在，只是你翻过头了"，而不是被告知"什么都没有"。
     */
    public static <T> PageResult<T> empty(PageQuery query) {
        return new PageResult<>(List.of(), 0L, query.getPageNum(), query.getPageSize());
    }

    @Override
    public String toString() {
        // 刻意不打印 list 内容：一页最多 100 个实体，toString 里带它们
        // 会让任何一行日志（包括异常消息）膨胀到几十 KB。只打形状，不打数据。
        return "PageResult{total=" + total + ", pageNum=" + pageNum
                + ", pageSize=" + pageSize + ", pages=" + pages
                + ", listSize=" + list.size() + '}';
    }
}
