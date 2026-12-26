package com.chaos.livebid.web;

import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.common.exception.BusinessException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

/**
 * 全局异常处理器：把所有异常收口成统一的 {@link Result} 响应体。
 * <p>
 * 【为什么放在 livebid-app 而不是 livebid-common】
 * {@code @RestControllerAdvice} 是 web 层关注点，依赖 spring-webmvc；
 * 而 common 刻意保持薄（只依赖 spring-context / slf4j / jakarta.annotation），
 * 一旦为它引入 web，所有依赖 common 的模块都会被动拖进 MVC 运行时。
 * 且全工程只需要一个处理器 —— app 本就是"把各模块装配成一个应用"的那一层。
 * 将来拆微服务时，每个服务有自己的 app 模块，各自带一份，这个位置依然正确。
 * <p>
 * 【为什么真的设置 HTTP 状态码，而不是一律返回 200】
 * 另一派做法是"HTTP 恒 200，错误只体现在 body 的 code 里"。这里不采用，因为
 * 网关的重试与熔断策略、Prometheus 的 5xx 告警、CDN 与浏览器的缓存行为，
 * <b>全都只看 HTTP 状态码</b>。一律 200 意味着线上真的挂了的时候，
 * 监控看到的仍然是一片绿色的 200 —— 告警系统对故障完全失明。
 * body 里的 5 位业务码是给前端做细分支用的，两者职责不同，不是二选一。
 * <p>
 * 【日志级别的分野，这是本类最重要的设计】
 * <ul>
 *   <li>业务拒绝（4xx）→ WARN，<b>不打堆栈</b>。这是正常业务流量，
 *       用户点了不该点的按钮就会发生。打上堆栈会把日志淹掉，
 *       真正的故障反而找不到 —— 日志的价值取决于信噪比，不取决于信息量。</li>
 *   <li>系统故障（5xx）→ ERROR，<b>打完整堆栈</b>。同时响应体只给模糊文案，
 *       绝不把异常类名、SQL、堆栈透给客户端：那等于公开表结构与实现方式。</li>
 * </ul>
 * <p>
 * 【★ 兜底 Exception 处理器的副作用，这是本类最容易踩的坑】
 * Spring 本来就能把一批标准 MVC 异常映射成正确的 4xx（由 DefaultHandlerExceptionResolver 完成）。
 * 但 ExceptionHandlerExceptionResolver 的优先级更高，一旦本类声明了
 * {@code @ExceptionHandler(Exception.class)}，<b>那些标准异常会全部被兜底分支抢走变成 500</b>。
 * 后果："少了必填查询参数"、"方法不支持" 这类明显的客户端错误会污染 5xx 告警。
 * 所以下面那几个看起来"多余"的 handler 并不是多余的 ——
 * 它们是在把被兜底分支抢走的东西补回来。<b>新增一个标准异常类型时必须同步在这里登记</b>。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 业务异常：请求被业务规则拒绝。
     * <p>
     * HTTP 状态从结果码上取（{@link com.chaos.livebid.common.api.ResultCode#getHttpStatus()}），
     * 由业务码前 3 位推出，所以不会出现"业务码说 404、HTTP 却是 500"这种自相矛盾。
     * 注意不从 Result 上取：响应体只应包含对前端公开的字段，
     * 往上面加 public getter 会被 Jackson 当成属性序列化出去。
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Result<Void>> handleBusiness(BusinessException ex) {
        Result<Void> body = Result.error(ex.getResultCode(), ex.getMessage());
        // 不打堆栈：业务拒绝是预期内的流量分支，堆栈只会污染日志
        log.warn("业务拒绝 code={}, msg={}", body.getCode(), body.getMsg());
        return ResponseEntity.status(ex.getResultCode().getHttpStatus()).body(body);
    }

    /**
     * {@code @Valid @RequestBody} 校验失败。
     * <p>
     * 把所有字段错误拼成一句 "字段: 原因" 而不是只返回第一条 ——
     * 表单类接口只报第一个错，用户改完提交又报第二个，来回三四趟才能填对。
     * 一次性说清全部问题，前端还能按字段名把错误定位到具体输入框。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleBodyValidation(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(GlobalExceptionHandler::formatFieldError)
                .collect(Collectors.joining("; "));
        return badRequest(detail);
    }

    /**
     * 表单/查询参数绑定校验失败（{@code @Valid} 用在非 {@code @RequestBody} 的参数上）。
     * 与上一条分开写而不是共用：两者的错误来源不同，
     * 混在一个方法里就得靠 instanceof 判断，可读性反而更差。
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<Result<Void>> handleBindValidation(BindException ex) {
        String detail = ex.getFieldErrors().stream()
                .map(GlobalExceptionHandler::formatFieldError)
                .collect(Collectors.joining("; "));
        return badRequest(detail);
    }

    /**
     * 方法级参数校验失败（{@code @Validated} 标在类上，约束注解直接标在方法参数上）。
     * <p>
     * 【当前项目里没有触发路径，这一条属防御性登记】
     * 本项目的校验全部走对象绑定：请求体用 {@code @Valid @RequestBody XxxRequest}
     * （抛 MethodArgumentNotValidException），GET 查询参数用 {@code @Valid XxxPageQuery}
     * （抛 BindException）。只有把约束注解直接标在<b>方法参数</b>上、
     * 且所在类标了 {@code @Validated} 时才会抛本异常 ——
     * 比如将来给 service 写 {@code find(@NotNull Long roomId)} 并给类加 @Validated。
     * <p>
     * 既然现在用不到，为什么还留着：理由与其他几个标准 MVC handler 完全相同 ——
     * 一旦将来引入这种写法而这里没有对应处理器，兜底分支会把一个 400 变成 500，
     * 而"参数没传"被记成服务端故障是最难自查的一类归类错误。
     * 删掉它省不了什么，留着能挡住一次事故。
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Result<Void>> handleConstraintViolation(ConstraintViolationException ex) {
        String detail = ex.getConstraintViolations().stream()
                .map(GlobalExceptionHandler::formatViolation)
                .collect(Collectors.joining("; "));
        return badRequest(detail);
    }

    /**
     * 请求体无法解析：JSON 语法错误、字段类型对不上（例如给 BigDecimal 传了 "abc"）。
     * <p>
     * 必须单独接住。默认行为下它会落到兜底的 Exception 分支变成 500，
     * 而"客户端发来的 JSON 是坏的"显然不是服务端故障 ——
     * 归类错误会直接污染 5xx 告警的准确性。
     * <p>
     * 注意日志里只记 ex 的 message，不记堆栈：这类异常量大且原因单一，
     * 但 message 里可能含有请求体片段，所以只进日志、不进响应体。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Result<Void>> handleUnreadable(HttpMessageNotReadableException ex) {
        log.warn("请求体无法解析: {}", ex.getMessage());
        return ResponseEntity.status(CommonResultCode.BAD_REQUEST.getHttpStatus())
                .body(Result.error(CommonResultCode.BAD_REQUEST, "请求体格式错误，无法解析"));
    }

    /**
     * 路径参数/查询参数类型不匹配，例如 {@code /goods/abc} 而方法签名是 Long。
     * 同样属于客户端错误，不能让它在兜底分支里变成 500。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Result<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        log.warn("参数类型不匹配 name={}, value={}", ex.getName(), ex.getValue());
        return badRequest("参数 " + ex.getName() + " 的格式不正确");
    }

    /**
     * 访问了不存在的路径。
     * <p>
     * Spring Boot 3.2 起静态资源处理器会抛这个异常而不是直接走默认错误页。
     * 接住它是为了让 404 也用统一的 Result 结构 ——
     * 否则前端会碰到两种完全不同的错误响应格式，需要写两套解析逻辑。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Result<Void>> handleNotFound(NoResourceFoundException ex) {
        log.warn("路径不存在: {}", ex.getResourcePath());
        return ResponseEntity.status(CommonResultCode.NOT_FOUND.getHttpStatus())
                .body(Result.error(CommonResultCode.NOT_FOUND));
    }

    /**
     * 缺少必填的请求参数，例如 {@code @RequestParam Long roomId} 但 URL 里没带 roomId。
     * <p>
     * 不接住它就会落到兜底分支变成 500 —— 而"客户端没传必填参数"显然不是服务端故障。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Result<Void>> handleMissingParam(MissingServletRequestParameterException ex) {
        log.warn("缺少必填参数 name={}, type={}", ex.getParameterName(), ex.getParameterType());
        return badRequest("缺少必填参数 " + ex.getParameterName());
    }

    /**
     * 路径存在但 HTTP 方法不对，例如对 {@code /goods/1} 发 POST。
     * 不接住则兜底分支会把它变成 500，而它本该是 405。
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Result<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        log.warn("请求方法不被支持: {}", ex.getMessage());
        return ResponseEntity.status(CommonResultCode.METHOD_NOT_ALLOWED.getHttpStatus())
                .body(Result.error(CommonResultCode.METHOD_NOT_ALLOWED));
    }

    /** Content-Type 不受支持，例如该传 application/json 却传了 form-urlencoded */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Result<Void>> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex) {
        log.warn("Content-Type 不受支持: {}", ex.getMessage());
        return ResponseEntity.status(CommonResultCode.UNSUPPORTED_MEDIA_TYPE.getHttpStatus())
                .body(Result.error(CommonResultCode.UNSUPPORTED_MEDIA_TYPE));
    }

    /**
     * 上传文件超过 spring.servlet.multipart 的大小上限（2-2）。
     * <p>
     * 不登记就会被兜底的 Exception 分支抢走，变成 500「系统繁忙」——
     * 而「选的图太大」是典型的客户端错误，必须保持 4xx 归类。
     * 具体上限写在 application.yml（max-file-size），文案不写死数字，避免两处漂移。
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleUploadSizeExceeded(MaxUploadSizeExceededException ex) {
        log.warn("上传文件超过大小上限: {}", ex.getMessage());
        return badRequest("上传文件过大，请压缩后重试");
    }

    /**
     * 兜底分支：所有没被上面接住的异常。
     * <p>
     * 【响应体为什么刻意模糊】
     * 这里能拿到的 ex.getMessage() 可能包含 SQL 语句、表名列名、类的全限定名、
     * 甚至文件路径。透给客户端等于把内部实现公开给攻击者，
     * 是 OWASP 明确列出的信息泄露。所以文案固定为"系统繁忙"，细节只进日志。
     * <p>
     * 【为什么必须打完整堆栈】
     * 这是唯一能定位问题的信息，且它只存在于服务端日志里。
     * 注意用 log.error(msg, ex) 的形式把异常作为最后一个参数传入 ——
     * 写成 log.error("... " + ex.getMessage()) 只会得到一行消息，堆栈全丢，
     * 这是排查线上问题时最常见也最致命的 logging 误用。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnexpected(Exception ex) {
        log.error("未预期的系统异常", ex);
        return ResponseEntity.status(CommonResultCode.INTERNAL_ERROR.getHttpStatus())
                .body(Result.error(CommonResultCode.INTERNAL_ERROR));
    }

    private static ResponseEntity<Result<Void>> badRequest(String detail) {
        log.warn("参数校验失败: {}", detail);
        return ResponseEntity.status(CommonResultCode.BAD_REQUEST.getHttpStatus())
                .body(Result.error(CommonResultCode.BAD_REQUEST, detail));
    }

    private static String formatFieldError(FieldError error) {
        return error.getField() + ": " + error.getDefaultMessage();
    }

    /**
     * 从 ConstraintViolation 里取字段名。
     * <p>
     * {@code getPropertyPath()} 返回的是 "方法名.参数名" 的完整路径
     * （形如 {@code "find.roomId"}），方法名对前端没有意义还会泄漏内部实现，
     * 所以只保留最后一段。
     */
    private static String formatViolation(ConstraintViolation<?> violation) {
        String path = violation.getPropertyPath().toString();
        int lastDot = path.lastIndexOf('.');
        String field = lastDot >= 0 ? path.substring(lastDot + 1) : path;
        return field + ": " + violation.getMessage();
    }
}
