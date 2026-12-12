package com.chaos.livebid.auction.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 出价请求体（b2）。客户端一次出价只提供三样东西：金额、幂等号、发起时刻。
 * <p>
 * 【为什么"出价人"不在请求体里】
 * 出价人只能由服务端从令牌取（{@code CurrentUserApi.require()}）。若让它进 body，
 * 攻击者就能替别人出价、或伪装成任何人——这与 sellerId 从请求体移除是同一类 IDOR 防线。
 * <p>
 * 【为什么"当前价 / 步长 / 结束时间"都不在请求体里】
 * 它们是竞拍热态，权威值在 Redis，由出价函数在同一次原子操作里读取校验（见 bid_functions.lua）。
 * 客户端传这些只会制造两个问题：与热态脱钩（不在同一原子操作内，校验失去意义）、可被篡改。
 * <p>
 * 【bidPrice 用"元"的 BigDecimal，不用分】
 * 对外契约一律用元（与拍品的 startPrice/stepPrice 一致，DECIMAL(12,2)）；
 * 转成整数分只发生在进入 Redis/Lua 的边界（MoneyUtils），客户端不需要知道"分"这个内部表示。
 */
@Data
public class BidRequest {

    /** 本次出价金额（元）。是否"够高"由 Lua 对着热态校验，DTO 只管格式合法 */
    @NotNull(message = "必须指定出价金额")
    @DecimalMin(value = "0.01", message = "出价必须大于 0")
    @Digits(integer = 10, fraction = 2, message = "出价最多 10 位整数、2 位小数")
    private BigDecimal bidPrice;

    /**
     * 客户端生成的幂等号（一次点击一个 UUID）。
     * <p>
     * b2 就要求携带并落库（bid_record.request_id 是 NOT NULL + 唯一索引）；
     * b3 已接上"识别重复并秒拒"的双层防线：Redis SETNX 快路径 + DB uk_request_id 兜底，
     * 重复请求返回 40908。对齐列定义 VARCHAR(64)。
     */
    @NotBlank(message = "必须携带幂等号 requestId")
    @Size(max = 64, message = "requestId 最多 64 个字符")
    private String requestId;

    /**
     * 客户端发起时刻（epoch 毫秒），可空。与 server_time 配对算端到端延迟（见 BidRecord.clientTime）。
     * <p>
     * 用 epoch 毫秒而非格式化字符串：跨时区无歧义、客户端生成成本低、冒烟脚本一个 API 就能取。
     */
    private Long clientTime;
}
