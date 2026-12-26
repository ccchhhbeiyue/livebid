package com.chaos.livebid.platform.inbound;

import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.platform.acl.PlatformClockAligner;
import com.chaos.livebid.platform.adapter.simulated.SimulatedCallbackPayload;
import com.chaos.livebid.platform.adapter.simulated.SimulatedCallbackSigner;
import com.chaos.livebid.platform.api.PlatformResultCode;
import com.chaos.livebid.platform.config.PlatformProperties;
import com.chaos.livebid.platform.gateway.LivePlatformInbound;
import com.chaos.livebid.platform.model.PlatformRoom;
import com.chaos.livebid.platform.model.PlatformViewerEvent;
import com.chaos.livebid.platform.model.PlatformViewerEventType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Locale;

/**
 * 模拟平台回调入站服务（3-3）：验签 → 时间窗防重放 → 载荷校验 → nonce / eventId 占位 → 翻译 → 分发。
 * <p>
 * 【处理顺序为什么是这样】
 * 1. 头齐全 / 时间戳解析 / 时间窗 → 2. 验签 → 3. JSON 解析与字段校验 → 4. nonce 占位 → 5. eventId 占位
 * → 6. 翻译并分发。
 * <ul>
 *   <li>时间窗与验签在一切写操作之前：非法来源不消耗任何 Redis 写入（否则可被用来刷爆内存）；</li>
 *   <li>载荷解析与字段校验也在占位之前：签名合法但报文有误（发送方 bug）时，
 *       不浪费 nonce 也不写 eventId —— 修正报文同 eventId 重发仍可被处理；
 *       若先占 eventId 再解析失败，平台重试会永远被"幂等跳过"，事件就丢了；</li>
 *   <li>nonce 先于 eventId：同一请求的请求级防重放先判定，再判业务级幂等。</li>
 * </ul>
 * <p>
 * 【nonce vs eventId 的区别】
 * nonce 是"这一次 HTTP 请求"的唯一标识（防窃取签名后的原样重放，窗口 10 分钟，重放 → 409）；
 * eventId 是"这一条业务事件"的唯一标识（防平台按业务重投：新 nonce 同一事件 → 200 幂等成功且不重复分发，窗口 24 小时）。
 * <p>
 * 【平台时间戳止步于此】payload.occurredAtMillis 经 {@link PlatformClockAligner#translate(long)}
 * 换算成本地统一时钟时刻并记录偏差，原始平台时间不进入领域事件（3-1 唯一时间源纪律）。
 */
@Slf4j
@Service
public class SimulatedCallbackService {

    /** 回调请求头时间戳允许的偏差窗口：±5 分钟（容忍平台与本地时钟秒级漂移，同时限死重放窗口） */
    public static final long TIMESTAMP_WINDOW_MILLIS = 5 * 60 * 1000L;

    /** nonce 防重放占位 TTL：10 分钟（大于 2 倍时间窗，时间窗内重复出现的 nonce 必被拦下） */
    static final Duration NONCE_TTL = Duration.ofMinutes(10);

    /** eventId 幂等占位 TTL：24 小时（覆盖平台按业务异步重投的时间范围） */
    static final Duration EVENT_TTL = Duration.ofHours(24);

    /** Redis key 领域前缀：回调 nonce */
    static final String NONCE_KEY_PREFIX = "livebid:platform:callback:nonce:";

    /** Redis key 领域前缀：回调 eventId */
    static final String EVENT_KEY_PREFIX = "livebid:platform:callback:event:";

    private final PlatformProperties properties;
    private final PlatformClockAligner clockAligner;
    private final PlatformCallbackGuardStore guardStore;
    private final JsonMapper jsonMapper;
    private final LivePlatformInbound livePlatformInbound;

    public SimulatedCallbackService(PlatformProperties properties,
                                    PlatformClockAligner clockAligner,
                                    PlatformCallbackGuardStore guardStore,
                                    JsonMapper jsonMapper,
                                    LivePlatformInbound livePlatformInbound) {
        this.properties = properties;
        this.clockAligner = clockAligner;
        this.guardStore = guardStore;
        this.jsonMapper = jsonMapper;
        this.livePlatformInbound = livePlatformInbound;
    }

    /**
     * 处理一条模拟平台回调。任何校验失败都经 {@link BusinessException} 抛给
     * GlobalExceptionHandler，由它统一转成"业务码 + 对应 HTTP 状态"的响应体。
     *
     * @param timestampHeader X-Platform-Timestamp 请求头原文（可空）
     * @param nonce           X-Platform-Nonce 请求头原文（可空）
     * @param signature       X-Platform-Signature 请求头原文（可空）
     * @param rawBody         原始请求体文本（验签必须用原文；空串表示无正文）
     */
    public void handle(String timestampHeader, String nonce, String signature, String rawBody) {
        String secret = requireSimulatedSecret();

        // 1. 头齐全：缺失任一签名头都视为来源不可信
        if (isBlank(timestampHeader) || isBlank(nonce) || isBlank(signature)) {
            throw new BusinessException(PlatformResultCode.PLATFORM_CALLBACK_UNAUTHORIZED, "回调签名头缺失");
        }

        // 2. 时间窗：拒绝过旧（可能被窃取重放）或来自未来（时钟异常 / 伪造）的请求
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException e) {
            throw new BusinessException(PlatformResultCode.PLATFORM_CALLBACK_UNAUTHORIZED, "回调时间戳格式非法");
        }
        long diff = clockAligner.nowMillis() - timestamp;
        if (diff > TIMESTAMP_WINDOW_MILLIS || diff < -TIMESTAMP_WINDOW_MILLIS) {
            throw new BusinessException(PlatformResultCode.PLATFORM_CALLBACK_UNAUTHORIZED, "回调时间戳超出允许的时间窗");
        }

