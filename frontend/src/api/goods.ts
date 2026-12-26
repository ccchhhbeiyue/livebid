import { http } from './http'
import type { AuctionGoods, BidRequest, BidResultVO, GoodsLiveVO, GoodsSaveRequest, PageResult, RankEntry } from './types'

/** 拍品与出价接口 */
export const goodsApi = {
  /** 房间拍品列表（roomId 必填，status 缺省即不过滤） */
  pageByRoom(params: { roomId: number; status?: number; pageNum?: number; pageSize?: number }) {
    return http.get<PageResult<AuctionGoods>>('/goods', params)
  },

  getById(goodsId: number) {
    return http.get<AuctionGoods>(`/goods/${goodsId}`)
  },

  /** 新增拍品，返回 goodsId */
  add(body: GoodsSaveRequest) {
    return http.post<number>('/goods', body)
  },

  /** 开拍：只对未开始（status=0）且房间直播中的拍品有效 */
  start(goodsId: number) {
    return http.post<void>(`/goods/${goodsId}/start`)
  },

  /**
   * 出价：价格校验、幂等、每手重置结束时刻全部在服务端（Redis Lua 原子完成）
   */
  bid(goodsId: number, body: BidRequest) {
    return http.post<BidResultVO>(`/goods/${goodsId}/bid`, body)
  },

  /** 排行榜 topN。公开接口（GET 白名单），未登录也能看 */
  rank(goodsId: number, top = 10) {
    return http.get<RankEntry[]>(`/goods/${goodsId}/rank`, { top })
  },

  /**
   * 竞拍热态快照（2-1）：中途进房/刷新时对齐当前价、领先者、真实结束时刻与阶段。
   * 公开接口（GET 白名单）；热态不存在时 running=false。
   */
  live(goodsId: number) {
    return http.get<GoodsLiveVO>(`/goods/${goodsId}/live`)
  },
}
