package com.chaos.livebid.common.api;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;

/**
 * 分页查询入参基类。
 * <p>
 * 【用法：继承它，而不是把分页参数拆成独立的方法参数】
 * <pre>{@code
 * public class GoodsPageQuery extends PageQuery {
 *     private Long roomId;
 *     private Integer status;
 * }
 * }</pre>
 * 一个对象承载全部查询条件，好处贯穿三层：
 * Controller 用 {@code @Valid GoodsPageQuery query} 一次完成绑定与校验；
 * Service 直接把它透传给 Mapper；MyBatis 的 parameterType 就是子类本身，
 * XML 里 {@code #{roomId}} 与 {@code #{pageSize}} 平级可取，不需要任何 @Param。
 * <p>
 * 反过来写成 {@code list(PageQuery page, Long roomId, Integer status)} 的话，
 * 查询条件每多一个就要改三处签名，且每个参数都得标 @Param
 * （多参数方法不标 @Param，XML 里只能拿到 arg0/param1，编译期不报错、运行期才炸）。
 * <p>
 * 【为什么用 @Getter @Setter 而不是 @Data】
 * @Data 会连带生成 equals/hashCode，而 Lombok 在子类上默认<b>不</b>把父类字段算进去，
 * 只给一条很容易被人忽略的编译警告。于是 {@code GoodsPageQuery} 的两个实例
 * 只要 roomId 相同就算相等，pageNum 是 1 还是 100 完全被忽略。
 * 查询参数对象根本不需要值语义 —— 少生成两个方法，就少一个陷阱。
 * 哪天真需要 equals，显式写 {@code @EqualsAndHashCode(callSuper = true)}。
 * <p>
 * 【为什么非法值选择拒绝，而不是静默归一化】
 * {@code pageSize=1000} 当然可以在 getter 里悄悄截断成 100，代码也就三行。
 * 但那样前端"要 1000 条却只拿到 100 条"，响应里看不出任何异常，
 * 排查要一路翻到服务端源码才知道被截断了。一次明确的 400 便宜得多。
 * <p>
 * 归一化只用在一个地方：<b>没传</b>。字段初始值就是缺省语义
 * （Spring 绑定查询参数时，请求里缺失的参数不会触发 setter，初始值原样保留），
 * 这是可选参数的正常行为，不是错误。<b>"没传"给默认值，"传错"直接拒</b>，
 * 两者不能混为一谈。
 * <p>
 * 注意校验发生在 Controller 边界，前提是那里标了 {@code @Valid}；
 * 少了 @Valid，下面这些注解写得再全也不会执行，且不报任何错（阶段0-4 已踩过）。
 */
@Getter
@Setter
public class PageQuery {

    /** 页码缺省值：第一页 */
    public static final int DEFAULT_PAGE_NUM = 1;

    /** 每页条数缺省值。20 是列表页一屏到两屏的量，够用且不浪费 */
    public static final int DEFAULT_PAGE_SIZE = 20;

    /**
     * 每页条数上限。
     * <p>
     * 这不是健壮性洁癖，是一条 <b>DoS 防线</b>：不设上限时，
     * 一个 {@code ?pageSize=1000000} 就能让 MySQL 排序并回表百万行、
     * 让 Jackson 序列化出几十 MB 的响应体、让 JVM 在堆上同时持有百万个实体对象。
     * 攻击者不需要漏洞，只需要一个合法的查询参数。
     * <p>
     * 100 的依据：管理后台一屏最多几十行，前端也不会一次渲染上百张卡片；
     * 真有"导出全部"的需求，那应该走异步导出任务生成文件，
     * 而不是把分页接口的上限抬到能拖垮数据库的量级。
     */
    public static final int MAX_PAGE_SIZE = 100;

