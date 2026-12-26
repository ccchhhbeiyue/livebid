import { http } from './http'
import type { LiveRoom, PageResult } from './types'

/** 直播间接口。URL 标识一律用 roomCode（后端刻意不暴露 roomId 以防枚举） */
export const roomsApi = {
  page(params: { status?: number; pageNum?: number; pageSize?: number }) {
    return http.get<PageResult<LiveRoom>>('/rooms', params)
  },

  getByCode(roomCode: string) {
    return http.get<LiveRoom>(`/rooms/${roomCode}`)
  },

  /** 创建房间，返回对外房间号。streamUrl 由开播后端统一分配，不在创建请求里 */
  create(body: { roomTitle: string; coverImg?: string }) {
    return http.post<string>('/rooms', body)
  },

  start(roomCode: string) {
    return http.post<void>(`/rooms/${roomCode}/start`)
  },

  stop(roomCode: string) {
    return http.post<void>(`/rooms/${roomCode}/stop`)
  },
}
