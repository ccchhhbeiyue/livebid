import { http } from './http'
import type { LoginResponse } from './types'

/** 账号接口：注册（POST /users）与登录（POST /users/login） */
export const authApi = {
  /** 注册固定为观众（role=0），商家/运营角色只能由后台分配 —— 后端契约里就没有 role 字段 */
  register(body: { username: string; nickname: string; password: string }) {
    return http.post<number>('/users', body)
  },

  login(body: { username: string; password: string }) {
    return http.post<LoginResponse>('/users/login', body)
  },
}
