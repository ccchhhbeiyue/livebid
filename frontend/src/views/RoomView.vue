<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { roomsApi } from '../api/rooms'
import { goodsApi } from '../api/goods'
import { filesApi } from '../api/files'
import { ApiError } from '../api/http'
import { useAuthStore } from '../stores/auth'
import { useRoomSocket } from '../composables/useRoomSocket'
import { startWhip, type WhipSession } from '../utils/whip'
import { startWhep, type WhepSession } from '../utils/whep'
import type { AuctionGoods, LiveRoom, RankDiff, RankEntry, RoomEvent } from '../api/types'
import {
  formatCountdown,
  formatYuan,
  goodsStatusLabel,
  parseBackendTime,
  roomStatusLabel,
} from '../utils/format'

/**
 * 直播间页（1-8）。
 *
 * 【数据来源的两条通道，职责严格分开】
 * - REST 负责"进页面时的全量快照"：房间信息、拍品列表、排行榜 topN；
 * - WebSocket 负责"进来之后的增量"：出价（价格/次数/倒计时/名次区间）、落锤。
 * 两者不互相替代：WS 只带变化量，断线重连期间错过的帧不会补发，
 * 所以重连成功后的兜底永远是重新拉一次 REST（此时 WS 事件可能重复到达，
 * 但更新逻辑是幂等赋值，重复无害）。
 *
 * 【为什么落锤后要重新拉拍品列表而不是本地改状态】
 * 落锤牵扯的不只是拍品 status：房间 currentGoodsId 置空、下一个拍品是否
 * 自动开拍都属于房间侧状态，事件里并不携带。拉一次列表是唯一与后端
 * 真相对齐的方式，也省掉"本地规则与后端规则各写一份"的漂移成本。
 */

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const roomCode = computed(() => String(route.params.roomCode))

const room = ref<LiveRoom | null>(null)
const goodsList = ref<AuctionGoods[]>([])
const rank = ref<RankEntry[]>([])
const endTimeMillis = ref<number | null>(null)
/** 倒计时用的"现在"（3-1）：每 500ms 用校正后的服务端时钟刷新，不直接读本机 Date.now() */
const now = ref(Date.now())
/** 当前领先者 userId（2-1）：来自 /live 快照或 WS 出价事件；null = 首手窗口（无人出价） */
const leaderId = ref<number | null>(null)
/** 确认窗口（毫秒）：来自 /live 快照（随开拍热态播种），默认 5000 与 auction.rule 一致 */
const confirmMs = ref(5000)
const loading = ref(false)
const pageError = ref('')
const actionError = ref('')
const notice = ref('')
const bidding = ref(false)
const bidPriceText = ref('')
const banner = ref('')
const startFormOpen = ref(false)
/** 主图/视频上传中：对应槽位未落地时不允许提交挂品，避免挂出半成品拍品 */
const uploadingImage = ref(false)
const uploadingVideo = ref(false)

const goodsForm = reactive({
  goodsName: '',
  startPrice: '100',
  stepPrice: '10',
  /** 已上传主图的站内地址（/uploads/...），空串 = 不设主图 */
  goodsImg: '',
  /** 已上传视频的站内地址（/uploads/...），空串 = 不设视频 */
  goodsVideo: '',
})

/** 与后端分型上限一致（FileStorageService：图片 5MB / 视频 50MB）：前端先拦一道，省一次注定失败的请求 */
const MAX_IMAGE_BYTES = 5 * 1024 * 1024
const MAX_VIDEO_BYTES = 50 * 1024 * 1024
/**
 * 预检用的 MIME 白名单。只是省请求的 UX 预检 —— 浏览器给的 file.type 不可信，
 * 真正的类型判定在后端按魔数做。SVG 刻意不收：同源 SVG 可内嵌脚本（存储型 XSS）。
 */
const ACCEPTED_IMAGE_TYPES = ['image/jpeg', 'image/png', 'image/webp', 'image/gif']
const ACCEPTED_VIDEO_TYPES = ['video/mp4', 'video/webm']

/** 加载失败的媒体地址（图片/视频）：同地址不再渲染，避免裂图占版面 */
const brokenMedia = reactive(new Set<string>())

let clockTimer: number | null = null
let noticeTimer: number | null = null
let bannerTimer: number | null = null
/** 已经为哪个拍品拉过排行榜/初始化过出价框，避免列表刷新触发重复加载 */
let syncedGoodsId: number | null = null
/**
 * 幂等请求号（弱网重试的锚点）：
 * 一次"出价意图"固定一个 UUID；服务端按 (goodsId, requestId) 去重。
 * 只有拿到明确的业务应答（成功或业务拒绝）才换新号 —— 网络超时等
 * 不确定结果（code=-1）保留原号，用户再点一次就能命中幂等而不是重复出价。
 */
let pendingRequestId: string | null = null

const isLive = computed(() => room.value?.status === 1)
const currentGoods = computed(() => goodsList.value.find((g) => g.status === 1) ?? null)
const canManage = computed(
  () => Boolean(room.value) && (auth.isOperator || room.value!.anchorId === auth.userId),
)
const countdown = computed(() =>
  endTimeMillis.value === null ? '--:--' : formatCountdown(endTimeMillis.value - now.value),
)
const remainingMs = computed(() =>
  endTimeMillis.value === null ? null : endTimeMillis.value - now.value,
)
/** 首手窗口（2-1）：已开拍但尚无人出价，本窗口走完即流拍 */
const waitingFirstBid = computed(
  () => Boolean(currentGoods.value) && leaderId.value === null,
)
/**
 * 确认期（2-1）：有人领先且剩余时间已落进确认窗口（最后一手 + 静默期后）。
 * 不依赖新的 WS 事件 —— 由 endTimeMillis - confirmMs 本地推算，
 * 与后端 Lua 的到期时刻同一基准（每手重置为 now+静默+确认）。
 */
