package com.chaos.livebid.platform.web;

import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.platform.adapter.simulated.SimulatedCallbackSigner;
import com.chaos.livebid.platform.inbound.SimulatedCallbackService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 模拟平台回调入站端点（3-3）。
 * <p>
 * 【为什么此端点可以绕过 JwtAuthFilter（白名单 POST /platform/callbacks/**）】
 * 调用方是"平台服务器"而不是本系统的登录用户 —— 它不可能携带用户 JWT。
 * 认证由回调协议自己完成：HMAC-SHA256 验签（持有 callback-secret 才算合法来源）
 * + 时间窗 + nonce 防重放 + eventId 幂等，见 {@link SimulatedCallbackService}。
 * <p>
 * 【为什么入参是 String 原文而不是反序列化后的对象】
 * 验签必须对"原始请求体字节对应的文本"计算；若让 MVC 先反序列化对象再序列化回去验签，
 * 字段顺序 / 空白 / 数字格式的变化会让合法请求验签失败。所以收原文、自己解析。
 * 请求头声明 required=false：缺失时交给 service 判 401，而不是让 MVC 先报 400 ——
 * 错误码语义更准确（缺签名头属于"未授权"而非"参数格式错"）。
 */
@RestController
@RequestMapping("/platform/callbacks")
public class PlatformCallbackController {

    private final SimulatedCallbackService simulatedCallbackService;

    public PlatformCallbackController(SimulatedCallbackService simulatedCallbackService) {
        this.simulatedCallbackService = simulatedCallbackService;
    }

    /**
     * 接收模拟平台回调。
     * <pre>{@code
     * POST /platform/callbacks/simulated
     * X-Platform-Timestamp: 1700000000000
     * X-Platform-Nonce: <一次性随机串>
     * X-Platform-Signature: <hex(HMAC-SHA256(secret, timestamp\nnonce\nrawBody))>
     * }</pre>
     * 成功（含重复投递的幂等成功）返回 200 空载荷；验签/时间窗失败 401、
     * 重放 409、载荷非法 400，均由 GlobalExceptionHandler 统一转响应体。
     */
    @PostMapping("/simulated")
    public Result<Void> simulatedCallback(
            @RequestHeader(value = SimulatedCallbackSigner.HEADER_TIMESTAMP, required = false) String timestamp,
            @RequestHeader(value = SimulatedCallbackSigner.HEADER_NONCE, required = false) String nonce,
            @RequestHeader(value = SimulatedCallbackSigner.HEADER_SIGNATURE, required = false) String signature,
            @RequestBody(required = false) String rawBody) {
        simulatedCallbackService.handle(timestamp, nonce, signature, rawBody == null ? "" : rawBody);
        return Result.success();
    }
}
