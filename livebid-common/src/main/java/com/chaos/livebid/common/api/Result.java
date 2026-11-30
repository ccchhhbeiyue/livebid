package com.chaos.livebid.common.api;

import lombok.Getter;

/**
 * 统一响应体。
 * <p>
 * 【为什么是泛型】
 * 旧版的 {@code Object data} 让编译器完全帮不上忙：调用方拿到 Object 必须强转，
 * 转错了要到运行期才 ClassCastException。加上 {@code <T>} 之后，
 * 载荷类型从 service 一路带到 controller，编译期就对齐。
 * <p>
 * 【为什么字段全 final、不提供 setter】
 * 响应体是"已经决定好要发出去的东西"，构造完就不该再被改。
 * 旧版用 {@code @Data}（含 setter），等于任何拿到 Result 的代码都能改它的 code。
 * 不可变不是洁癖，是直接消灭一整类 bug：改不了，就不会被改错。
 * 所以对外只留静态工厂方法，构造路径唯一且受控。
 * <p>
 * 【为什么错误时也保留 data 字段（返回 null 而不是省略）】
 * 响应结构稳定，前端不必先判断"这个字段在不在"。
 * 用 {@code @JsonInclude(NON_NULL)} 省掉 null 能少几个字节，
 * 代价是前端要写两套取值逻辑 —— 这个交换不划算。
 *
 * @param <T> 业务载荷类型；无载荷时用 {@link Void}
 */
@Getter
public final class Result<T> {

    /** 5 位业务码，见 {@link ResultCode} 的编码规则。前 3 位即对应的 HTTP 状态 */
    private final int code;

    /** 面向用户的提示文案，可直接展示；不含异常类名、SQL、堆栈等内部细节 */
    private final String msg;

    /** 业务载荷，失败时为 null */
    private final T data;

    private Result(int code, String msg, T data) {
        this.code = code;
        this.msg = msg;
        this.data = data;
    }

    /** 成功，无载荷。用于删除、状态变更这类"只要知道成没成"的操作 */
    public static Result<Void> success() {
        return new Result<>(CommonResultCode.SUCCESS.getCode(), CommonResultCode.SUCCESS.getMessage(), null);
    }

    /** 成功，带载荷 */
    public static <T> Result<T> success(T data) {
        return new Result<>(CommonResultCode.SUCCESS.getCode(), CommonResultCode.SUCCESS.getMessage(), data);
    }

    /** 失败，文案取结果码里预定义的那一句 */
    public static <T> Result<T> error(ResultCode resultCode) {
        return new Result<>(resultCode.getCode(), resultCode.getMessage(), null);
    }

    /**
     * 失败，用调用方给的文案覆盖预定义文案。
     * <p>
     * 什么时候用这个：结果码相同但原因需要说得更具体。
     * 例如同样是 400xx 参数错误，"起拍价必须大于 0" 比 "请求参数不合法" 有用得多。
     * 但覆盖的文案必须是能给人看的，不要把 {@code ex.getMessage()} 直接塞进来 ——
     * 那可能含有 SQL 片段或类名。
     */
    public static <T> Result<T> error(ResultCode resultCode, String msg) {
        return new Result<>(resultCode.getCode(), msg, null);
    }

    /**
     * 【刻意不提供 getHttpStatus()】
     * 第一版在这里写了 {@code public int getHttpStatus() { return code / 100; }}，
     * 结果冒烟测试里发现响应体多了一个 {@code "httpStatus":200} 字段 ——
     * Jackson 会把任何 public getter 当成一个待序列化的属性。
     * <p>
     * 两个修法：加 {@code @JsonIgnore}（代价：给 livebid-common 引入 jackson 依赖），
     * 或者把方法删掉。选后者，因为 HTTP 状态本来就属于 {@link ResultCode}（它已有
     * 同名 default 方法），不属于对前端公开的响应体 —— 需要时从结果码上取就行。
     * <p>
     * 这也是一个通用教训：<b>往一个会被序列化的类上加 public 方法，就是在改 API 契约</b>。
     */
    @Override
    public String toString() {
        return "Result{code=" + code + ", msg='" + msg + "', data=" + data + '}';
    }
}
