package com.chaos.livebid.platform.adapter.simulated;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SimulatedCallbackSigner} 的单元测试（3-3 回调签名协议）。
 * <p>
 * 第一个用例用预计算的已知向量钉死算法与输入拼法（HMAC-SHA256 over
 * "timestamp\nnonce\nrawBody"，小写 hex）；其余用例覆盖验签的接受与各类拒绝分支。
 */
class SimulatedCallbackSignerTest {

    private static final String SECRET = "simulated-callback-secret";
    private static final String TIMESTAMP = "1700000000000";
    private static final String NONCE = "nonce-1";
    private static final String BODY = "{\"eventId\":\"evt-1\",\"type\":\"ENTER\"}";

    /**
     * 已知向量：由 PowerShell .NET HMACSHA256 独立算出（与 Java 实现同算法但互不引用），
     * 任何对密钥编码 / 拼接顺序 / hex 大小写的改动都会让本用例失败。
     */
    private static final String KNOWN_SIGNATURE =
            "b89da1243389edb955ff937db02509eba5dc95a5de74a39692aab5398ca44424";

    @Test
    void signMatchesKnownVector() {
        assertEquals(KNOWN_SIGNATURE, SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY));
    }

    @Test
    void signIsLowercaseHexOf64Chars() {
        String signature = SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY);
        assertEquals(64, signature.length(), "SHA-256 的 hex 长度恒为 64");
        assertEquals(signature.toLowerCase(), signature, "输出必须是小写 hex");
        assertEquals(signature, SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY),
                "同输入签名必须确定可复现");
    }

    @Test
    void verifyAcceptsValidSignature() {
        String signature = SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY);
        assertTrue(SimulatedCallbackSigner.verify(SECRET, TIMESTAMP, NONCE, BODY, signature));
    }

    @Test
    void verifyAcceptsUppercaseHexHeader() {
        String signature = SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY).toUpperCase();
        assertTrue(SimulatedCallbackSigner.verify(SECRET, TIMESTAMP, NONCE, BODY, "  " + signature + " "),
                "hex 大小写与首尾空白不应影响验签");
    }

    @Test
    void verifyRejectsTamperedBody() {
        String signature = SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY);
        assertFalse(SimulatedCallbackSigner.verify(SECRET, TIMESTAMP, NONCE, BODY + " ", signature),
                "报文多一个空白也必须验签失败");
    }

    @Test
    void verifyRejectsTamperedNonceOrTimestamp() {
        String signature = SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY);
        assertFalse(SimulatedCallbackSigner.verify(SECRET, TIMESTAMP, "nonce-2", BODY, signature));
        assertFalse(SimulatedCallbackSigner.verify(SECRET, "1700000000001", NONCE, BODY, signature));
    }

    @Test
    void verifyRejectsWrongSecret() {
        String signature = SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY);
        assertFalse(SimulatedCallbackSigner.verify("another-secret", TIMESTAMP, NONCE, BODY, signature));
    }

    @Test
    void verifyRejectsMissingOrBlankSignature() {
        assertFalse(SimulatedCallbackSigner.verify(SECRET, TIMESTAMP, NONCE, BODY, null));
        assertFalse(SimulatedCallbackSigner.verify(SECRET, TIMESTAMP, NONCE, BODY, "   "));
    }

    @Test
    void differentInputsProduceDifferentSignatures() {
        String base = SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, NONCE, BODY);
        assertNotEquals(base, SimulatedCallbackSigner.sign(SECRET, TIMESTAMP, "nonce-2", BODY));
        assertNotEquals(base, SimulatedCallbackSigner.sign("other-secret", TIMESTAMP, NONCE, BODY));
    }

    @Test
    void signRejectsBlankSecret() {
        assertThrows(IllegalArgumentException.class,
                () -> SimulatedCallbackSigner.sign(null, TIMESTAMP, NONCE, BODY));
        assertThrows(IllegalArgumentException.class,
                () -> SimulatedCallbackSigner.sign("   ", TIMESTAMP, NONCE, BODY));
    }
}
