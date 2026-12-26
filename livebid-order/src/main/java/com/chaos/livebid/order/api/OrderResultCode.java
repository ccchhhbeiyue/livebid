package com.chaos.livebid.order.api;

import com.chaos.livebid.common.api.ResultCode;

/**
 * 订单域专属结果码（1-7）。
 * <p>
 * 与 {@code AuctionResultCode} / {@code RoomResultCode} 同一分层：common 只放通用码，
 * 业务码留在业务模块，避免 common 膨胀成人人依赖的垃圾场。
 * <p>
 * 【段位规则】前 3 位对齐 HTTP 状态，后 2 位是<b>域内序号</b>。
 * 所以 40401 在 room 是"房间不存在"、在 auction 是"拍品不存在"、在这里是"订单不存在" ——
 * 域内序号跨域重复是规则允许的，不是冲突：调用方手里的上下文已经决定了该看哪个域。
 * 新增码时复用已有段位，不自创段位；码值一旦发布给前端就不能改。
 */
public enum OrderResultCode implements ResultCode {

    // ===== 404xx 资源不存在 =====

    /**
     * 订单不存在。三种来路：拍品流拍（本来就没建单）、订单号拼错、把别的域的主键当订单号传。
     * <p>
     * 不区分"不存在"与"存在但无权看"：后者若先报 403，等于帮攻击者确认了
     * "这个订单号是真的" —— 订单号是雪花 ID 猜不出来，但泄露"存在性"本身就已多余。
     * 列表接口只返回自己的订单，详情接口的权限判定也基于"参与方或运营"，
     * 对无关用户而言，订单在不在都与他无关。
     */
    ORDER_NOT_FOUND(40401, "订单不存在"),

    // ===== 409xx 状态冲突 =====

    /**
     * 当前状态不允许该操作（1-7/d 状态机）。两类来路：
     * 1. 对已关闭的订单（4 买家取消 / 5 超时关闭）发起支付；
     * 2. 对已支付的订单发起买家取消。
     * <p>
     * 【为什么是 409 而不是 400】
     * 400 是"请求本身有毛病，改了再来"；409 是"请求合法，但与资源当前状态冲突"——
     * 订单号没拼错、参数没毛病，换一个时刻（或换一单）才能成功，这正是 409 的语义。
     * 前端据 409 展示"订单已关闭/已支付，无法撤销"的提示，而不是引导用户检查输入。
     * <p>
     * 不复用通用 40300 FORBIDDEN：那是"你不是这个角色"，这里是"你是买家，但状态晚了"。
     */
    ORDER_STATUS_CONFLICT(40901, "订单当前状态不允许该操作");

    private final int code;
    private final String message;

    OrderResultCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public int getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }
}
