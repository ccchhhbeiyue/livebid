<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ApiError } from '../api/http'
import { roomsApi } from '../api/rooms'
import type { LiveRoom } from '../api/types'
import { useAuthStore } from '../stores/auth'
import { roomStatusLabel } from '../utils/format'

const router = useRouter()
const auth = useAuthStore()

const rooms = ref<LiveRoom[]>([])
const loading = ref(false)
const error = ref('')
const notice = ref('')
/** undefined = 全部；1 = 只看直播中（广场默认口径） */
const filter = ref<number | undefined>(1)
const pageNum = ref(1)
const pages = ref(0)

const createForm = reactive({ roomTitle: '' })
const creating = ref(false)

async function load() {
  loading.value = true
  error.value = ''
  try {
    const page = await roomsApi.page({ status: filter.value, pageNum: pageNum.value, pageSize: 12 })
    rooms.value = page.list
    pages.value = page.pages
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '加载房间失败'
  } finally {
    loading.value = false
  }
}

function setFilter(value: number | undefined) {
  filter.value = value
  pageNum.value = 1
  void load()
}

/** 创建房间是商家/运营的写操作 —— 角色判断只是体验优化，真正的授权在服务端 */
async function createRoom() {
  if (!createForm.roomTitle.trim()) {
    error.value = '请输入房间标题'
    return
  }
  creating.value = true
  error.value = ''
  notice.value = ''
  try {
    const roomCode = await roomsApi.create({ roomTitle: createForm.roomTitle.trim() })
    createForm.roomTitle = ''
    notice.value = `直播间已创建，房间号 ${roomCode}，点击卡片进入开播`
    pageNum.value = 1
    await load()
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '创建房间失败'
  } finally {
    creating.value = false
  }
}

function goPage(page: number) {
  pageNum.value = page
  void load()
}

function enter(room: LiveRoom) {
  router.push({ name: 'room', params: { roomCode: room.roomCode } })
}

onMounted(load)
</script>

<template>
  <main class="page">
    <div class="spread" style="margin-bottom: 18px;">
      <h2 style="margin: 0;">房间广场</h2>
      <div class="row">
        <button class="btn btn-sm" :class="{ 'btn-primary': filter === 1 }" @click="setFilter(1)">直播中</button>
        <button class="btn btn-sm" :class="{ 'btn-primary': filter === undefined }" @click="setFilter(undefined)">全部</button>
      </div>
    </div>

    <div v-if="error" class="alert">{{ error }}</div>
    <div v-if="notice" class="alert alert-ok">{{ notice }}</div>

    <section v-if="auth.isMerchant" class="panel" style="margin-bottom: 18px;">
      <div class="row">
        <input v-model.trim="createForm.roomTitle" class="input" style="max-width: 360px;"
               placeholder="新直播间标题" @keyup.enter="createRoom" />
        <button class="btn btn-primary" :disabled="creating" @click="createRoom">
          {{ creating ? '创建中…' : '创建直播间' }}
        </button>
      </div>
    </section>

    <div v-if="loading && rooms.length === 0" class="empty">加载中…</div>
    <div v-else-if="rooms.length === 0" class="empty">当前没有{{ filter === 1 ? '直播中的' : '' }}房间</div>
    <div v-else class="grid" style="grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));">
      <article v-for="room in rooms" :key="room.roomId" class="panel" style="cursor: pointer;" @click="enter(room)">
        <div class="spread">
          <h3 style="margin: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;">{{ room.roomTitle }}</h3>
          <span :class="room.status === 1 ? 'badge badge-live' : 'badge'">{{ roomStatusLabel(room.status) }}</span>
        </div>
        <p class="muted" style="margin: 10px 0 0;">
          房间号 {{ room.roomCode }} · 在线 {{ room.onlineCount }} 人
        </p>
      </article>
    </div>

    <div v-if="pages > 1" class="row" style="justify-content: center; margin-top: 20px;">
      <button class="btn btn-sm" :disabled="pageNum <= 1" @click="goPage(pageNum - 1)">上一页</button>
      <span class="muted">{{ pageNum }} / {{ pages }}</span>
      <button class="btn btn-sm" :disabled="pageNum >= pages" @click="goPage(pageNum + 1)">下一页</button>
    </div>
  </main>
</template>
