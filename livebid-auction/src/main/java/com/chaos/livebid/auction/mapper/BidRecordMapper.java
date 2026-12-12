package com.chaos.livebid.auction.mapper;

import com.chaos.livebid.auction.entity.BidRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 出价流水数据访问。
 * <p>
 * 【为什么现在才建】遵循本项目"Mapper 跟着调用方一起写、不为实体预先补全"的约定：
 * BidRecord 实体在建模阶段就有了，但直到 b2 出价闭环才出现第一个真实写入方，此刻才建 Mapper。
 * 预先补全的 Mapper 方法往往猜错调用方形状，等真用到还得改。
 * <p>
 * 【b2 只有 insert】查询（我的出价、按拍品重放）等到有真实读取需求（b4 落库完善、
 * 1-7 落锤重放）时再加，同样是"跟着调用方写"。
 */
@Mapper
public interface BidRecordMapper {

    /**
     * 插入一条出价流水。返回影响行数而非 void：写流水是"绝不能丢"的操作，
     * 调用方需要确认确实落了一行。record_id 通过 useGeneratedKeys 回填（见 XML）。
     * <p>
     * request_id 上有唯一索引 uk_request_id：b2 阶段重复的 requestId 会抛
     * DuplicateKeyException，b3 用它做幂等的 DB 兜底防线。
     */
    int insert(BidRecord record);

    /**
     * 取某拍品<b>有效</b>出价里金额最高的那一条（1-6 落锤兜底）。
     * <p>
     * 【为什么按 bid_price 而不是按 server_time 找"最后一次"】
     * b5 并发压测实测过：server_time 是落库时刻，并发下落库顺序 ≠ Redis 里的执行顺序，
     * 按时间取最后一条可能取到不是最高价的那条。而价格严格递增（出价必须 ≥ 当前价 + 步长），
     * 所以"金额最高的那条"必然就是最后一次被接受的出价，且金额唯一 —— 它才是权威。
     * <p>
     * 走 idx_goods_price (goods_id, bid_price DESC)，与 V1 里
     * "按价格取 TopN（Redis 不可用时的降级查询路径）"的预留意图完全一致。
     * <p>
     * 无人出价时返回 null（不是空对象）—— 调用方据此判流拍。
     *
     * @param goodsId 拍品
     * @return 最高有效出价；无有效出价时为 null
     */
    BidRecord selectTopValidByGoodsId(@Param("goodsId") Long goodsId);

    /**
     * 统计某拍品的有效出价条数（1-6 落锤兜底），供回写 bid_count。
     * <p>
     * 只数 status=1：被拒的出价（status=0）不是成交依据，
     * 混进来会让 bid_count 大于实际生效的出价次数。
     *
     * @param goodsId 拍品
     * @return 有效出价条数
     */
    long countValidByGoodsId(@Param("goodsId") Long goodsId);
}
