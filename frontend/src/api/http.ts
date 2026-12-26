import axios, { AxiosError, type AxiosRequestConfig } from 'axios'
import router from '../router'
import { useAuthStore } from '../stores/auth'
import type { ApiResult } from './types'

/** 后端成功码（CommonResultCode.SUCCESS） */
const SUCCESS_CODE = 20000

/** 业务错误：code 是后端 5 位业务码，message 可直接展示给用户 */
export class ApiError extends Error {
  readonly code: number

  constructor(code: number, message: string) {
    super(message)
    this.code = code
  }
}

const instance = axios.create({
  // 全部 REST 请求统一走 /api 前缀（dev 由 Vite 代理去前缀转发到 8080，生产由网关同理）。
  // 理由：/rooms 这类路径同时是前端路由，不能拿给代理做前缀匹配，
  // 否则地址栏直进/刷新 /rooms 会拿到后端 JSON 而不是页面。
  baseURL: '/api',
  timeout: 10000,
})

// 令牌只在这里注入一次：组件里永远不手写 Authorization 头。
// 令牌来源是 Pinia store（其初值又从 localStorage 恢复，刷新不丢登录态）。
instance.interceptors.request.use((config) => {
  const auth = useAuthStore()
  if (auth.token) {
    config.headers.Authorization = `Bearer ${auth.token}`
  }
  return config
})

/**
 * 统一解包 `Result<T>`：
 * - code === 20000：把 data 直接给调用方（泛型 T 即业务数据，而不是 AxiosResponse）；
 * - 其余：抛 ApiError，组件 catch 后用 message 提示；
 * - HTTP 401（令牌缺失/过期/无效）：清本地登录态并带 redirect 回登录页 ——
 *   这是全前端唯一允许"替用户导航"的分支，因为继续停留在私有页面也拿不到数据。
 *
 * 【为什么成功码判断放在这里而不是靠 HTTP 状态】
 * 后端失败时 HTTP 状态与 Result.code 前三位一致，但业务码在 body 里；
 * 让每个调用点都写 if (body.code === 20000) 是把同一条契约复制 N 遍。
 * 收在出口一处，组件里只有 try/catch 两件事。
 */
async function request<T>(config: AxiosRequestConfig): Promise<T> {
  try {
    const resp = await instance.request<ApiResult<T>>(config)
    const body = resp.data
    if (body.code !== SUCCESS_CODE) {
      throw new ApiError(body.code, body.msg)
    }
    return body.data
  } catch (err) {
    if (err instanceof ApiError) throw err
    const axiosErr = err as AxiosError<ApiResult<unknown>>
    const status = axiosErr.response?.status
    const body = axiosErr.response?.data
    if (status === 401) {
      const auth = useAuthStore()
      auth.clear()
      const current = router.currentRoute.value
      if (current.name !== 'login') {
        await router.push({ name: 'login', query: { redirect: current.fullPath } })
      }
    }
    throw new ApiError(body?.code ?? status ?? -1, body?.msg ?? '网络异常，请稍后重试')
  }
}

export const http = {
  get<T>(url: string, params?: object): Promise<T> {
    return request<T>({ method: 'get', url, params })
  },
  post<T>(url: string, data?: unknown): Promise<T> {
    return request<T>({ method: 'post', url, data })
  },
}
