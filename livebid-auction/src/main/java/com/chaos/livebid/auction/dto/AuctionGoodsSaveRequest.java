package com.chaos.livebid.auction.dto;

import com.chaos.livebid.auction.entity.AuctionGoods;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 新增/编辑拍品的请求体。
 * <p>
 * 【为什么不让 Controller 直接收实体 AuctionGoods】
 * 这不是风格问题，是安全问题。实体有 21 个字段，其中 status、currentPrice、topUserId、
 * bidCount、extendCount、四个时间戳全都不该由客户端决定。
 * 直接收实体意味着客户端可以在 JSON 里塞 {@code "status": 3}（已成交）、
 * {@code "currentPrice": 0.01}，而服务端只能靠 service 里逐个 setXxx(null) 去覆盖 ——
 * <b>靠纪律防守，而纪律会被遗忘</b>：将来新加一个字段，没人会记得回来补一行覆盖。
 * DTO 让那些字段在接口契约里根本不存在，客户端传了也会被 Jackson 忽略，
 * 防守从"记得覆盖"变成"结构上无法注入"。
 * <p>
 * 【为什么校验注解写在这里而不是实体上】
 * 实体同时承担"数据库行映射"的职责。把 @NotNull 写上去，
 * 等于让持久化对象携带接口层的校验语义 —— 从库里 selectById 出来的对象
 * 也带着这些注解，将来若有人在别处对它做校验，会得到一堆莫名其妙的失败。
 * 两个角色分开，各自的约束才不会互相污染。
 * <p>
 * 【为什么新增与编辑共用一个 DTO】
 * 两者字段重合度接近 100%，唯一差别是编辑必须带 version。
 * 拆成两个类会带来大量重复；用 Bean Validation 的分组（groups）能区分，
 * 但要为两个分组各写一个标记接口，可读性反而下降。
 * 这里选择把 version 的必填校验留在 service 层，因为它需要给出
 * {@code GOODS_VERSION_REQUIRED} 这个专属业务码（前端据此判断"是自己漏传了"
 * 而不是"该提示用户刷新"），注解的 @NotNull 表达不出这个区别。
 * <p>
 * 【刻意没做的事：响应 VO】
 * 出参目前仍直接返回实体。等前端页面（阶段1-8）明确了展示需求，
 * 再把"竞拍中实时字段来自 Redis 而非 MySQL"这类差异固化成 VO ——
 * 现在造 VO 只能照抄实体，是没有信息量的重复。
 */
@Data
public class AuctionGoodsSaveRequest {

    /**
     * 所属直播间。
     * <p>
     * 只校验非空，不校验"该房间是否真的存在"。原因：
     * 校验存在性要跨模块查 room 域，而业务模块之间禁止直接依赖（见 livebid-api 的规则），
     * 必须走 api 模块定义的接口 —— 阶段1-2 建好 room 域后再接。
     * <p>
     * ★ 已知一致性缺口：本库<b>刻意不建外键</b>（见 V1__init_schema.sql 的设计说明：
     * 分库后物理失效、级联检查带来额外锁开销、阻塞后续 DDL 演进）。
     * 所以往不存在的 roomId 挂拍品<b>不会被数据库拦住</b>，会静默产生一条孤儿数据。
     * 阶段1-2 必须补上跨域校验，在那之前不要把这个接口开放给真实商家。
     */
    @NotNull(message = "必须指定所属直播间")
    private Long roomId;

    /**
     * 卖家 ID。
     * <p>
     * ★ 已知安全缺口（IDOR）：这个值取自请求体，任何人都能往别人的房间挂拍品。
     * 阶段1-1 接入 JWT 后必须从 SecurityContext 取当前登录用户，并把这个字段从 DTO 里删掉 ——
     * 不是"忽略它"，是删掉，让它在契约里消失。
     */
    @NotNull(message = "必须指定卖家")
    private Long sellerId;

    /** 与列定义 VARCHAR(128) 对齐。超长在严格模式下会抛 SQL 异常，错误信息里带 SQL 片段 */
    @NotBlank(message = "商品名称不能为空")
    @Size(max = 128, message = "商品名称最多 128 个字符")
    private String goodsName;

    /** 与列定义 VARCHAR(255) 对齐 */
    @Size(max = 255, message = "主图 URL 最多 255 个字符")
    private String goodsImg;

