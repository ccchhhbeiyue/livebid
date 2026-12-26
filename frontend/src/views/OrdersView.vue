<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ordersApi } from '../api/orders'
import { ApiError } from '../api/http'
import { useAuthStore } from '../stores/auth'
import type { AuctionOrder } from '../api/types'
import { formatYuan, orderStatusClass, orderStatusLabel } from '../utils/format'

/**
 * 我的订单页（1-8）。
 *
 * 【两个视角同构，靠 role 参数切换】
 * role=buyer 是"我拍到的"，role=seller 是"我卖出的"；后端按 token 里的
 * userId 过滤，前端不传 userId —— 越权由后端天然阻断，这里只是展示分支。
 * seller 视角只对商家/运营开放（观众没有卖出单），观众看不到该 tab。
 *
 * 【支付/取消用接口返回值原地替换行】
 * 两个接口都返回流转后的完整订单，这是服务端 CAS 之后回查的真身：
 * 直接用响应替换本地行，省一次列表刷新，也避免"刷新期间行闪烁"。
 * 并发下本地快照可能落后（例如超时关单扫描先赢了），此时接口回 409，
 * 捕获后整体重拉一次列表把真相带回来。
 */

const auth = useAuthStore()

const view = ref<'buyer' | 'seller'>('buyer')
const statusFilter = ref<number | undefined>(undefined)
const pageNum = ref(1)
const pageSize = 10

const list = ref<AuctionOrder[]>([])
const total = ref(0)
const pages = ref(0)
const loading = ref(false)
const error = ref('')
/** 正在支付/取消的订单号（字符串），只锁当前行的按钮 */
const actingId = ref<string | null>(null)

const statusOptions = [
  { value: undefined, label: '全部状态' },
  { value: 0, label: '待支付' },
  { value: 1, label: '已支付' },
  { value: 4, label: '买家取消' },
  { value: 5, label: '超时关闭' },
] as const

const canSeeSeller = computed(() => auth.isMerchant)

async function load() {
  error.value = ''
  loading.value = true
  try {
    const page = await ordersApi.pageMine({
      role: view.value,
      status: statusFilter.value,
      pageNum: pageNum.value,
      pageSize,
    })
    list.value = page.list
    total.value = page.total
    pages.value = page.pages
    // 当前页被翻空（如最后一页的两单刚被取消筛掉）→ 自动退一页，不把用户留在空页
    if (list.value.length === 0 && pageNum.value > 1) {
      pageNum.value -= 1
      await load()
    }
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '订单加载失败，请稍后重试'
  } finally {
    loading.value = false
  }
}

function switchView(next: 'buyer' | 'seller') {
  if (view.value === next) return
  view.value = next
  pageNum.value = 1
  void load()
}

watch(statusFilter, () => {
  pageNum.value = 1
  void load()
})

function replaceRow(updated: AuctionOrder) {
  const index = list.value.findIndex((o) => o.orderId === updated.orderId)
  if (index >= 0) {
    list.value[index] = updated
  }
}

async function pay(order: AuctionOrder) {
  actingId.value = order.orderId
  error.value = ''
  try {
    replaceRow(await ordersApi.pay(order.orderId))
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '支付失败，请稍后重试'
    // 失败的常见原因是本地状态已落后（被超时关单等），重拉对齐真相
    void load()
  } finally {
    actingId.value = null
  }
}

async function cancel(order: AuctionOrder) {
  if (!window.confirm(`确定取消订单（${order.goodsName}）吗？取消后不可恢复。`)) return
  actingId.value = order.orderId
  error.value = ''
  try {
    replaceRow(await ordersApi.cancel(order.orderId))
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '取消失败，请稍后重试'
    void load()
  } finally {
    actingId.value = null
  }
}

function goPage(next: number) {
  if (next < 1 || next > pages.value) return
  pageNum.value = next
  void load()
}

