package com.chaos.livebid.auction.service;

import com.chaos.livebid.auction.dto.AuctionGoodsSaveRequest;
import com.chaos.livebid.auction.entity.AuctionGoods;

import java.util.List;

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

    List<AuctionGoods> listByRoom(Long roomId, Integer status);
}