const inClosing = computed(
  () =>
    Boolean(currentGoods.value) &&
    leaderId.value !== null &&
    remainingMs.value !== null &&
    remainingMs.value <= confirmMs.value,
)
const closingSeconds = computed(() =>
  remainingMs.value === null ? 0 : Math.max(0, Math.ceil(remainingMs.value / 1000)),
)
const countdownLabel = computed(() =>
  inClosing.value ? '确认倒计时' : waitingFirstBid.value ? '首手倒计时' : '倒计时',
)
const leaderName = computed(() => {
  const id = leaderId.value
  if (id === null) return ''
  if (id === auth.userId) return auth.nickname || `用户 ${id}`
  return rank.value.find((e) => e.userId === id)?.nickname ?? `用户 ${id}`
})
const auctionOver = computed(
  () => Boolean(currentGoods.value) && endTimeMillis.value !== null && endTimeMillis.value - now.value <= 0,
)
const myRank = computed(() => rank.value.find((e) => e.userId === auth.userId) ?? null)
const minBid = computed(() =>
  currentGoods.value ? currentGoods.value.currentPrice + currentGoods.value.stepPrice : 0,
)

const { isConnected, calibrate, serverNow } = useRoomSocket(
  () => room.value?.roomId ?? null,
  handleEvent,
)

async function loadRoom() {
  pageError.value = ''
  loading.value = true
  try {
    room.value = await roomsApi.getByCode(roomCode.value)
    await loadGoods()
  } catch (e) {
    pageError.value = e instanceof ApiError ? e.message : '房间加载失败，请稍后重试'
  } finally {
    loading.value = false
  }
}

async function loadGoods() {
  if (!room.value) return
  const page = await goodsApi.pageByRoom({ roomId: room.value.roomId, pageSize: 50 })
  goodsList.value = page.list
  syncCurrentGoods()
}

/** 当前竞拍品变化时：重置领先者/倒计时、拉排行榜与热态快照、填出价框 */
function syncCurrentGoods() {
  const goods = currentGoods.value
  const id = goods?.goodsId ?? null
  if (id === syncedGoodsId) {
    // 同一件拍品：只重新对齐热态。不重置倒计时基准 —— 列表刷新（落锤后/拒绝后回拉）
    // 手里的 plannedEndTime 是开拍冷快照，会把 WS 实时值打回旧时刻。
    if (id !== null) void loadLive(id)
    return
  }
  syncedGoodsId = id
  leaderId.value = null
  syncCountdown(goods)
  if (id === null) return
  actionError.value = ''
  void loadRank(id)
  void loadLive(id)
  fillNextBid()
}

/**
 * 倒计时基准（2-1）：
 * - 切品瞬间以 plannedEndTime 兜底 —— 它就是开拍写入的首手窗口截止（开拍+30s），
 *   在 /live 快照回来之前是首手倒计时的正确基准；
 * - /live 快照（loadLive）与 WS 出价事件（handleEvent）会用热态 endMillis / endTimeMillis 覆盖它。
 */
function syncCountdown(goods: AuctionGoods | null) {
  endTimeMillis.value = goods ? parseBackendTime(goods.plannedEndTime) : null
}

/**
 * 对齐竞拍热态（2-1，GET /goods/{id}/live）。
 * 中途进房/刷新后，商品列表的冷快照看不到当前价、领先者与真实结束时刻；
 * 快照同时带回随热态播种的规则时长（confirmMillis），确认期推算靠它。
 */
async function loadLive(goodsId: number) {
  // 3-1 时钟对齐：记下发请求前的本机时刻，配合收到响应的时刻与快照里的
  // serverTimeMillis 做 RTT 中点估算（t0 发出 / t3 收到），校准本机时钟偏移
  const sentAt = Date.now()
  try {
    const live = await goodsApi.live(goodsId)
    // 先校准再判 running：running=false 的快照同样带服务端时刻，也是有效的校准锚点
    calibrate(live.serverTimeMillis, sentAt, Date.now())
    now.value = serverNow()
    confirmMs.value = live.confirmMillis
    const goods = currentGoods.value
    // 请求期间可能已换品/落锤：只接受仍对应当前竞拍品的快照
    if (!live.running || !goods || goods.goodsId !== goodsId) return
    if (live.currentPrice !== null) goods.currentPrice = live.currentPrice
    if (live.bidCount !== null) goods.bidCount = live.bidCount
    if (live.endTimeMillis !== null) endTimeMillis.value = live.endTimeMillis
    leaderId.value = live.topUserId
  } catch {
    // 热态快照是辅助对齐，拉取失败不打断竞拍主流程（倒计时退回首手窗口基准）
  }
}

async function loadRank(goodsId: number) {
  try {
    rank.value = await goodsApi.rank(goodsId)
  } catch {
    // 排行榜是辅助信息，拉取失败不打断竞拍主流程；下一次出价事件会再次对齐
  }
}

function handleEvent(event: RoomEvent) {
  if (event.type === 'connected') {
    // 建连确认帧（含在线数），没有业务字段；不排除它就会被下面当成落锤
    return
  }
  if (event.type === 'bid') {
    // 只处理当前竞拍品；刚被 show 出来但尚未同步的历史帧直接丢弃
    const goods = currentGoods.value
    if (!goods || event.goodsId !== goods.goodsId) return
    // 本地先应用，不等 REST 刷新：WS 广播到本端是最快的一致路径
    goods.currentPrice = event.currentPrice
    goods.bidCount = event.bidCount
    endTimeMillis.value = event.endTimeMillis
    leaderId.value = event.bidderId
    applyRankDiff(event.rankDiff)
    return
  }

  // settle：买受人（流拍为 0）与最终榜单都在这条事件里
  leaderId.value = null
  if (event.bidderId === 0) {
    banner.value = `「${goodsNameOf(event.goodsId)}」流拍`
  } else {
    const winner = event.rankDiff?.entries.find((e) => e.userId === event.bidderId)
    const who = winner?.nickname ?? `用户 ${event.bidderId}`
    banner.value = `「${goodsNameOf(event.goodsId)}」落锤：${who} 以 ${formatYuan(event.currentPrice)} 成交`
  }
  showBanner()
  // 落锤事件的 rankDiff 是最终榜单（从 1 到 N），全量覆盖
  rank.value = event.rankDiff?.entries ?? []
  void loadGoods()
}

