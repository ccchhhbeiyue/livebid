import { http } from './http'
import type { AuctionOrder, PageResult } from './types'

/**
 * 订单接口。
 * orderId 全链路是字符串（雪花 ID 超出 JS 安全整数），路径拼接直接用即可。
 */
export const ordersApi = {
  /** 我的订单：role=buyer 默认；商家看"我卖出的"传 role=seller */
  pageMine(params: { role?: 'buyer' | 'seller'; status?: number; pageNum?: number; pageSize?: number }) {
    return http.get<PageResult<AuctionOrder>>('/orders', params)
  },

  getDetail(orderId: string) {
    return http.get<AuctionOrder>(`/orders/${orderId}`)
  },

  /** 支付：仅买家本人、仅待支付；重复支付幂等返回当前订单 */
  pay(orderId: string) {
    return http.post<AuctionOrder>(`/orders/${orderId}/pay`)
  },

  /** 买家取消：仅待支付；重复取消幂等；已支付/已超时关闭回 409 */
  cancel(orderId: string) {
    return http.post<AuctionOrder>(`/orders/${orderId}/cancel`)
  },
}