        // 3. 验签：对 timestamp\nnonce\nrawBody 做 HMAC-SHA256 并常量时间比较
        String timestampText = timestampHeader.trim();
        String nonceText = nonce.trim();
        if (!SimulatedCallbackSigner.verify(secret, timestampText, nonceText, rawBody, signature)) {
            throw new BusinessException(PlatformResultCode.PLATFORM_CALLBACK_UNAUTHORIZED, "回调验签失败");
        }

        // 4. 载荷解析与字段校验（放在占位之前，理由见类注释）
        SimulatedCallbackPayload payload;
        try {
            payload = jsonMapper.readValue(rawBody, SimulatedCallbackPayload.class);
        } catch (Exception e) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "回调载荷不是合法的 JSON");
        }
        PlatformViewerEventType eventType = validateAndResolveType(payload);

        // 5. 防重放：同一 nonce 在窗口内只允许出现一次
        if (!guardStore.tryOccupy(NONCE_KEY_PREFIX + nonceText, NONCE_TTL)) {
            log.warn("平台回调被判定为重放 nonce={}, eventId={}", nonceText, payload.eventId());
            throw new BusinessException(PlatformResultCode.PLATFORM_CALLBACK_REPLAYED);
        }

        // 6. 幂等：eventId 已处理过则直接返回成功，不重复分发（平台重投不触发二次业务副作用）
        if (!guardStore.tryOccupy(EVENT_KEY_PREFIX + payload.eventId().trim(), EVENT_TTL)) {
            log.info("平台回调重复投递（eventId 已处理），幂等跳过 eventId={}", payload.eventId());
            return;
        }

        // 7. 防腐层翻译：平台时间戳 → 本地统一时钟时刻（并记录偏差），再构造归一化领域事件
        long localOccurredAt = clockAligner.translate(payload.occurredAtMillis());
        PlatformViewerEvent event = new PlatformViewerEvent(
                eventType,
                new PlatformRoom(payload.roomCode().trim()),
                payload.viewerId().trim(),
                payload.viewerNickname(),
                payload.content(),
                localOccurredAt);
        log.info("平台回调入站 eventId={}, type={}, roomCode={}, viewerId={}, 平台钟偏差={}ms",
                payload.eventId(), eventType, payload.roomCode().trim(), payload.viewerId().trim(),
                payload.occurredAtMillis() - localOccurredAt);
        livePlatformInbound.receive(event);
    }

    /** 只有当前生效适配器是模拟平台且密钥已配置时才接受回调（真实平台走各自的回调协议） */
    private String requireSimulatedSecret() {
        if (properties.provider() != PlatformProperties.Provider.SIMULATED) {
            throw new BusinessException(PlatformResultCode.PLATFORM_OPERATION_REJECTED,
                    "当前未启用模拟平台，回调端点不可用");
        }
        PlatformProperties.Simulated simulated = properties.simulated();
        if (simulated == null || isBlank(simulated.callbackSecret())) {
            // 启动期 PlatformProperties 已 fail-fast，走到这里是防御性兜底
            throw new BusinessException(PlatformResultCode.PLATFORM_OPERATION_REJECTED,
                    "模拟平台回调密钥未配置");
        }
        return simulated.callbackSecret();
    }

    /** 校验核心字段并解析事件类型；任何一项不合法都转 400（请求参数错误），不消耗防重放/幂等位 */
    private PlatformViewerEventType validateAndResolveType(SimulatedCallbackPayload payload) {
        if (payload == null) {
            throw badRequest("回调载荷不能为空");
        }
        if (isBlank(payload.eventId())) {
            throw badRequest("eventId 不能为空");
        }
        if (isBlank(payload.type())) {
            throw badRequest("type 不能为空");
        }
        PlatformViewerEventType eventType;
        try {
            eventType = PlatformViewerEventType.valueOf(payload.type().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw badRequest("不支持的平台事件类型: " + payload.type());
        }
        if (isBlank(payload.roomCode())) {
            throw badRequest("roomCode 不能为空");
        }
        if (isBlank(payload.viewerId())) {
            throw badRequest("viewerId 不能为空");
        }
        if (payload.occurredAtMillis() <= 0) {
            throw badRequest("occurredAtMillis 必须为正数");
        }
        return eventType;
    }

    private static BusinessException badRequest(String message) {
        return new BusinessException(CommonResultCode.BAD_REQUEST, message);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