    /**
     * 页码上限。这个常量是一条设计声明，不只是防溢出。
     * <p>
     * <b>其一，防溢出</b>：{@link #getOffset()} 是 {@code (pageNum-1)*pageSize}，
     * pageNum 接近 Integer.MAX_VALUE 时乘法会翻成负数，
     * MySQL 收到 {@code LIMIT -2147483648, 20} 直接报语法错误 ——
     * 一个客户端参数错误最终变成 500 加一屏堆栈，还会污染 5xx 告警。
     * 校验注解只能拦住"格式非法"，拦不住"格式合法但算术溢出"，所以上界必须显式给。
     * <p>
     * <b>其二，标明 OFFSET 分页的适用边界</b>：10 万页 × 100 条 = 1000 万行，
     * 而真实的性能墙远在这之前。{@code LIMIT 999900,100} 要求 MySQL
     * 定位并<b>丢弃</b>前 99 万多行，代价随页码线性增长，几千页时就已经是秒级查询。
     * <p>
     * 需要翻到那么深的场景（出价流水、订单流水）必须换<b>游标分页</b>：
     * <pre>{@code WHERE record_id < #{lastId} ORDER BY record_id DESC LIMIT #{pageSize}}</pre>
     * 它用索引直接定位起点，翻到第几页代价都恒定，也不需要 COUNT(*)。
     * 代价是只能"下一页"不能跳页 —— 信息流场景本来也不需要跳页。
     * 阶段1-3 随 BidRecordMapper 一起引入，届时会与本类并存而非替换：
     * 管理后台要跳页（用 OFFSET），用户信息流要深翻（用游标）。
     */
    public static final int MAX_PAGE_NUM = 100_000;

    /** 页码，从 1 开始（不是 0）。上限的存在理由见 {@link #MAX_PAGE_NUM} */
    @Min(value = 1, message = "页码从 1 开始")
    @Max(value = MAX_PAGE_NUM, message = "页码超出可分页范围，请缩小筛选条件")
    private int pageNum = DEFAULT_PAGE_NUM;

    /**
     * 每页条数。
     * <p>
     * message 里拼接 {@link #MAX_PAGE_SIZE} 而不是硬编码"100"：
     * 注解的 message 必须是编译期常量，而 static final int 恰好是，
     * 于是提示文案能与上限值永远同步 —— 改上限时不会出现"文案还写着旧数字"。
     */
    @Min(value = 1, message = "每页至少 1 条")
    @Max(value = MAX_PAGE_SIZE, message = "每页最多 " + MAX_PAGE_SIZE + " 条")
    private int pageSize = DEFAULT_PAGE_SIZE;

    /**
     * MySQL {@code LIMIT} 的偏移量，供 XML 里写 {@code LIMIT #{offset}, #{pageSize}}。
     * <p>
     * 【为什么在 Java 侧算，而不是让 SQL 写 {@code (#{pageNum}-1)*#{pageSize}}】
     * SQL 里带算术会让这条语句无法整段复制到客户端执行 ——
     * 复现慢查询时还得手工换算偏移量。而"XML 里的 SQL 可以直接拿去 EXPLAIN"
     * 正是本项目选择 XML 而非注解 SQL 的理由之一。
     * <p>
     * 【为什么必须标 {@code @Schema(hidden = true)}】
     * 本方法是派生值，没有对应的 setter，因此<b>客户端根本传不进来</b>
     * （实测 {@code ?offset=999} 与 {@code ?bogus=1} 待遇相同：都被 Spring 静默丢弃，
     * 返回 200、行为不变）。但 springdoc 会把任意 public getter 当成一个可传参数
     * 写进文档，于是接口文档里凭空多出一个假的 {@code offset} 查询参数。
     * <p>
     * 这不是无害的噪音：前端若照文档用它做深翻页，会<b>静默地永远拿到第一页</b> ——
     * 200、结构正常、数据也有，只是不是想要的那一页。文档说谎比没有文档更糟。
     * <p>
     * 【一条需要修正的旧结论】
     * 此处原本写的是"PageQuery 是入参、永远不会被序列化进响应，所以多一个 public
     * getter 不构成风险"。那句话对 Jackson 成立，但<b>漏算了一条通道</b>：
     * 读取 getter 的从来不止一个框架 —— Jackson 读它拼出参、MyBatis 读它填
     * {@code #{offset}}、springdoc 读它写文档。三者对"什么算一个属性"的判断各不相同，
     * 而任何一个都可能在你不注意的时候把内部计算值变成对外契约。
     * 所以准确的结论是：<b>public getter 在出参对象上致命，在入参对象上也不是零成本</b>。
     * 出参搭档 {@link PageResult} 仍然严格遵守：那里每一个 public getter 都是一个
     * 对外承诺的字段，多一个就是改了一次 API 契约。
     */
    @Schema(hidden = true)
    public int getOffset() {
        return (pageNum - 1) * pageSize;
    }
}
