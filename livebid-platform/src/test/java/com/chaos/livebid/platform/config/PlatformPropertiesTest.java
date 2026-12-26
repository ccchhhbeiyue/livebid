package com.chaos.livebid.platform.config;

import com.chaos.livebid.platform.config.PlatformProperties.DouyinCredentials;
import com.chaos.livebid.platform.config.PlatformProperties.Provider;
import com.chaos.livebid.platform.config.PlatformProperties.Simulated;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PlatformProperties} 的凭证 fail-fast 校验（3-2 抖音凭证 + 3-3 模拟平台回调密钥）。
 * <p>
 * 测试直接 new record，不启动 Spring 上下文：校验逻辑在紧凑构造器里，纯函数即可验证；
 * 覆盖 provider 必填、simulated 必须有回调密钥、douyin 必须拿到解析后的凭证、占位符原文不算凭证。
 */
class PlatformPropertiesTest {

    private static final DouyinCredentials VALID_CREDENTIALS =
            new DouyinCredentials("app-id-123", "secret-xyz");
    private static final Simulated VALID_SIMULATED =
            new Simulated("local-callback-secret");

    @Test
    void simulatedDoesNotRequireDouyinCredentials() {
        PlatformProperties properties = new PlatformProperties(Provider.SIMULATED, null, VALID_SIMULATED);
        assertEquals(Provider.SIMULATED, properties.provider());
        assertNull(properties.douyin());
        assertEquals("local-callback-secret", properties.simulated().callbackSecret());
    }

    /**
     * 本地默认配置就是 simulated + 未设置 DOUYIN_APP_ID/DOUYIN_APP_SECRET：
     * application.yml 里的占位符会被原样绑定为 "${DOUYIN_APP_ID}"，此时必须放行 ——
     * 否则不配真实平台凭证就起不来，本地开发全被卡死。
     */
    @Test
    void simulatedIgnoresUnresolvedDouyinPlaceholders() {
        PlatformProperties properties = new PlatformProperties(Provider.SIMULATED,
                new DouyinCredentials("${DOUYIN_APP_ID}", "${DOUYIN_APP_SECRET}"), VALID_SIMULATED);
        assertEquals(Provider.SIMULATED, properties.provider());
    }

    /** 3-3：simulated 必须配 callback-secret（缺失 / 空白 / 占位符原文都在启动期拒） */
    @Test
    void simulatedRejectsMissingCallbackSecret() {
        assertSimulatedRejected(null);
        assertSimulatedRejected(new Simulated(null));
        assertSimulatedRejected(new Simulated("   "));
        assertSimulatedRejected(new Simulated("${SIMULATED_CALLBACK_SECRET}"));
    }

    @Test
    void rejectsMissingProvider() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new PlatformProperties(null, null, null));
        assertTrue(ex.getMessage().contains("livebid.platform.provider"));
    }

    @Test
    void douyinAcceptsResolvedCredentials() {
        // douyin 不需要 simulated.callback-secret
        PlatformProperties properties = new PlatformProperties(Provider.DOUYIN, VALID_CREDENTIALS, null);
        assertEquals(Provider.DOUYIN, properties.provider());
        assertEquals("app-id-123", properties.douyin().appId());
    }

    @Test
    void douyinRejectsMissingCredentials() {
        assertDouyinRejected(null);
        assertDouyinRejected(new DouyinCredentials(null, "secret"));
        assertDouyinRejected(new DouyinCredentials("app-id", "   "));
    }

    /** 占位符原文（"${DOUYIN_APP_ID}"）说明环境变量没设，绝不能当凭证用 */
    @Test
    void douyinRejectsUnresolvedEnvPlaceholders() {
        assertDouyinRejected(new DouyinCredentials("${DOUYIN_APP_ID}", "secret"));
        assertDouyinRejected(new DouyinCredentials("app-id", "${DOUYIN_APP_SECRET}"));
    }

    private static void assertDouyinRejected(DouyinCredentials credentials) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new PlatformProperties(Provider.DOUYIN, credentials, null));
        assertTrue(ex.getMessage().contains("DOUYIN_APP_ID"), "错误信息应点明所需环境变量: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("DOUYIN_APP_SECRET"), "错误信息应点明所需环境变量: " + ex.getMessage());
    }

    private static void assertSimulatedRejected(Simulated simulated) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new PlatformProperties(Provider.SIMULATED, null, simulated));
        assertTrue(ex.getMessage().contains("callback-secret"), "错误信息应点明缺失项: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("SIMULATED_CALLBACK_SECRET"),
                "错误信息应点明可覆盖的环境变量: " + ex.getMessage());
    }
}
