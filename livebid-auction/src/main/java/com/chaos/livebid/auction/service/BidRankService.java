package com.chaos.livebid.auction.service;

import com.chaos.livebid.api.RankDiff;
import com.chaos.livebid.api.RankEntry;

import java.util.List;

/**
 * 出价排名查询与增量计算（1-4 / 1-5）。
 * <p>
 * 与 {@link BidService} 分开而不是加一个 rank 方法：出价是观众侧高频写（强绑 Lua 原子操作），
 * 排名是只读展示（公开、匿名可看、可缓存），两者鉴权语义与性能特征都相反，
 * 混在一个接口里会让"这个接口要不要令牌""能不能缓存"这类问题没有统一答案。
 */
public interface BidRankService {

    /**
     * 查某拍品出价排名前 N 名。
     * <p>
     * 编排：读 Redis 排名 → 批量查昵称（跨域 UserQueryApi）→ 组装条目。
     * 拍品不存在抛 {@code BusinessException(GOODS_NOT_FOUND)}；
     * 拍品存在但无人出价返回空列表 —— "还没人出价"是正常业务状态，不是错误。
     *
     * @param goodsId 拍品 ID
     * @param topN    取前几名，由调用方保证在 1~100 之间
     * @return 降序排列的排名，rank 从 1 连续编号
     */
    List<RankEntry> top(Long goodsId, int topN);

    /**
     * 算一次出价导致的排名变化区间（1-5 推送用）。
     * <p>
     * 两个名次必须来自出价函数同一次原子返回（见 BidOutcome 的注释）：
     * 只有与价格推进同处一个原子操作里读到的名次才可信。
     * <p>
     * 区间规则：出价人从 prevRank 升到 newRank（newRank &lt; prevRank），
     * 则 {@code [newRank, prevRank]} 内的名次全部重排；
     * 出价人原本不在榜（prevRank = -1）时区间为 {@code [newRank, topN]}。
     * 两者都按 topN 截断 —— 前端只展示前 topN 名，榜外的人变化了也没人看。
     *
     * @param goodsId  拍品 ID
     * @param prevRank 出价前的名次（1 起），-1 表示原本不在榜
     * @param newRank  出价后的名次（1 起）
     * @param topN     前端展示的榜单条数
     * @return 变化区间；算不出（出价人不在榜、区间为空）时返回 null，调用方跳过推送
     */
    RankDiff diff(Long goodsId, int prevRank, int newRank, int topN);
}
