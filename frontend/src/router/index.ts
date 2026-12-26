import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from '../stores/auth'

/**
 * 路由表（1-8）。
 *
 * `meta.public` 与后端 JwtAuthFilter 的白名单是同一个口径：
 * 看热闹（房间广场、直播间）不需要登录，写操作（出价/建房/订单）才需要。
 * 页面级 guard 只是体验优化（少一次 401 往返），真正的权限永远在后端 ——
 * 前端路由守卫永远不是安全边界。
 */
const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', redirect: '/rooms' },
    {
      path: '/login',
      name: 'login',
      component: () => import('../views/LoginView.vue'),
      meta: { public: true },
    },
    {
      path: '/rooms',
      name: 'rooms',
      component: () => import('../views/RoomsView.vue'),
      meta: { public: true },
    },
    {
      path: '/rooms/:roomCode',
      name: 'room',
      component: () => import('../views/RoomView.vue'),
      meta: { public: true },
    },
    {
      path: '/orders',
      name: 'orders',
      component: () => import('../views/OrdersView.vue'),
    },
    { path: '/:pathMatch(.*)*', redirect: '/rooms' },
  ],
})

router.beforeEach((to) => {
  const auth = useAuthStore()
  // 未登录访问私有页：去登录页并带上回跳地址（登录成功后原路返回）
  if (!to.meta.public && !auth.isLoggedIn) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  // 已登录还去登录页：直接回广场
  if (to.name === 'login' && auth.isLoggedIn) {
    return { name: 'rooms' }
  }
  return true
})

export default router