function goodsNameOf(goodsId: number): string {
  return goodsList.value.find((g) => g.goodsId === goodsId)?.goodsName ?? `拍品 ${goodsId}`
}

/**
 * 名次区间替换：entries 的 rank 是全局名次（1 基），长度恒为 to-from+1。
 * 按 entry.rank 落位而不是按数组下标拼接，本地榜缺段（首帧丢失）时
 * 也不会把整段错位一名；落位产生的空洞在 filter 时剔除。
 */
function applyRankDiff(diff: RankDiff | null) {
  if (!diff) return
  const next: Array<RankEntry | undefined> = rank.value.slice(0, diff.from - 1)
  for (const entry of diff.entries) {
    if (entry.rank >= diff.from && entry.rank <= diff.to) {
      next[entry.rank - 1] = entry
    }
  }
  rank.value = next.filter((e): e is RankEntry => Boolean(e)).slice(0, 10)
}

function fillNextBid() {
  const goods = currentGoods.value
  bidPriceText.value = goods ? minBid.value.toFixed(2) : ''
}

async function submitBid() {
  const goods = currentGoods.value
  if (!goods) return
  if (!auth.isLoggedIn) {
    await router.push({ name: 'login', query: { redirect: route.fullPath } })
    return
  }
  actionError.value = ''
  const price = Number(bidPriceText.value)
  if (!Number.isFinite(price) || price <= 0) {
    actionError.value = '请输入有效的出价金额'
    return
  }
  if (price < minBid.value) {
    actionError.value = `出价须不低于当前价加一个加价幅度：${formatYuan(minBid.value)}`
    return
  }
  pendingRequestId ??= crypto.randomUUID()
  bidding.value = true
  try {
    const result = await goodsApi.bid(goods.goodsId, {
      bidPrice: price,
      requestId: pendingRequestId,
      clientTime: serverNow(),
    })
    pendingRequestId = null
    // 出价成功不等 WS：WS 断线时页面也必须立刻反映自己的成交结果
    goods.currentPrice = result.currentPrice
    goods.bidCount = result.bidCount
    const nextEnd = parseBackendTime(result.endTime)
    if (nextEnd !== null) endTimeMillis.value = nextEnd
    leaderId.value = auth.userId
    fillNextBid()
    flashNotice('出价成功')
  } catch (e) {
    if (e instanceof ApiError) {
      actionError.value = e.message
      // 业务拒绝说明本次意图已有定论，换新号码；网络异常(-1)保留，
      // 用户重试同一价格时命中服务端幂等而不是被当成两次出价
      if (e.code >= 0) pendingRequestId = null
      // 价格过低/已结束等拒绝后，本地快照大概率已落后，顺手对齐一次
      void loadGoods()
    } else {
      actionError.value = '出价失败，请稍后重试'
    }
  } finally {
    bidding.value = false
  }
}

/* ----------------------------------------------------------------------------
 * 直播推流（2-3）：主播端采集本地音视频，经 MediaMTX 的 WHIP 入口推成 WebRTC 流。
 *
 * 【开播顺序：先采集 → 再 start → 最后 WHIP】
 * - 采集（权限弹窗）放最前：用户拒绝授权/没有设备时房间保持未开播，
 *   不会出现“开了播却没有画面”的空直播；
 * - streamUrl 只有后端 start 时才分配，所以 WHIP 只能排在 start 之后；
 * - 房间状态机是 0→1→2 单向（2 是终态不可重开），WHIP 建连失败时不能
 *   用 stop 回滚，正确做法是保留“直播中”并在面板上点「开始推流」重试。
 * -------------------------------------------------------------------------- */
type PushStatus = 'idle' | 'connecting' | 'live' | 'error'
/** 推流通道状态：idle 未推流 / connecting 建连中 / live 推流中 / error 异常可重推 */
const pushStatus = ref<PushStatus>('idle')
/** 本地预览是否在播采集流（下播/采集失败时关掉，摄像头灯随之熄灭） */
const previewActive = ref(false)
/** 开播/下播/重推的在途锁：采集授权与 WHIP 建连都是异步的，防重复点击 */
const liveBusy = ref(false)
const localPreview = ref<HTMLVideoElement | null>(null)
let localStream: MediaStream | null = null
let whipSession: WhipSession | null = null

const pushStatusLabel = computed(() => {
  switch (pushStatus.value) {
    case 'live':
      return '推流中'
    case 'connecting':
      return '推流连接中…'
    case 'error':
      return '推流异常'
    default:
      return '未推流'
  }
})
const pushStatusBadgeClass = computed(() => {
  switch (pushStatus.value) {
    case 'live':
      return 'badge-ok'
    case 'connecting':
      return 'badge-warn'
    case 'error':
      return 'badge-live'
    default:
      return 'badge-dim'
  }
})

function pushErrorMessage(e: unknown): string {
  if (e instanceof DOMException) {
    if (e.name === 'NotAllowedError') return '摄像头/麦克风授权被拒绝，无法开播'
    if (e.name === 'NotFoundError') return '未检测到摄像头或麦克风，无法开播'
    if (e.name === 'NotReadableError') return '摄像头/麦克风被其他程序占用，无法开播'
  }
  return e instanceof Error ? e.message : '推流失败，请稍后重试'
}

/** 采集本地音视频；失败意味着不能开播，调用方不得碰房间状态 */
async function captureLocalMedia(): Promise<MediaStream> {
  if (!navigator.mediaDevices?.getUserMedia) {
    throw new Error('当前环境不支持摄像头采集（需 HTTPS 或 localhost）')
  }
  return navigator.mediaDevices.getUserMedia({ video: true, audio: true })
}