    /**
     * 图文详情，列为 TEXT（上限 65535 <b>字节</b>，不是字符）。
     * <p>
     * 限到 16000 字符是按 utf8mb4 最坏情况算的：一个字符最多 4 字节，
     * 16000 × 4 = 64000 &lt; 65535。若按字符数直接写 65535，
     * 一段全中文的详情会在入库时被 MySQL 截断或报错 ——
     * 而这类问题只在"内容恰好够长且恰好是中文"时复现，极难排查。
     */
    @Size(max = 16000, message = "图文详情最多 16000 个字符")
    private String detail;

    /**
     * 起拍价。
     * <p>
     * {@code @DecimalMin("0.01")} 而不是 {@code @Positive}：
     * 列是 DECIMAL(12,2)，最小可表示的正数就是 0.01，
     * 用 @Positive 会放过 0.001 这种值，然后被数据库四舍五入成 0.00 ——
     * 校验通过了，落库的值却不合法。
     * {@code @Digits} 直接对应 DECIMAL(12,2)：整数位 10、小数位 2。
     */
    @NotNull(message = "必须指定起拍价")
    @DecimalMin(value = "0.01", message = "起拍价必须大于 0")
    @Digits(integer = 10, fraction = 2, message = "起拍价最多 10 位整数、2 位小数")
    private BigDecimal startPrice;

    /**
     * 加价幅度。
     * <p>
     * 必须严格大于 0，这条规则背后是一次真实的事故模式：
     * 出价校验公式是 bid &gt;= currentPrice + stepPrice，
     * stepPrice 为 0 时该式几乎恒真，"任意加价都合法"，
     * 再配合防绝杀顺延，就会出现"1 分钱无限延长拍卖"的死循环。
     */
    @NotNull(message = "必须指定加价幅度")
    @DecimalMin(value = "0.01", message = "加价幅度必须大于 0")
    @Digits(integer = 10, fraction = 2, message = "加价幅度最多 10 位整数、2 位小数")
    private BigDecimal stepPrice;

    /** 一口价，可为 null（表示不支持一口价）。与起拍价的大小关系是跨字段规则，在 service 层校验 */
    @DecimalMin(value = "0.01", message = "一口价必须大于 0")
    @Digits(integer = 10, fraction = 2, message = "一口价最多 10 位整数、2 位小数")
    private BigDecimal fixedPrice;

    /**
     * 竞拍时长（秒）。
     * <p>
     * 上限 4 小时不是随便定的：duration 决定延时落锤任务的触发时刻，
     * 写成 3 年就会在延时队列里压一条永不触发的任务，
     * 而这类"占着内存但永远不执行"的数据最难被发现。
     */
    @NotNull(message = "必须指定竞拍时长")
    @Min(value = 1, message = "竞拍时长至少 1 秒")
    @Max(value = 4 * 60 * 60, message = "竞拍时长最多 4 小时")
    private Integer durationSeconds;

    /**
     * 乐观锁版本号。仅编辑时必填，由 GET 详情的返回值原样带回。
     * <p>
     * 不加 @NotNull：新增时它本就该是 null（由数据库默认值 0 起步）。
     * 必填校验放在 service 层，理由见类注释。
     */
    private Integer version;

    /**
     * 转成持久化实体。
     * <p>
     * 【为什么只搬这 10 个字段，而不是 BeanUtils.copyProperties】
     * 逐字段赋值看着笨，但它就是那道防线本身：
     * 实体将来新增字段时，这个方法不会自动把它带上，编译器和 code review 会逼你显式决定
     * "这个新字段允许客户端写入吗"。
     * {@code BeanUtils.copyProperties} 正好相反 —— 它按名字自动匹配，
     * 新加一个 {@code status} 字段就会被静默地拷贝进来，防线在无人察觉时消失。
     * <p>
     * 同理，这里不给 goodsId / status / currentPrice 等任何字段赋值：
     * 它们只能由服务端与数据库建立。
     */
    public AuctionGoods toEntity() {
        AuctionGoods entity = new AuctionGoods();
        entity.setRoomId(roomId);
        entity.setSellerId(sellerId);
        entity.setGoodsName(goodsName);
        entity.setGoodsImg(goodsImg);
        entity.setDetail(detail);
        entity.setStartPrice(startPrice);
        entity.setStepPrice(stepPrice);
        entity.setFixedPrice(fixedPrice);
        entity.setDurationSeconds(durationSeconds);
        entity.setVersion(version);
        return entity;
    }
}