/** "2026-12-13 10:20:30.123" → "12-13 10:20:30"，列表里页宽有限，日期秒够了 */
function shortTime(value: string | null): string {
  return value ? value.slice(5, 19) : '—'
}

onMounted(() => {
  void load()
})
</script>

<template>
  <main class="page">
    <div class="spread" style="margin-bottom: 16px;">
      <h2 style="margin: 0;">我的订单</h2>
      <div class="tabs">
        <button class="tab" :class="{ active: view === 'buyer' }" @click="switchView('buyer')">
          我拍到的
        </button>
        <button v-if="canSeeSeller" class="tab" :class="{ active: view === 'seller' }"
                @click="switchView('seller')">
          我卖出的
        </button>
      </div>
    </div>

    <div class="row" style="margin-bottom: 14px;">
      <select class="select" style="max-width: 180px;" v-model="statusFilter">
        <option v-for="opt in statusOptions" :key="String(opt.value)" :value="opt.value">
          {{ opt.label }}
        </option>
      </select>
      <span class="muted">共 {{ total }} 单</span>
    </div>

    <div v-if="error" class="alert">{{ error }}</div>

    <div v-if="loading && list.length === 0" class="empty">加载中…</div>
    <div v-else-if="list.length === 0" class="empty">
      {{ view === 'buyer' ? '还没有拍到的订单，去直播间试试手气' : '还没有卖出记录' }}
    </div>

    <div v-for="order in list" :key="order.orderId" class="panel order-card">
      <div class="spread">
        <div class="row">
          <strong>{{ order.goodsName }}</strong>
          <span :class="orderStatusClass(order.status)">{{ orderStatusLabel(order.status) }}</span>
          <span v-if="order.closeReason" class="muted">（{{ order.closeReason }}）</span>
        </div>
        <span class="deal mono">{{ formatYuan(order.dealPrice) }}</span>
      </div>

      <div class="order-meta muted">
        <span>成交 {{ shortTime(order.settleTime) }}</span>
        <span v-if="order.status === 0" class="pay-hint">
          支付截止 {{ shortTime(order.payExpireTime) }}
        </span>
        <span v-if="order.paidTime">支付 {{ shortTime(order.paidTime) }}</span>
        <span class="mono order-id">#{{ order.orderId }}</span>
      </div>

      <div v-if="view === 'buyer' && order.status === 0" class="row" style="margin-top: 12px;">
        <button class="btn btn-primary btn-sm" :disabled="actingId === order.orderId" @click="pay(order)">
          {{ actingId === order.orderId ? '处理中…' : '立即支付' }}
        </button>
        <button class="btn btn-danger btn-sm" :disabled="actingId === order.orderId" @click="cancel(order)">
          取消订单
        </button>
        <span class="muted" style="font-size: 12px;">超时未支付将自动关闭</span>
      </div>
    </div>

    <div v-if="pages > 1" class="row" style="justify-content: center; margin-top: 20px;">
      <button class="btn btn-sm" :disabled="pageNum <= 1" @click="goPage(pageNum - 1)">上一页</button>
      <span class="muted mono">{{ pageNum }} / {{ pages }}</span>
      <button class="btn btn-sm" :disabled="pageNum >= pages" @click="goPage(pageNum + 1)">下一页</button>
    </div>
  </main>
</template>

<style scoped>
.tabs {
  display: inline-flex;
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: hidden;
}
.tab {
  padding: 6px 16px;
  border: none;
  background: transparent;
  color: var(--text-dim);
  font-size: 14px;
  cursor: pointer;
}
.tab.active { background: var(--accent); color: #fff; font-weight: 600; }

.order-card + .order-card { margin-top: 12px; }
.deal { font-size: 20px; font-weight: 700; color: var(--accent); }
.order-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 18px;
  font-size: 12px;
  margin-top: 8px;
}
.pay-hint { color: var(--yellow); }
.order-id { margin-left: auto; opacity: .6; }
</style>