/** 把采集流挂到本地预览：muted 防回授啸叫，playsinline 防移动端强制全屏 */
async function showPreview(media: MediaStream) {
  localStream = media
  previewActive.value = true
  await nextTick()
  if (localPreview.value) {
    localPreview.value.srcObject = media
    void localPreview.value.play().catch(() => { /* 自动播放被拦不打断开播，画面仍在 */ })
  }
}

/** 释放本地采集：停止所有轨（摄像头灯灭）并清空预览 */
function releaseLocalMedia() {
  if (localStream) {
    for (const track of localStream.getTracks()) track.stop()
    localStream = null
  }
  if (localPreview.value) localPreview.value.srcObject = null
  previewActive.value = false
}

/** 关闭 WHIP 会话（幂等）：DELETE Location + 关 PeerConnection，不负责采集轨 */
async function closeWhip() {
  const session = whipSession
  whipSession = null
  if (session) {
    try {
      await session.stop()
    } catch {
      /* 已尽力释放 */
    }
  }
}

/** 建立 WHIP 推流（前提：localStream 已就绪、room.streamUrl 已分配） */
async function openWhip() {
  const url = room.value?.streamUrl
  if (!url) throw new Error('房间尚未分配流地址，无法推流')
  if (!localStream) throw new Error('本地采集未就绪')
  pushStatus.value = 'connecting'
  whipSession = await startWhip(url, localStream, {
    onStateChange: (state) => {
      if (state === 'connected') pushStatus.value = 'live'
      else if (state === 'failed') pushStatus.value = 'error'
    },
  })
}

/** 开播（主播）：采集 → 后端分配 streamUrl → WHIP 推流 */
async function goLive() {
  if (!room.value || liveBusy.value) return
  actionError.value = ''
  liveBusy.value = true
  let started = false
  try {
    await showPreview(await captureLocalMedia())
    await roomsApi.start(roomCode.value)
    started = true
    await loadRoom()
    await openWhip()
    flashNotice('已开播')
  } catch (e) {
    actionError.value = pushErrorMessage(e)
    if (started) {
      // 房间已进入直播中：保留采集和预览，主播可点「开始推流」重试
      await closeWhip()
      pushStatus.value = 'error'
    } else {
      releaseLocalMedia()
      pushStatus.value = 'idle'
    }
  } finally {
    liveBusy.value = false
  }
}

/** 直播中但推流未建立（开播后推流失败 / 刷新页面 / 断线）时一键重推 */
async function resumePush() {
  if (!room.value || liveBusy.value) return
  actionError.value = ''
  liveBusy.value = true
  try {
    // 先刷新房间详情：刷新页面后本地 room 快照可能已过期（如 streamUrl）
    await loadRoom()
    if (!localStream) await showPreview(await captureLocalMedia())
    await closeWhip()
    await openWhip()
  } catch (e) {
    actionError.value = pushErrorMessage(e)
    pushStatus.value = 'error'
  } finally {
    liveBusy.value = false
  }
}

/** 下播（主播）：先断推流熄灭摄像头，再调后端 stop 清空房间状态与 stream_url */
async function stopLive() {
  if (!room.value || liveBusy.value) return
  actionError.value = ''
  liveBusy.value = true
  try {
    await closeWhip()
    pushStatus.value = 'idle'
    releaseLocalMedia()
    await roomsApi.stop(roomCode.value)
    flashNotice('已下播')
  } catch (e) {
    actionError.value = e instanceof ApiError ? e.message : '下播失败，请稍后重试'
  } finally {
    await loadRoom()
    liveBusy.value = false
  }
}

/* ----------------------------------------------------------------------------
 * 观众端拉流（WHEP）：直播中且房间有流地址时，自动从 MediaMTX 拉流播放。
 * - 主播推流可能晚于开播（start 之后才 WHIP）：拉流 404 是正常现象，显示
 *   「等待主播推流」并每 5 秒自动重试，推流一上来画面即出；
 * - 观众端没有“房间状态”WS 事件：WHEP 断流（disconnected/failed）时刷新房间
 *   详情——已下播则收起直播区，仍直播中则停旧会话重拉（网络抖动自愈）；
 * - generation 号隔离异步竞态：下播/卸载后旧会话的回调一律丢弃。
 * -------------------------------------------------------------------------- */
type WatchStatus = 'idle' | 'connecting' | 'live' | 'error'
const watchStatus = ref<WatchStatus>('idle')
const liveVideo = ref<HTMLVideoElement | null>(null)
let whepSession: WhepSession | null = null
let whepRetryTimer: number | null = null
let whepGeneration = 0

const watchStatusLabel = computed(() => {
  switch (watchStatus.value) {
    case 'live':
      return '直播中'
    case 'connecting':
      return '拉流中…'
    case 'error':
      return '等待主播推流'
    default:
      return '未连接'
  }
})
const watchBadgeClass = computed(() => {
  switch (watchStatus.value) {
    case 'live':
      return 'badge-ok'
    case 'connecting':
      return 'badge-warn'
    default:
      return 'badge-dim'
  }
})

function clearWhepRetry() {
  if (whepRetryTimer !== null) {
    clearTimeout(whepRetryTimer)
    whepRetryTimer = null
  }
}

function scheduleWhepRetry() {
  if (whepRetryTimer !== null) return
  whepRetryTimer = window.setTimeout(() => {
    whepRetryTimer = null
    void ensureWatching()
  }, 5000)
}

