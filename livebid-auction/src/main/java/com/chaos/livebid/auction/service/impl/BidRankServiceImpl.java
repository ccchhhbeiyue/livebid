package com.chaos.livebid.auction.service.impl;

import com.chaos.livebid.api.RankDiff;
import com.chaos.livebid.api.RankEntry;
import com.chaos.livebid.api.UserQueryApi;
import com.chaos.livebid.auction.api.AuctionResultCode;
import com.chaos.livebid.auction.mapper.AuctionGoodsMapper;
import com.chaos.livebid.auction.redis.BidRankEntry;
import com.chaos.livebid.auction.redis.BidRankStore;
import com.chaos.livebid.auction.service.BidRankService;
import com.chaos.livebid.auction.util.MoneyUtils;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 出价排名查询与增量计算实现（1-4 / 1-5）。
 */
@Service
public class BidRankServiceImpl implements BidRankService {

    private final AuctionGoodsMapper auctionGoodsMapper;
    private final BidRankStore bidRankStore;
    private final UserQueryApi userQueryApi;

    public BidRankServiceImpl(AuctionGoodsMapper auctionGoodsMapper,
                              BidRankStore bidRankStore,
                              UserQueryApi userQueryApi) {
        this.auctionGoodsMapper = auctionGoodsMapper;
        this.bidRankStore = bidRankStore;
        this.userQueryApi = userQueryApi;
    }

    /**
     * {@inheritDoc}
     * <p>
     * 【为什么拍品存在性校验放在"排名为空"之后】
     * 排名非空说明这件拍品一定被开拍过、且有人出过价，拍品必然存在 ——
     * 此时再点查一次 MySQL 是纯浪费，而排行榜是高频读接口（每次出价后前端都会刷）。
     * 只有排名为空时才需要区分"拍品不存在"（404）与"还没人出价"（空列表），
     * 这一次查询只发生在空排名的冷路径上。
     */
    @Override
    public List<RankEntry> top(Long goodsId, int topN) {
        if (goodsId == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "goodsId 不能为空");
        }
        List<BidRankEntry> entries = bidRankStore.top(goodsId, topN);
        if (entries.isEmpty()) {
            if (auctionGoodsMapper.selectById(goodsId) == null) {
                throw new BusinessException(AuctionResultCode.GOODS_NOT_FOUND);
            }
            return List.of();
        }
        return toRankEntries(entries, 1);
    }

    /**
     * {@inheritDoc}
     * <p>
     * 【为什么区间右端要按实际条数收缩】
     * 请求的 to 可能超出榜单总人数（例如要求 [3, 10] 而榜单只有 5 人）。
     * ZREVRANGE 只返回到最后一个成员，若仍按 to=10 报告区间，
     * 前端会拿着一个"第 6~10 名"的空段去替换本地榜单，榜尾直接被抹掉。
     */
    @Override
    public RankDiff diff(Long goodsId, int prevRank, int newRank, int topN) {
        if (goodsId == null || newRank < 1) {
            // newRank < 1 只可能是 Lua 契约漂移（它刚 ZADD 过，出价人必然在榜）。
            // 推一条空 diff 不如不推：前端拿不到区间就保持原状，不会把榜单清空。
            return null;
        }
        int from = newRank;
        int to = prevRank < 1 ? topN : Math.min(prevRank, topN);
        if (to < from) {
            // 名次没升反而降了：只可能发生在 prevRank 已被后来的出价反超的极端时序。
            // 区间至少要包含出价人自己，否则这条推送等于什么都没说。
            to = from;
        }
        List<BidRankEntry> entries = bidRankStore.range(goodsId, from, to);
        if (entries.isEmpty()) {
            return null;
        }
        int actualTo = from + entries.size() - 1;
        return new RankDiff(from, actualTo, toRankEntries(entries, from));
    }

    /**
     * 把存储层的条目翻译成对外契约，并批量补上昵称。
     *
     * @param entries   存储层条目，按名次升序
     * @param startRank 第一条的名次
     */
    private List<RankEntry> toRankEntries(List<BidRankEntry> entries, int startRank) {
        // 昵称走跨域契约批量查：一次 IN 主键查询，而不是每人一次。
        List<Long> userIds = new ArrayList<>(entries.size());
        for (BidRankEntry entry : entries) {
            userIds.add(entry.userId());
        }
        Map<Long, String> nicknames = userQueryApi.findNicknamesByIds(userIds);

        List<RankEntry> ranks = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            BidRankEntry entry = entries.get(i);
            // 查不到昵称就兜底成占位串，绝不让一个脏 ID 把整个排行榜打成 500。
            String nickname = nicknames.getOrDefault(entry.userId(), "用户" + entry.userId());
            ranks.add(new RankEntry(startRank + i, entry.userId(), nickname,
                    MoneyUtils.toYuan(entry.priceFen())));
        }
        return ranks;
    }
}
