package com.chaos.livebid.platform.adapter.simulated;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 模拟平台回调签名协议（3-3）：HMAC-SHA256，签名对象为 {@code timestamp\nnonce\nrawBody}。
 * <p>
 * 【为什么签这几样、怎么排】
 * <ul>
 *   <li>timestamp 进签名：攻击者改了时间戳想绕过时间窗校验，签名立刻对不上；</li>
 *   <li>nonce 进签名：攻击者不能篡改 nonce 来回避防重放去重；</li>
 *   <li>rawBody 进签名：报文任何字节被改动，验签失败 —— 必须对"原始请求体文本"签名，
 *       不能对反序列化再序列化的结果签名（字段顺序 / 空白变化会让合法请求验不过）；</li>
 *   <li>用换行分隔：三段内容里不含换行时拼接无歧义，避免"改边界"的拼接碰撞。</li>
 * </ul>
 * <p>
 * 【为什么是常量时间比较】
 * 普通 String.equals 遇到第一个不同字符就返回，响应耗时与"猜中几位"相关 ——
 * 给攻击者逐步猜签名留了时间侧信道。{@link MessageDigest#isEqual} 全程等时比较。
 * <p>
 * 【协议位置】它是模拟平台"特有的入站协议"，只活在 adapter.simulated 包；
 * 真实平台（如抖音）的签名算法各不相同，各自在自己的适配器里实现，不共用本类。
 */
public final class SimulatedCallbackSigner {

    /** 回调时间戳请求头（epoch 毫秒，字符串形式） */
    public static final String HEADER_TIMESTAMP = "X-Platform-Timestamp";

    /** 一次性随机串请求头（防重放） */
    public static final String HEADER_NONCE = "X-Platform-Nonce";

    /** 签名请求头（HMAC-SHA256 小写 hex） */
    public static final String HEADER_SIGNATURE = "X-Platform-Signature";

    private static final String HMAC_SHA256 = "HmacSHA256";

    private SimulatedCallbackSigner() {
    }

    /**
     * 计算回调签名：HMAC-SHA256(secret, timestamp + "\n" + nonce + "\n" + rawBody) → 小写 hex。
     * 模拟平台侧（冒烟脚本）与本地验签共用同一个算法；对相同输入结果确定。
     */
    public static String sign(String secret, String timestamp, String nonce, String rawBody) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("回调签名密钥不能为空");
        }
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
            byte[] digest = mac.doFinal(
                    canonical(timestamp, nonce, rawBody).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            // JDK 必然内置 HmacSHA256，走到这里属环境损坏而非业务失败
            throw new IllegalStateException("HMAC-SHA256 计算失败", e);
        }
    }

    /**
     * 验签：重新计算期望签名并与请求头做常量时间比较。
     * 签名头大小写不敏感（hex 常见大写写法），空白先 trim；缺失/空串直接失败。
     */
    public static boolean verify(String secret, String timestamp, String nonce,
                                 String rawBody, String signature) {
        if (signature == null || signature.isBlank()) {
            return false;
        }
        String expected = sign(secret, timestamp, nonce, rawBody);
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        byte[] actualBytes = signature.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, actualBytes);
    }

    private static String canonical(String timestamp, String nonce, String rawBody) {
        return timestamp + "\n" + nonce + "\n" + rawBody;
    }
}
