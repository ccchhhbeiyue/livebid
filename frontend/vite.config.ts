import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

/**
 * 开发代理：前端 dev server（5173）与后端（8080）不同源。
 *
 * 【为什么要给 API 统一挂 /api 前缀】
 * 代理是按路径前缀匹配的，而 /rooms 既是后端接口前缀、又是前端路由路径。
 * 若直接代理 /rooms，浏览器"地址栏直进/刷新" /rooms 时，Vite 会先命中代理，
 * 把页面请求转发给后端，用户看到的是裸 JSON 而不是应用。
 * 把全部 REST 接口收到 /api 下、代理时再去掉前缀，页面路径（/rooms、/orders…）
 * 就只剩 SPA fallback 一条去处；生产网关按同一约定转发即可，前端代码不感知环境。
 *
 * /ws 必须单独配 ws: true：普通 HTTP 代理不理解 WebSocket 的 Upgrade 握手，
 * 不开启时浏览器会收到 400/断开，而报错信息出现在 WS 层、HTTP 日志里看不到。
 * 前端没有 /ws 开头的页面路由，不存在同类冲突。
 */
export default defineConfig({
  plugins: [vue()],
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8080',
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/api/, ''),
      },
      '/ws': { target: 'ws://localhost:8080', ws: true },
      // 图片上传（2-2）：后端返回的 url 是站内相对路径 /uploads/yyyyMM/xxx.ext，
      // <img src> 会直接打到 dev server，这里原样转发（不 rewrite）。
      // 前端没有 /uploads 开头的页面路由，不存在与 SPA fallback 的冲突。
      '/uploads': { target: 'http://localhost:8080', changeOrigin: true },
    },
  },
})
