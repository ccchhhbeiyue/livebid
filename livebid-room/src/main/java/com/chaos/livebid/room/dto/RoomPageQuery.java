package com.chaos.livebid.room.dto;

import com.chaos.livebid.common.api.PageQuery;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;

/**
 * 直播间广场的分页查询条件。
 * <pre>{@code GET /rooms?status=1&pageNum=1&pageSize=20}</pre>
 * 绑定机制（ModelAttribute 而非 @RequestBody）、BindException 的登记、
 * 继承 PageQuery 而非拆方法参数的理由，全部与 AuctionGoodsPageQuery 同款，见其类注释。
 */
@Getter
@Setter
public class RoomPageQuery extends PageQuery {

    /**
     * 房间状态筛选，可选：不传 == 查全部，传 1 == 只看直播中（广场默认入口）。
     * null 承载"不过滤"语义，所以用 Integer 而非 int（理由见 AuctionGoodsPageQuery#status）。
     * <p>
     * 【为什么加 @Min/@Max 而 goods 的 status 没加】
     * 传 status=9 时 SQL 会安静地查回空集 —— 前端的传值 bug 被伪装成"没数据"，
     * 排查方向直接跑偏。PageQuery 的既定哲学是"没传给默认值，传错直接拒"：
     * 三个合法值是封闭集合，超出即客户端错误，400 比空集诚实。
     */
    @Min(value = 0, message = "房间状态只有 0未开播 1直播中 2已结束")
    @Max(value = 2, message = "房间状态只有 0未开播 1直播中 2已结束")
    private Integer status;
}
