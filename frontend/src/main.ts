import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import router from './router'
import './styles.css'

// 顺序有讲究：pinia 必须先于 router 安装 ——
// 路由守卫里会 useAuthStore()，而它需要一个已激活的 pinia 实例。
createApp(App).use(createPinia()).use(router).mount('#app')
