package com.chaos.livebid.platform.adapter.douyin;

import com.chaos.livebid.platform.config.PlatformProperties.DouyinCredentials;
import com.chaos.livebid.platform.model.PlatformBidResult;
import com.chaos.livebid.platform.model.PlatformProductRef;
import com.chaos.livebid.platform.model.PlatformRoom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DouyinPlatformAdapter} 插槽的单元测试（3-2）。
 * <p>
 * 插槽当前没有真实平台逻辑，但它的"失败方式"本身是契约的一部分：
 * 每个方法都必须抛出带明确中文说明的 UnsupportedOperationException（点明插槽与动作），
 * 而不是 NPE、空返回或看似成功的静默 no-op —— 后几种会让调用方以为真实平台已经接通。
 */
class DouyinPlatformAdapterTest {

    private final DouyinPlatformAdapter adapter =
            new DouyinPlatformAdapter(new DouyinCredentials("app-id", "app-secret"));
    private final PlatformRoom room = new PlatformRoom("room-1");
    private final PlatformProductRef ref = new PlatformProductRef("prod-1");

    @Test
    void rejectsNullCredentials() {
        assertThrows(IllegalArgumentException.class, () -> new DouyinPlatformAdapter(null));
    }

    @Test
    void allMethodsFailLoudlyAsUnimplementedSlot() {
        assertNotImplemented(() -> adapter.queryLiveState(room), "查询直播状态");
        assertNotImplemented(() -> adapter.getStreamInfo(room), "获取推拉流信息");
        assertNotImplemented(() -> adapter.bindProduct(room, 1L), "绑定竞拍商品");
        assertNotImplemented(() -> adapter.unbindProduct(room, ref), "解绑竞拍商品");

        PlatformBidResult result = new PlatformBidResult(room, ref, 1L, false, 0L,
                new BigDecimal("10.00"), 0, 1_800_000_000_000L);
        assertNotImplemented(() -> adapter.reportBidResult(result), "回传竞拍结果");
    }

    private static void assertNotImplemented(Executable executable, String action) {
        UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, executable);
        assertTrue(ex.getMessage().contains("插槽"), "错误信息应点明插槽状态: " + ex.getMessage());
        assertTrue(ex.getMessage().contains(action), "错误信息应包含具体动作: " + ex.getMessage());
    }
}
