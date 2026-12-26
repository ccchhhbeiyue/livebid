import { defineStore } from 'pinia'
import type { LoginResponse } from '../api/types'

const STORAGE_KEY = 'livebid.auth'

/** localStorage 里持久化的会话形状：令牌 + 登录时的用户摘要 */
interface Session {
  token: string
  user: {
    userId: number
    username: string
    nickname: string
    role: number
    expiresInSeconds: number
  }
}

/** 从 localStorage 恢复；解析失败按"未登录"处理（旧版本残留/手改坏了不该让应用起不来） */
function restore(): { token: string | null; user: Session['user'] | null } {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    if (!raw) return { token: null, user: null }
    const parsed = JSON.parse(raw) as Session
    if (!parsed.token || !parsed.user) return { token: null, user: null }
    return { token: parsed.token, user: parsed.user }
  } catch {
    return { token: null, user: null }
  }
}

/**
 * 登录态（1-8）。
 *
 * 【为什么令牌放 localStorage 而不是内存】
 * 竞拍场景里用户随时可能刷新核对价格，内存态一刷新就掉登录；
 * localStorage 的代价（XSS 可读）由"前端零 innerHTML、纯文本渲染"的纪律对冲。
 * 更高的安全档（httpOnly Cookie + CSRF 双提交）需要后端改令牌下发方式，属后续阶段。
 *
 * 【为什么本 store 不 import 任何 api 模块】
 * 分层死约束：store 只管状态，发请求是组件的职责（登录页调 authApi.login 再调 setSession）。
 * 否则 api/http.ts 与 store 会互相 import，模块初始化顺序变成需要小心推理的隐式知识。
 */
export const useAuthStore = defineStore('auth', {
  state: () => {
    const restored = restore()
    return {
      token: restored.token as string | null,
      user: restored.user as Session['user'] | null,
    }
  },

  getters: {
    isLoggedIn: (state) => Boolean(state.token),
    /** 0观众 1商家 2运营；未登录返回 -1 */
    role: (state) => state.user?.role ?? -1,
    isMerchant: (state) => state.user?.role === 1 || state.user?.role === 2,
    isOperator: (state) => state.user?.role === 2,
    nickname: (state) => state.user?.nickname ?? '',
    userId: (state) => state.user?.userId ?? 0,
  },

  actions: {
    /** 登录成功后写入会话（内存 + localStorage 两份，永远同一时刻同源写入） */
    setSession(resp: LoginResponse) {
      const user: Session['user'] = {
        userId: resp.userId,
        username: resp.username,
        nickname: resp.nickname,
        role: resp.role,
        expiresInSeconds: resp.expiresInSeconds,
      }
      this.token = resp.accessToken
      this.user = user
      localStorage.setItem(STORAGE_KEY, JSON.stringify({ token: resp.accessToken, user }))
    },

    clear() {
      this.token = null
      this.user = null
      localStorage.removeItem(STORAGE_KEY)
    },
  },
})
