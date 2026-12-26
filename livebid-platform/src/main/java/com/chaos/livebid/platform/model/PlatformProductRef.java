package com.chaos.livebid.platform.model;

/**
 * 竞拍商品在平台侧的商品引用（绑定后由平台返回）。
 * <p>
 * 解绑、回传竞拍结果都要带上它，平台才知道说的是哪件商品。
 * 本系统内部主键 goodsId 与平台商品 ID 的对应关系由适配器/平台侧维护，
 * 领域只持有这个不透明的引用，不解释其构成。
 *
 * @param externalProductId 平台侧商品 ID（非空）
 */
public record PlatformProductRef(String externalProductId) {

    public PlatformProductRef {
        if (externalProductId == null || externalProductId.isBlank()) {
            throw new IllegalArgumentException("externalProductId 不能为空");
        }
    }
}