/** 发起 WHEP 拉流（幂等：已有会话或正在连接/播放时直接返回） */
async function ensureWatching() {
  const url = room.value?.streamUrl
  if (room.value?.status !== 1 || !url) return
  if (whepSession || watchStatus.value === 'connecting' || watchStatus.value === 'live') return
  clearWhepRetry()
  const gen = ++whepGeneration
  watchStatus.value = 'connecting'
  try {
    const session = await startWhep(url, {
      onStream: (stream) => {
        if (gen !== whepGeneration) return
        if (liveVideo.value) {
          liveVideo.value.srcObject = stream
          void liveVideo.value.play().catch(() => { /* 自动播放受限时用户点控件播放 */ })
        }
      },
      onStateChange: (state) => {
        if (gen !== whepGeneration) return
        if (state === 'connected') {
          watchStatus.value = 'live'
        } else if (state === 'disconnected' || state === 'failed') {
          // 断流可能是主播下播，也可能是网络抖动：先问后端房间真实状态
          void loadRoom().then(() => {
            if (gen !== whepGeneration) return
            if (room.value?.status === 1 && room.value.streamUrl) {
              stopWatching()
              void ensureWatching()
            }
          })
        }
      },
    })
    if (gen !== whepGeneration) {
      await session.stop()
      return
    }
    whepSession = session
  } catch {
    if (gen !== whepGeneration) return
    watchStatus.value = 'error'
    scheduleWhepRetry()
  }
}

/** 停止拉流并清空播放器（幂等） */
function stopWatching() {
  whepGeneration++
  clearWhepRetry()
  const session = whepSession
  whepSession = null
  if (session) void session.stop().catch(() => { /* 已尽力释放 */ })
  if (liveVideo.value) liveVideo.value.srcObject = null
  watchStatus.value = 'idle'
}

// 房间状态/流地址变化：直播中且有流地址 → 拉起拉流；其他情况立即停
watch(
  () => [room.value?.status, room.value?.streamUrl] as const,
  ([status, url]) => {
    if (status === 1 && url) {
      if (whepSession || watchStatus.value === 'connecting' || watchStatus.value === 'live') return
      void ensureWatching()
    } else {
      stopWatching()
    }
  },
)

/** 未开播房间的详情轮询定时器（见下方 watch：房间状态没有 WS 推送） */
let roomPollTimer: number | null = null

function stopRoomPoll() {
  if (roomPollTimer !== null) {
    clearInterval(roomPollTimer)
    roomPollTimer = null
  }
}

// 未开播（status=0）的房间：观众提前进房等开播——房间状态没有 WS 推送，
// 每 3 秒轮询一次详情；一旦开播（status=1）停表并触发上方 WHEP 拉流。
// 已结束（status=2）是终态，不需要轮询。
watch(
  () => room.value?.status,
  (status) => {
    if (status === 0) {
      if (roomPollTimer === null) {
        roomPollTimer = window.setInterval(() => { void loadRoom() }, 3000)
      }
    } else {
      stopRoomPoll()
    }
  },
)

/**
 * 选图/选视频即上传（2-2）：选完立刻 POST /files/upload 拿 url 回填，不等表单提交。
 * 先传媒体再挂品：超限/格式错误当场反馈在表单里，用户不必填完所有字段、
 * 点提交才发现文件不行；挂品请求本身保持纯 JSON，URL 只是表单的一个字段。
 */
async function onPickImage(e: Event) {
  await pickMedia(e, 'image')
}

async function onPickVideo(e: Event) {
  await pickMedia(e, 'video')
}

async function pickMedia(e: Event, kind: 'image' | 'video') {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  // 拿到文件立刻清空 input：否则再次选择同一个文件不会触发 change
  input.value = ''
  if (!file) return
  actionError.value = ''
  const isImage = kind === 'image'
  const accepted = isImage ? ACCEPTED_IMAGE_TYPES : ACCEPTED_VIDEO_TYPES
  // file.type 为空时放行给后端按魔数判定（个别系统识别不出扩展名时给空串）
  if (file.type && !accepted.includes(file.type)) {
    actionError.value = isImage ? '仅支持 JPG / PNG / WEBP / GIF 图片' : '仅支持 MP4 / WebM 视频'
    return
  }
  const maxBytes = isImage ? MAX_IMAGE_BYTES : MAX_VIDEO_BYTES
  if (file.size > maxBytes) {
    actionError.value = isImage ? '图片不能超过 5MB，请压缩后重试' : '视频不能超过 50MB，请压缩后重试'
    return
  }
  const busy = isImage ? uploadingImage : uploadingVideo
  busy.value = true
  try {
    const result = await filesApi.upload(file)
    if (isImage) {
      goodsForm.goodsImg = result.url
    } else {
      goodsForm.goodsVideo = result.url
    }
  } catch (err) {
    actionError.value = err instanceof ApiError
      ? err.message
      : `${isImage ? '图片' : '视频'}上传失败，请稍后重试`
  } finally {
    busy.value = false
  }
}

/** 移除已选主图：只清表单引用，不删服务器文件（可能已被历史拍品引用，删除权不在前端） */
function clearGoodsImage() {
  goodsForm.goodsImg = ''
}

/** 移除已选视频，理由同 clearGoodsImage */
function clearGoodsVideo() {
  goodsForm.goodsVideo = ''
}

/** 标记裂图/坏视频地址，模板里据此不再渲染该媒体 */
function markMediaBroken(url: string | null) {
  if (url) brokenMedia.add(url)
}

async function createGoods() {
  if (!room.value) return
  actionError.value = ''
  if (uploadingImage.value || uploadingVideo.value) {
    actionError.value = '媒体还在上传中，请稍候'
    return
  }
  const startPrice = Number(goodsForm.startPrice)
  const stepPrice = Number(goodsForm.stepPrice)
  if (!goodsForm.goodsName.trim()) {
    actionError.value = '请填写拍品名称'
    return
  }
  if (!(startPrice > 0) || !(stepPrice > 0)) {
    actionError.value = '起拍价/加价幅度须大于 0'
    return
  }
  try {
    await goodsApi.add({
      roomId: room.value.roomId,
      goodsName: goodsForm.goodsName.trim(),
      // 空串不发：undefined 在 JSON 序列化时被省略，后端按"无主图/无视频"处理
      goodsImg: goodsForm.goodsImg || undefined,
      goodsVideo: goodsForm.goodsVideo || undefined,
      startPrice,
      stepPrice,
    })
    goodsForm.goodsName = ''
    goodsForm.goodsImg = ''
    goodsForm.goodsVideo = ''
    startFormOpen.value = false
    flashNotice('拍品已挂上')
    await loadGoods()
  } catch (e) {
    actionError.value = e instanceof ApiError ? e.message : '挂拍品失败，请稍后重试'
  }
}

