package com.chaos.livebid.order.dto;

import com.chaos.livebid.common.api.PageQuery;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;

/**
 * "我的订单"列表的分页查询条件（1-7/c）。
 * <pre>{@code GET /orders?role=buyer&status=0&pageNum=1&pageSize=20}</pre>
 * 与 {@code AuctionGoodsPageQuery} 同款：不带 @RequestBody，走 ModelAttribute 绑定，
 * 字段名即查询参数名，改名即改接口契约。
 * <p>
 * 【★ 这里没有、也永远不能有 userId 字段】
 * 查询参数对象上的每个 setter 都是一个对外的 URL 入参 —— Spring 会按名字绑定它，
 * springdoc 会把 public getter 写进接口文档。若这里放一个 userId，
 * 任何登录用户加个 {@code ?userId=别人的ID} 就能翻别人的订单，这是最典型的一类 IDOR。
 * 「查谁的订单」这个问题的答案只能来自令牌：service 从 CurrentUserApi 取当前登录人，
 * 以独立参数旁路传给 Mapper（见 AuctionOrderMapper#countMine），
 * 让它<b>在类型层面无法</b>被请求参数影响。
 * <p>
 * 【为什么 role 用 String 而不是枚举】
 * role 不是领域概念，只是"从哪一侧看订单"的<b>视角开关</b>：不落库、不参与状态机、
 * 只决定 WHERE 用 buyer_id 还是 seller_id。用 String 让 URL 绑定（?role=buyer）
 * 与 XML 里的 OGNL 比较都保持直白；换成枚举则要处理 URL 大小写宽松绑定
 * 与 XML 里的枚举字面量，两处复杂换不来任何类型安全 —— 校验由 @Pattern 兜住。
 * <p>
 * 【role 缺省为 buyer，传错直接 400】
 * "没传"给默认值（买家视角是绝大多数访问），"传错"（如 ?role=admin）一律拒绝，
 * 不静默回退 —— 与 PageQuery 的「没传给默认值、传错直接拒」同一条规矩。
 * 若有人绕过 Controller setRole(null)：OGNL 里 null == 'seller' 为 false，
 * 落入 buyer 分支，最坏结果是"当买家看自己的订单"，不越权。
 */
@Getter
@Setter
public class AuctionOrderPageQuery extends PageQuery {

    /** 买家视角：我买到的（buyer_id = 我） */
    public static final String ROLE_BUYER = "buyer";

    /** 卖家视角：我卖出的（seller_id = 我） */
    public static final String ROLE_SELLER = "seller";

    /**
     * 视角，缺省 buyer。正则只允许两个值 —— 拒绝任意字符串，
     * 否则拼错的 role 会静默落入 buyer 分支，前端以为在看卖家订单。
     * 注：常量拼接在三目运算处可读性最好，注解要求编译期常量，而 static final String 恰好是。
     */
    @Pattern(regexp = ROLE_BUYER + "|" + ROLE_SELLER, message = "role 只能是 buyer 或 seller")
    private String role = ROLE_BUYER;

    /**
     * 订单状态筛选，可选。取值 0待支付 1已支付 2已发货 3已完成 4买家取消 5超时关闭。
     * <p>
     * null 表示全部状态（对应前端"全部"页签）。与拍品列表的 status 同款：
     * 不传 == 全部，传几查几。不额外做 0~5 的范围校验 ——
     * 传 99 会拼成 status=99，查不到数据但不报错，失败方向安全（与 AuctionGoodsPageQuery 一致）。
     */
    private Integer status;
}
