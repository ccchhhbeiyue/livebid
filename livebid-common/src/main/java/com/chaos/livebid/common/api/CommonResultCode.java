package com.chaos.livebid.common.api;

/**
 * 通用结果码：与具体业务域无关的那一部分。
 * <p>
 * 只放"任何模块都可能用到"的码。业务专属码（拍品不存在、房间未开播…）
 * 一律放到各自模块的枚举里，见 {@link ResultCode} 的分层说明。
 * <p>
 * 每个业务模块的枚举应当复用这里的 HTTP 段：
 * 拍品不存在用 404xx，版本冲突用 409xx，不要自创段位。
 */
public enum CommonResultCode implements ResultCode {

    SUCCESS(20000, "操作成功"),

    /** 参数格式/取值不合法。业务模块若有更具体的原因，应定义自己的 400xx 码 */
    BAD_REQUEST(40000, "请求参数不合法"),

    /** 未携带凭证或凭证已过期。前端应当据此跳登录页，而不是弹一个错误框 */
    UNAUTHORIZED(40100, "未登录或登录已过期"),

    /** 已登录但无权操作该资源（例如商家 A 改商家 B 的拍品） */
    FORBIDDEN(40300, "没有操作权限"),

    /** 资源不存在。业务模块应优先用自己的 404xx 码，说清是什么资源不存在 */
    NOT_FOUND(40400, "请求的资源不存在"),

    /** 路径存在但方法不对，例如对 /goods/{id} 发 POST。通常意味着前端调错了接口 */
    METHOD_NOT_ALLOWED(40500, "请求方法不被支持"),

    /** 请求与资源当前状态冲突（并发修改、状态机不允许）。前端通常应提示"请刷新重试" */
    CONFLICT(40900, "请求与资源当前状态冲突"),

    /** Content-Type 不受支持，例如该传 application/json 却传了 form-urlencoded */
    UNSUPPORTED_MEDIA_TYPE(41500, "不支持的请求内容类型"),

    /**
     * 兜底码。文案刻意模糊：
     * 内部错误细节（异常类名、SQL、堆栈）绝不能出现在响应体里，
     * 那等于把表结构和实现方式公开给攻击者。细节只写进服务端日志。
     */
    INTERNAL_ERROR(50000, "系统繁忙，请稍后重试");

    private final int code;
    private final String message;

    CommonResultCode(int code, String message) {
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