async function startGoods(goods: AuctionGoods) {
  actionError.value = ''
  try {
    await goodsApi.start(goods.goodsId)
    flashNotice(`「${goods.goodsName}」已开拍`)
    await loadGoods()
  } catch (e) {
    actionError.value = e instanceof ApiError ? e.message : '开拍失败，请稍后重试'
  }
}

function flashNotice(text: string) {
  notice.value = text
  if (noticeTimer !== null) clearTimeout(noticeTimer)
  noticeTimer = window.setTimeout(() => {
    notice.value = ''
    noticeTimer = null
  }, 3000)
}

function showBanner() {
  if (bannerTimer !== null) clearTimeout(bannerTimer)
  bannerTimer = window.setTimeout(() => {
    banner.value = ''
    bannerTimer = null
  }, 12000)
}

onMounted(() => {
  clockTimer = window.setInterval(() => {
    // 3-1：倒计时以校正后的服务端时钟为基准，观众本机时钟偏差不影响剩余时间
    now.value = serverNow()
  }, 500)
  void loadRoom()
})

onBeforeUnmount(() => {
  if (clockTimer !== null) clearInterval(clockTimer)
  if (noticeTimer !== null) clearTimeout(noticeTimer)
  if (bannerTimer !== null) clearTimeout(bannerTimer)
  // 离开页面/切房间：关推流会话并熄灭摄像头（DELETE 尽力发出，不阻塞卸载）
  void closeWhip()
  releaseLocalMedia()
  // 观众端拉流同样要释放会话（DELETE Location + 清播放器）
  stopWatching()
  stopRoomPoll()
})
</script>

