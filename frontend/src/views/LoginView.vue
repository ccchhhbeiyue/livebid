<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { authApi } from '../api/auth'
import { ApiError } from '../api/http'
import { useAuthStore } from '../stores/auth'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()

const mode = ref<'login' | 'register'>('login')
const loading = ref(false)
const error = ref('')
const notice = ref('')

const loginForm = reactive({ username: '', password: '' })
const registerForm = reactive({ username: '', nickname: '', password: '' })

function switchMode(next: 'login' | 'register') {
  mode.value = next
  error.value = ''
  notice.value = ''
}

async function submitLogin() {
  error.value = ''
  if (!loginForm.username || !loginForm.password) {
    error.value = '请输入登录名与密码'
    return
  }
  loading.value = true
  try {
    const resp = await authApi.login(loginForm)
    auth.setSession(resp)
    // redirect 由路由守卫/出价入口带过来；它不是安全边界（后端仍逐个接口鉴权），
    // 只影响登录后的落点。用 replace 而非 push：登录页不该留在浏览器回退栈里。
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/rooms'
    await router.replace(redirect)
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '登录失败，请稍后重试'
  } finally {
    loading.value = false
  }
}

async function submitRegister() {
  error.value = ''
  const { username, nickname, password } = registerForm
  if (!username || !nickname || !password) {
    error.value = '请填写完整的注册信息'
    return
  }
  // 前端这层只为即时提示；权威校验在后端 DTO 注解（密码 8~32 位且含字母数字）
  if (!/^(?=.*[A-Za-z])(?=.*\d).{8,32}$/.test(password)) {
    error.value = '密码需 8~32 位且同时包含字母和数字'
    return
  }
  loading.value = true
  try {
    await authApi.register(registerForm)
    loginForm.username = username
    loginForm.password = ''
    mode.value = 'login'
    notice.value = '注册成功，请登录'
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '注册失败，请稍后重试'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <main class="page" style="max-width: 420px; padding-top: 80px;">
    <div class="panel">
      <h2>{{ mode === 'login' ? '登录 LiveBid' : '注册观众账号' }}</h2>
      <p v-if="mode === 'register'" class="muted" style="margin-top: -6px;">
        注册账号固定为观众角色；商家与运营由后台分配。
      </p>

      <div v-if="error" class="alert">{{ error }}</div>
      <div v-if="notice" class="alert alert-ok">{{ notice }}</div>

      <form v-if="mode === 'login'" @submit.prevent="submitLogin">
        <div class="field">
          <label for="login-username">登录名</label>
          <input id="login-username" v-model.trim="loginForm.username" class="input"
                 autocomplete="username" placeholder="4~64 位字母/数字/下划线" />
        </div>
        <div class="field">
          <label for="login-password">密码</label>
          <input id="login-password" v-model="loginForm.password" type="password" class="input"
                 autocomplete="current-password" placeholder="8~32 位" />
        </div>
        <button class="btn btn-primary btn-block" type="submit" :disabled="loading">
          {{ loading ? '登录中…' : '登录' }}
        </button>
        <p class="muted" style="margin-top: 12px;">
          还没有账号？<a href="#" @click.prevent="switchMode('register')">注册一个</a>
        </p>
      </form>

      <form v-else @submit.prevent="submitRegister">
        <div class="field">
          <label for="reg-username">登录名</label>
          <input id="reg-username" v-model.trim="registerForm.username" class="input"
                 autocomplete="username" placeholder="4~64 位字母/数字/下划线" />
        </div>
        <div class="field">
          <label for="reg-nickname">昵称</label>
          <input id="reg-nickname" v-model.trim="registerForm.nickname" class="input" placeholder="展示用昵称" />
        </div>
        <div class="field">
          <label for="reg-password">密码</label>
          <input id="reg-password" v-model="registerForm.password" type="password" class="input"
                 autocomplete="new-password" placeholder="8~32 位，须含字母和数字" />
        </div>
        <button class="btn btn-primary btn-block" type="submit" :disabled="loading">
          {{ loading ? '注册中…' : '注册' }}
        </button>
        <p class="muted" style="margin-top: 12px;">
          已有账号？<a href="#" @click.prevent="switchMode('login')">去登录</a>
        </p>
      </form>
    </div>
  </main>
</template>
