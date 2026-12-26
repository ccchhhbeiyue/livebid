package com.chaos.livebid.platform.api;

import com.chaos.livebid.common.api.ResultCode;

/**
 * 直播平台适配域结果码（防腐层对外部错误码的本地翻译目标）。
 * <p>
 * 段位规则与其他域一致：前 3 位对齐 HTTP 状态，后 2 位是域内序号
 * （401xx 回调未授权、404xx 资源不存在、409xx 状态冲突、429xx 限流、5xx 平台侧故障）。
 * 各域独立编号互不冲突，已发布的码值永不改动。
 * <p>
 * 【纪律】适配器必须在边界把平台错误码 / 异常翻译成本枚举的码（经 BusinessException 抛出）：
 * 上层只需要知道"平台拒绝 / 找不到房间 / 被限流 / 平台不可用"，不需要认识某家开放平台的错误码表；
 * 平台原始错误文案也不得直接透传给终端用户（可能泄露内部接口名或运营话术）。
 */
public enum PlatformResultCode implements ResultCode {

    // ===== 401xx 回调未授权 =====

    /** 平台回调验签失败 / 时间戳超出窗口 / 签名头缺失：来源不可信，直接拒绝（3-3） */
    PLATFORM_CALLBACK_UNAUTHORIZED(40101, "平台回调验签失败或签名信息非法"),

    // ===== 404xx 资源不存在 =====

    /** 平台侧不存在该直播间，或该房间未开通对应平台能力 */
    PLATFORM_ROOM_NOT_FOUND(40401, "直播平台中不存在该直播间"),

    // ===== 409xx 状态冲突 =====

    /** 平台明确拒绝了本次操作（参数 / 当前状态不为平台接受） */
    PLATFORM_OPERATION_REJECTED(40901, "直播平台拒绝了本次操作"),

    /** 平台回调被判定为重放请求：nonce 在防重放窗口内已出现过（3-3） */
    PLATFORM_CALLBACK_REPLAYED(40902, "平台回调被判定为重放请求"),

    // ===== 429xx 限流 =====

    /** 平台限流：调用方可以稍后重试 */
    PLATFORM_RATE_LIMITED(42901, "直播平台调用过于频繁，请稍后重试"),

    // ===== 5xx 平台侧故障 =====

    /** 平台不可用：网络超时、平台 5xx、鉴权失败等无法归入业务拒绝的失败 */
    PLATFORM_UNAVAILABLE(50301, "直播平台暂时不可用，请稍后重试");

    private final int code;
    private final String message;

    PlatformResultCode(int code, String message) {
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