<template>
  <main class="page">
    <div class="spread" style="margin-bottom: 16px;">
      <div class="row">
        <router-link to="/rooms" class="muted">← 房间广场</router-link>
        <h2 v-if="room" style="margin: 0;">{{ room.roomTitle }}</h2>
      </div>
      <div class="row" v-if="room">
        <span class="badge" :class="isLive ? 'badge-live' : 'badge-dim'">{{ roomStatusLabel(room.status) }}</span>
        <span class="ws-dot" :class="{ on: isConnected }" :title="isConnected ? '实时连接正常' : '实时连接断开，自动重连中'"></span>
      </div>
    </div>

    <div v-if="pageError" class="alert">{{ pageError }}</div>
    <div v-else-if="loading && !room" class="empty">加载中…</div>

    <template v-if="room">
      <div v-if="banner" class="banner-settle">{{ banner }}</div>
      <div v-if="actionError" class="alert">{{ actionError }}</div>
      <div v-if="notice" class="alert alert-ok">{{ notice }}</div>

      <!-- 2-3 直播画面（WHEP 拉流）：直播中且平台已分配流地址时出现 -->
      <section v-if="isLive && room.streamUrl" class="panel live-panel">
        <div class="spread" style="margin-bottom: 10px;">
          <h3 style="margin: 0;">直播画面</h3>
          <span class="badge" :class="watchBadgeClass">{{ watchStatusLabel }}</span>
        </div>
        <video ref="liveVideo" class="live-video" controls autoplay playsinline></video>
        <p v-if="watchStatus === 'error'" class="muted" style="margin: 8px 0 0;">
          暂未收到主播的直播画面，正在自动重试…
        </p>
      </section>

      <div class="room-grid">
        <!-- 竞拍台 -->
        <section class="panel">
          <template v-if="currentGoods">
            <div class="spread">
              <h3 style="margin: 0;">{{ currentGoods.goodsName }}</h3>
              <span class="badge badge-live">竞拍中</span>
            </div>
            <img v-if="currentGoods.goodsImg && !brokenMedia.has(currentGoods.goodsImg)"
                 :src="currentGoods.goodsImg" :alt="currentGoods.goodsName"
                 class="goods-hero" @error="markMediaBroken(currentGoods.goodsImg)" />
            <video v-if="currentGoods.goodsVideo && !brokenMedia.has(currentGoods.goodsVideo)"
                   :src="currentGoods.goodsVideo" class="goods-video"
                   controls muted playsinline preload="metadata"
                   @error="markMediaBroken(currentGoods.goodsVideo)"></video>
            <p v-if="currentGoods.detail" class="muted" style="margin: 8px 0 0;">{{ currentGoods.detail }}</p>

            <div class="price-hero mono">{{ formatYuan(currentGoods.currentPrice) }}</div>
            <div class="row" style="justify-content: center; gap: 24px;">
              <div class="stat">
                <span class="stat-label">{{ countdownLabel }}</span>
                <span class="stat-value mono countdown"
                      :class="{ urgent: inClosing || (endTimeMillis ?? Infinity) - now < 10000 }">
                  {{ auctionOver ? '等待落锤…' : countdown }}
                </span>
              </div>
              <div class="stat">
                <span class="stat-label">出价次数</span>
                <span class="stat-value mono">{{ currentGoods.bidCount }}</span>
              </div>
              <div class="stat">
                <span class="stat-label">我的排名</span>
                <span class="stat-value mono">{{ myRank ? `第 ${myRank.rank} 名` : '—' }}</span>
              </div>
            </div>

            <!-- 2-1 确认期提示：最后一手 + 静默期满仍无人加价，倒数确认窗口后成交 -->
            <div v-if="inClosing && !auctionOver" class="closing-banner">
              <span class="mono closing-count">{{ closingSeconds }}</span> 秒后商品将被
              <strong>{{ leaderName }}</strong> 获取
            </div>
            <p v-else-if="waitingFirstBid && !auctionOver" class="muted" style="text-align: center; margin: 10px 0 0;">
              尚无人出价，首手倒计时结束将流拍
            </p>

            <div class="bid-box">
              <div class="field" style="flex: 1; margin: 0;">
                <label :for="`bid-${currentGoods.goodsId}`">
                  出价金额（元）· 最低 {{ formatYuan(minBid) }}
                </label>
                <input :id="`bid-${currentGoods.goodsId}`" v-model.trim="bidPriceText" class="input mono"
                       type="number" min="0" step="0.01" @keyup.enter="submitBid" />
              </div>
              <button class="btn btn-sm" @click="fillNextBid" :disabled="bidding">最低合法价</button>
              <button class="btn btn-primary" @click="submitBid" :disabled="bidding || !isLive">
                {{ bidding ? '出价中…' : '出价' }}
              </button>
            </div>
            <p v-if="!isLive" class="muted" style="margin: 10px 0 0;">直播尚未开始，暂不能出价。</p>
          </template>

          <div v-else class="empty" style="border: none;">
            {{ isLive ? '暂无进行中的竞拍，等待主播开拍' : '直播未开始，先去房间广场逛逛吧' }}
          </div>
        </section>

        <!-- 排行榜 -->
        <section class="panel">
          <h3>竞拍榜 TOP 10</h3>
          <div v-if="rank.length === 0" class="muted">虚位以待，第一手加价从你开始</div>
          <ol v-else class="rank-list">
            <li v-for="entry in rank" :key="entry.userId" class="rank-row"
                :class="{ me: entry.userId === auth.userId }">
              <span class="rank-no" :class="`rank-${entry.rank}`">{{ entry.rank }}</span>
              <span class="rank-name">{{ entry.nickname }}</span>
              <span class="mono">{{ formatYuan(entry.bidPrice) }}</span>
            </li>
          </ol>
        </section>
      </div>

      <!-- 主播面板 -->
      <section v-if="canManage" class="panel" style="margin-top: 16px;">
        <div class="spread">
          <h3 style="margin: 0;">主播面板</h3>
          <div class="row">
            <button class="btn btn-sm" @click="startFormOpen = !startFormOpen">
              {{ startFormOpen ? '收起挂拍品' : '挂拍品' }}
            </button>
            <button class="btn btn-sm" :class="isLive ? 'btn-danger' : 'btn-primary'" :disabled="liveBusy"
                    @click="isLive ? stopLive() : goLive()">
              {{ isLive ? (liveBusy ? '下播中…' : '下播') : (liveBusy ? '开播中…' : '开播') }}
            </button>
          </div>
        </div>

        <!-- 2-3 直播推流：主播本地采集预览 + 推流通道状态（仅主播自己可见） -->
        <div v-if="isLive || previewActive" class="live-stage">
          <video ref="localPreview" class="live-preview" muted autoplay playsinline v-show="previewActive"></video>
          <div class="live-meta">
            <span class="badge" :class="pushStatusBadgeClass">{{ pushStatusLabel }}</span>
            <span class="muted">本地预览（仅主播可见）</span>
            <button v-if="isLive && pushStatus !== 'live' && pushStatus !== 'connecting'"
                    class="btn btn-sm btn-primary" :disabled="liveBusy" @click="resumePush">
              开始推流
            </button>
          </div>
        </div>

        <form v-if="startFormOpen" class="goods-form" @submit.prevent="createGoods">
          <div class="field field-wide">
            <label for="goods-img">拍品主图（可选 · JPG / PNG / WEBP / GIF · ≤ 5MB）</label>
            <div class="media-picker">
              <img v-if="goodsForm.goodsImg" :src="goodsForm.goodsImg" alt="拍品主图预览" class="image-preview" />
              <div class="media-picker-actions">
                <input id="goods-img" type="file" accept="image/jpeg,image/png,image/webp,image/gif"
                       :disabled="uploadingImage" @change="onPickImage" />
                <span v-if="uploadingImage" class="muted">上传中…</span>
                <button v-if="goodsForm.goodsImg && !uploadingImage" type="button" class="btn btn-sm" @click="clearGoodsImage">
                  移除
                </button>
              </div>
            </div>
          </div>
          <div class="field field-wide">
            <label for="goods-video">拍品视频（可选 · MP4 / WebM · ≤ 50MB）</label>
            <div class="media-picker">
              <video v-if="goodsForm.goodsVideo" :src="goodsForm.goodsVideo" class="video-preview"
                     controls muted playsinline preload="metadata"></video>
              <div class="media-picker-actions">
                <input id="goods-video" type="file" accept="video/mp4,video/webm"
                       :disabled="uploadingVideo" @change="onPickVideo" />
                <span v-if="uploadingVideo" class="muted">上传中…</span>
                <button v-if="goodsForm.goodsVideo && !uploadingVideo" type="button" class="btn btn-sm" @click="clearGoodsVideo">
                  移除
                </button>
              </div>
            </div>
          </div>
          <div class="field">
            <label for="goods-name">拍品名称</label>
            <input id="goods-name" v-model.trim="goodsForm.goodsName" class="input" placeholder="如：清代青花瓷瓶" />
          </div>
          <div class="field">
            <label for="goods-start-price">起拍价（元）</label>
            <input id="goods-start-price" v-model.trim="goodsForm.startPrice" class="input mono" type="number" min="0.01" step="0.01" />
          </div>
          <div class="field">
            <label for="goods-step-price">加价幅度（元）</label>
            <input id="goods-step-price" v-model.trim="goodsForm.stepPrice" class="input mono" type="number" min="0.01" step="0.01" />
          </div>
          <button class="btn btn-primary" type="submit">确认挂上</button>
        </form>

        <h4 style="margin-top: 18px;">本房间拍品</h4>
        <div v-if="goodsList.length === 0" class="muted">还没有拍品</div>
        <div v-for="goods in goodsList" :key="goods.goodsId" class="list-item" style="margin-top: 10px;">
          <div class="goods-row">
            <img v-if="goods.goodsImg && !brokenMedia.has(goods.goodsImg)"
                 :src="goods.goodsImg" :alt="goods.goodsName"
                 class="goods-thumb" @error="markMediaBroken(goods.goodsImg)" />
            <div class="row">
              <span>{{ goods.goodsName }}</span>
              <span v-if="goods.goodsVideo" class="badge badge-dim">视频</span>
              <span class="badge" :class="goods.status === 1 ? 'badge-live' : goods.status === 3 ? 'badge-ok' : 'badge-dim'">
                {{ goodsStatusLabel(goods.status) }}
              </span>
            </div>
          </div>
          <div class="row">
            <span class="muted mono">起拍 {{ formatYuan(goods.startPrice) }} / 当前 {{ formatYuan(goods.currentPrice) }}</span>
            <button v-if="goods.status === 0" class="btn btn-sm btn-primary"
                    :disabled="!isLive" @click="startGoods(goods)">
              开拍
            </button>
          </div>
        </div>
      </section>
    </template>
  </main>
