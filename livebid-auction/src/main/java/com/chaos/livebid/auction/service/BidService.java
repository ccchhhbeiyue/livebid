package com.chaos.livebid.auction.service;

import com.chaos.livebid.auction.dto.BidRequest;
import com.chaos.livebid.auction.dto.BidResultVO;
import com.chaos.livebid.auction.dto.GoodsLiveVO;

/**
 * 出价服务（b2 出价最小闭环）。
 * <p>
 * 与拍品管理（{@link AuctionGoodsService}）分成两个接口，而不是往后者加一个 bid 方法：
 * 拍品管理是商家侧的增删改查（低频、写 MySQL），出价是观众侧的竞拍（高频洪峰、权威在 Redis、
 * 强绑 Lua 原子操作）——两者的权限模型、性能特征、依赖都不同，混在一个 service 里会互相污染。
 */
public interface BidService {

    /**
     * 对一件拍品出价。
     * <p>
     * 编排：资格校验（仅观众）→ 元转分 → 幂等去重（SETNX）→ FCALL 原子校验并推进热态
     * → 写有效流水（uk_request_id 兜底幂等）→ 返回新价。
     * 出价被拒时抛 {@code BusinessException}（40905/40906/40907/40908），不落库（被拒也落库在 b4 补）。
     *
     * @param goodsId 拍品 ID（来自路径，不来自 body）
     * @param request 出价金额、幂等号、客户端发起时刻
     * @return 出价后的当前最高价与累计出价次数
     */
    BidResultVO bid(Long goodsId, BidRequest request);

    /**
     * 查询一件拍品的竞拍热态快照（2-1）。
     * <p>
     * 只读 Redis 热态，不查 DB：未开拍/已落锤时热态键不存在，running=false。
     * 中途进房/刷新的人靠它对齐当前价、领先者、结束时刻与阶段（首手窗口/静默期/确认期）。
     *
     * @param goodsId 拍品 ID
     * @return 热态快照；热态不存在时 running=false，规则时长仍返回平台配置值
     */
    GoodsLiveVO live(Long goodsId);
}
