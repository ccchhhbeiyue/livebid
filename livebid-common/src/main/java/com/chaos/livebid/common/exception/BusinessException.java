package com.chaos.livebid.common.exception;

import com.chaos.livebid.common.api.ResultCode;

/**
 * 业务异常：表示"请求被业务规则拒绝"，而不是"程序出错了"。
 * <p>
 * 【为什么不能直接抛 IllegalStateException】
 * 全局异常处理器需要把异常分成两类处理：
 * <ul>
 *   <li>业务拒绝 → 返回 4xx + 具体业务码，日志级别 INFO/WARN（这是正常业务流量）</li>
 *   <li>程序故障 → 返回 500 + 模糊文案，日志级别 ERROR 并打完整堆栈（这需要有人来看）</li>
 * </ul>
 * {@code IllegalStateException} 无法区分这两类 —— 它既可能是"拍品已开始竞拍不可改"，
 * 也可能是"某个字段忘了初始化"。分不清就只能一律当 500，
 * 于是前端永远看不到有用的提示，而真正的故障被淹没在业务拒绝的噪音里。
 * <p>
 * 业务异常的定义性特征就是：<b>它随身带着一个业务码</b>。
 * <p>
 * 【为什么继承 RuntimeException 而不是 Exception】
 * 受检异常会污染整条调用链的签名：service 接口、实现、controller 全都要写 throws，
 * 而调用方除了往上抛也没有别的事可做。业务拒绝是流程的一部分，
 * 用非受检异常让签名保持干净，由全局异常处理器统一收口。
 * <p>
 * 【为什么保留堆栈】
 * 有些项目会重写 {@code fillInStackTrace()} 返回 this 来省开销
 * （业务异常量大时填充堆栈确实有成本）。这里不这么做：
 * 阶段1-3 出价核心会大量抛业务异常，届时若线上出现"不该被拒绝的请求被拒绝了"，
 * 没有堆栈就完全无法定位是哪一层判断出的问题。
 * 等真测出这是瓶颈再优化，不要提前付出可观测性的代价。
 */
public class BusinessException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 业务码。全局异常处理器据此推出 HTTP 状态与响应体 */
    private final ResultCode resultCode;

    public BusinessException(ResultCode resultCode) {
        super(resultCode.getMessage());
        this.resultCode = resultCode;
    }

    /**
     * @param message 覆盖 resultCode 里的默认文案，用于把原因说得更具体。
     *                必须是人能看懂的话，不要传 {@code ex.getMessage()}
     */
    public BusinessException(ResultCode resultCode, String message) {
        super(message);
        this.resultCode = resultCode;
    }

    /**
     * @param cause 触发本异常的原因。只在"由另一个异常翻译而来"时使用，
     *              例如捕获数据访问异常后翻译成业务码 —— 保留 cause 才能在日志里看到根因
     */
    public BusinessException(ResultCode resultCode, String message, Throwable cause) {
        super(message, cause);
        this.resultCode = resultCode;
    }

    public ResultCode getResultCode() {
        return resultCode;
    }
}