</template>

<style scoped>
.room-grid {
  display: grid;
  grid-template-columns: 1.4fr 1fr;
  gap: 16px;
  align-items: start;
}
@media (max-width: 900px) {
  .room-grid { grid-template-columns: 1fr; }
}

.ws-dot {
  width: 9px; height: 9px; border-radius: 50%;
  background: var(--text-dim);
  display: inline-block;
}
.ws-dot.on { background: var(--green); box-shadow: 0 0 6px var(--green); }

.banner-settle {
  padding: 12px 16px;
  border-radius: var(--radius);
  border: 1px solid rgba(255, 138, 92, .55);
  background: linear-gradient(90deg, rgba(255, 90, 46, .18), rgba(255, 90, 46, .04));
  color: var(--accent-2);
  font-weight: 600;
  margin-bottom: 14px;
}

.price-hero {
  font-size: 46px;
  font-weight: 800;
  color: var(--accent);
  text-align: center;
  margin: 14px 0 6px;
  letter-spacing: .5px;
}

.stat { display: flex; flex-direction: column; align-items: center; gap: 2px; }
.stat-label { font-size: 12px; color: var(--text-dim); }
.stat-value { font-size: 17px; font-weight: 600; }
.countdown.urgent { color: var(--red); }

.closing-banner {
  margin: 14px 0 0;
  padding: 10px 14px;
  border-radius: var(--radius);
  border: 1px solid rgba(255, 74, 74, .55);
  background: linear-gradient(90deg, rgba(255, 60, 60, .18), rgba(255, 60, 60, .04));
  color: var(--red);
  font-weight: 600;
  text-align: center;
}
.closing-count { font-size: 22px; font-weight: 800; margin-right: 2px; }

.bid-box {
  display: flex; align-items: flex-end; gap: 10px;
  margin-top: 18px;
  padding-top: 16px;
  border-top: 1px solid var(--border);
}

.rank-list { list-style: none; margin: 0; padding: 0; }
.rank-row {
  display: flex; align-items: center; gap: 12px;
  padding: 8px 10px;
  border-radius: 8px;
}
.rank-row + .rank-row { margin-top: 2px; }
.rank-row.me { background: rgba(255, 90, 46, .1); border: 1px solid rgba(255, 90, 46, .35); }
.rank-no {
  width: 22px; height: 22px; border-radius: 50%;
  display: inline-flex; align-items: center; justify-content: center;
  font-size: 12px; font-weight: 700;
  background: var(--panel-2);
  color: var(--text-dim);
  flex-shrink: 0;
}
.rank-no.rank-1 { background: #b8860b; color: #fff; }
.rank-no.rank-2 { background: #8a8f98; color: #fff; }
.rank-no.rank-3 { background: #8b5a2b; color: #fff; }
.rank-name { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.goods-form {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 0 14px;
  margin-top: 14px;
  align-items: end;
}
.goods-form .btn { margin-bottom: 14px; }

/* 2-3 直播推流：主播本地采集预览 + 推流状态条 */
.live-stage { margin-top: 14px; }
.live-preview {
  display: block;
  width: 100%;
  max-height: 320px;
  object-fit: contain;
  border-radius: var(--radius);
  border: 1px solid var(--border);
  background: #000;
}
.live-meta { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 8px; }

/* 2-3 观众端直播画面（WHEP 拉流） */
.live-panel { margin-bottom: 16px; }
.live-video {
  display: block;
  width: 100%;
  max-height: 420px;
  border-radius: var(--radius);
  border: 1px solid var(--border);
  background: #000;
}

/* 2-2 媒体上传：主图 / 视频 / 预览缩略图 / 列表缩略图 */
.field-wide { grid-column: 1 / -1; }
.goods-hero {
  display: block;
  width: 100%;
  max-height: 260px;
  object-fit: contain;
  border-radius: var(--radius);
  border: 1px solid var(--border);
  background: var(--bg);
  margin-top: 12px;
}
.goods-video {
  display: block;
  width: 100%;
  max-height: 260px;
  border-radius: var(--radius);
  border: 1px solid var(--border);
  background: #000;
  margin-top: 12px;
}
.media-picker { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.image-preview {
  width: 64px; height: 64px;
  object-fit: cover;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg);
  flex-shrink: 0;
}
.video-preview {
  width: 128px; height: 72px;
  object-fit: cover;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: #000;
  flex-shrink: 0;
}
.media-picker-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.media-picker-actions input[type='file'] { font-size: 13px; color: var(--text-dim); max-width: 100%; }
.goods-form .media-picker .btn { margin-bottom: 0; }
.goods-row { display: flex; align-items: center; gap: 10px; min-width: 0; }
.goods-thumb {
  width: 44px; height: 44px;
  object-fit: cover;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg);
  flex-shrink: 0;
}
</style>
