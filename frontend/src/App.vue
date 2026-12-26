<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import { useAuthStore } from './stores/auth'

const auth = useAuthStore()
const router = useRouter()

const roleLabel = computed(() => {
  switch (auth.role) {
    case 0: return '观众'
    case 1: return '商家'
    case 2: return '运营'
    default: return ''
  }
})

function logout() {
  auth.clear()
  router.push({ name: 'rooms' })
}
</script>

<template>
  <header class="topbar">
    <div class="row">
      <span class="brand">Live<em>Bid</em></span>
      <nav class="nav-links">
        <router-link to="/rooms">房间广场</router-link>
        <router-link v-if="auth.isLoggedIn" to="/orders">我的订单</router-link>
      </nav>
    </div>
    <div class="row">
      <template v-if="auth.isLoggedIn">
        <span class="muted">{{ auth.nickname }}（{{ roleLabel }}）</span>
        <button class="btn btn-sm btn-ghost" @click="logout">退出</button>
      </template>
      <router-link v-else class="btn btn-sm" to="/login">登录</router-link>
    </div>
  </header>
  <router-view />
</template>
