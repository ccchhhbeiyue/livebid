package com.chaos.livebid.auction.service;

import com.chaos.livebid.auction.dto.AuctionGoodsPageQuery;
import com.chaos.livebid.auction.dto.AuctionGoodsSaveRequest;
import com.chaos.livebid.auction.entity.AuctionGoods;
import com.chaos.livebid.common.api.PageResult;

public interface AuctionGoodsService {

    /**
     * 新增拍品，返回新建的 goodsId。
     * <p>
     * 为什么返回值从 void 改成 Long：创建成功后前端需要立刻知道 ID
     * （跳详情、继续挂到房间、把这张卡片塞进主播的待开拍列表）。
     * 返回 void 会逼前端"新增完再查一次列表找到自己"，多一次往返且不可靠。
     * <p>
     * 入参是 DTO 而不是实体：状态、当前价、出价次数这些字段只能由服务端建立，
     * 让它们不出现在入参类型里，比"约定调用方不要设"可靠得多。
     */
    Long add(AuctionGoodsSaveRequest request);

    void delete(Long goodsId);

    /**
     * 商家编辑拍品可编辑字段。
     * <p>
     * 【goodsId 为什么是单独一个参数，而不是放在 request 里】
     * 旧签名是 update(AuctionGoods)，controller 先 setGoodsId(路径值) 覆盖 body 里的 ID。
     * 那行赋值本身是对的（路径参数为准，否则就是 IDOR 漏洞），
     * 但它依靠“有人记得写这一行”。现在 goodsId 不在 DTO 里，
     * body 根本无处存放一个可能与路径冲突的 ID —— 规则从“记得覆盖”变成“无法表达”。
     * <p>
     * 版本冲突时抛 {@code BusinessException(GOODS_VERSION_CONFLICT)}，不静默覆盖。
     */
    void update(Long goodsId, AuctionGoodsSaveRequest request);

    AuctionGoods getById(Long goodsId);

    /**
     * 分页查该房间下的拍品。
     * <p>
     * 【方法名为什么从 listByRoom 改成 pageByRoom】
     * 返回类型已从 {@code List} 变成 {@code PageResult}，方法名必须跟着承诺这个变化。
     * 叫 list 会让调用方以为拿到的是全量结果，而它实际只是其中一页 ——
     * 这类误解会直接写成 bug（比如拿分页结果去做全量统计）。
     * <p>
     * 【入参为什么是查询对象而不是 (Long roomId, Integer status, int pageNum, int pageSize)】
     * 四个参数还能忍，但查询条件一定会变多（阶段1-2 会加关键字、价格区间、排序字段）。
     * 每加一个条件就要改接口、改实现、改调用方三处签名，
     * 而查询对象只需在类上加一个字段。参数列表长度是接口稳定性的直接指标。
     */
    PageResult<AuctionGoods> pageByRoom(AuctionGoodsPageQuery query);

    /**
     * 开拍：拍品 0未开始 → 1竞拍中，并回写房间的当前拍品（r5）。
     * <p>
     * 【为什么这一步需要事务而 add/update/delete 不需要】
     * 前三个都是单条 SQL，自带原子性；开拍有两个写 —— 改拍品状态 + 回写房间
     * current_goods_id（跨域命令），必须要么都成要么都滚，否则会出现"拍品已竞拍
     * 但房间没记录当前拍品"的不一致。用 @Transactional 把两个写包进一个本地事务。
     * <p>
     * 【开拍只认卖家本人】运营也不能开拍别人的拍品（用户拍板）：开拍是经营决策
     * （何时开、什么节奏），与 r2"开播只认主播本人"同源；运营特权只在审核侧（下架/下播）。
     * <p>
     * 【前置条件】房间必须直播中、且同房无其他竞拍中拍品（互斥），二者都在改状态前校验。
     */
    void start(Long goodsId);
}
