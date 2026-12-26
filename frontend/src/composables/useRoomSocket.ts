import { onBeforeUnmount, ref, watch } from 'vue'
import type { ConnectedEvent, PongEvent, RoomEvent } from '../api/types'

/**
 * 房间级 WebSocket 封装（1-8），对应后端 `/ws/rooms/{roomId}`。
 *
 * 【为什么不引 socket.io / stomp.js】
 * 后端是原生 WS + 单向 JSON 推送（见 WebSocketConfig 的决策注释），
 * 协议面就这么大；引库等于把客户端绑死到它的握手与帧格式上，收益为零。
 *
 * 【四个行为设计】
 * 1. 断线自动重连：2 秒起步、乘 1.5 退避、封顶 10 秒 —— 直播场景断流几十秒
 *    用户还能接受，永久断开的体验最差；后端重启是这个策略最常见的受益场景。
 * 2. 房间切换：watch 到 roomId 变化时先关旧连接再开新连接，
 *    避免"进 B 房间还收着 A 房间事件"的串台。
 * 3. 组件卸载即断开：连接按"当前页面"存续，不留孤儿连接
 *    （后端的会话注册表就是按连接清退的，前端泄漏会拖延它的清理）。
 * 4. 时钟对齐（3-1）：服务端在 connected 帧与 ping→pong 回包里带服务端时刻，
 *    本模块据此估算 `clockOffset = 服务端时钟 - 本机时钟` 并暴露 `serverNow()`。
 *    页面倒计时的"现在"一律用它 —— 观众本机时钟快/慢几分钟都不会把倒计时算歪。
 *
 * 路径用相对主机的 ws(s)://，经 Vite proxy（生产经网关）转发到 8080 ——
 * 前端代码不感知后端端口。
 */

/** 心跳间隔：15s 远小于常见网关的 60s 空闲断连阈值，也给时钟校准提供周期重锚点 */
const HEARTBEAT_INTERVAL_MS = 15000

export function useRoomSocket(roomId: () => number | null, onEvent: (event: RoomEvent) => void) {
  const isConnected = ref(false)
  /** 服务端时钟 - 本机时钟（毫秒，3-1）：serverNow() = Date.now() + clockOffset */
  const clockOffset = ref(0)

  let ws: WebSocket | null = null
  let retryTimer: number | null = null
  let retryDelay = 2000
  let heartbeatTimer: number | null = null
  /** 已发出、尚未收到 pong 的 ping 的本机发起时刻（clientTs 缺省时的兜底） */
  let pendingPingSentAt: number | null = null
  /** 主动断开（切换房间/组件卸载）时不应触发重连 */
  let closedByUs = true

  /**
   * 用一对"服务端时刻 vs 本机时刻"校准时钟偏移。
   * - 带 clientSentAt/clientReceivedAt（pong 或 REST 快照有请求锚点）时走 NTP-lite 中点估算：
   *   offset = serverTime - (t0 + t3) / 2，把往返网络延迟的影响对消掉；
   * - 都不传（如 connected 帧无发起锚点）时退化为 offset = serverTime - 收到时刻，
   *   误差等于帧的单程延迟（毫秒级），随后 onopen 的立即 ping / loadLive 会精确重锚。
   */
  function calibrate(serverTimeMillis: number, clientSentAt?: number, clientReceivedAt?: number) {
    if (!Number.isFinite(serverTimeMillis)) return
    const t3 = clientReceivedAt ?? Date.now()
    const t0 = clientSentAt ?? t3
    clockOffset.value = Math.round(serverTimeMillis - (t0 + t3) / 2)
  }

  /** 校正后的服务端"现在"：倒计时与出价时间戳统一用它而不是裸 Date.now() */
  function serverNow(): number {
    return Date.now() + clockOffset.value
  }

  function stopHeartbeat() {
    if (heartbeatTimer !== null) {
      clearInterval(heartbeatTimer)
      heartbeatTimer = null
    }
    pendingPingSentAt = null
  }

  function sendPing() {
    if (!ws || ws.readyState !== WebSocket.OPEN) return
    pendingPingSentAt = Date.now()
    ws.send(JSON.stringify({ type: 'ping', clientTs: pendingPingSentAt }))
  }

  function startHeartbeat() {
    stopHeartbeat()
    // 建连即打一枪：connected 帧只能粗对齐，立即 ping 才能拿到带往返锚点的精确偏移
    sendPing()
    heartbeatTimer = window.setInterval(sendPing, HEARTBEAT_INTERVAL_MS)
  }

  function handlePong(pong: PongEvent) {
    const receivedAt = Date.now()
    if (typeof pong.ts !== 'number') return
    const sentAt = typeof pong.clientTs === 'number' ? pong.clientTs : (pendingPingSentAt ?? undefined)
    calibrate(pong.ts, sentAt, receivedAt)
    pendingPingSentAt = null
  }

  function connect() {
    const id = roomId()
    if (!id) return
    closedByUs = false
    const proto = location.protocol === 'https:' ? 'wss' : 'ws'
    ws = new WebSocket(`${proto}://${location.host}/ws/rooms/${id}`)

    ws.onopen = () => {
      isConnected.value = true
      retryDelay = 2000
      startHeartbeat()
    }
    ws.onmessage = (event) => {
      let msg: unknown
      try {
        msg = JSON.parse(event.data)
      } catch {
        // 非 JSON 帧（如代理层的错误文本）静默忽略：解析失败不是业务事件
        return
      }
      if (!msg || typeof msg !== 'object') return
      const type = (msg as { type?: unknown }).type
      if (type === 'pong') {
        // 心跳回包只用于校准时钟，绝不透传给页面：
        // RoomView 的 handleEvent 把非 connected/bid 一律当 settle，漏过去就是假落锤横幅
        handlePong(msg as PongEvent)
        return
      }
      if (type === 'connected') {
        const connected = msg as ConnectedEvent
        // 粗校准（无发起锚点）后照常交给页面处置（页面会按 type 直接忽略它）
        calibrate(connected.serverTimeMillis)
        onEvent(connected)
        return
      }
      onEvent(msg as RoomEvent)
    }
    ws.onclose = () => {
      isConnected.value = false
      stopHeartbeat()
      ws = null
      if (!closedByUs) scheduleReconnect()
    }
    ws.onerror = () => {
      // onerror 后浏览器必然再触发 onclose，重连逻辑统一收敛在 onclose 一处
      ws?.close()
    }
  }

  function scheduleReconnect() {
    if (retryTimer !== null) return
    retryTimer = window.setTimeout(() => {
      retryTimer = null
      retryDelay = Math.min(retryDelay * 1.5, 10000)
      connect()
    }, retryDelay)
  }

  function disconnect() {
    closedByUs = true
    if (retryTimer !== null) {
      clearTimeout(retryTimer)
      retryTimer = null
    }
    stopHeartbeat()
    ws?.close()
    ws = null
    isConnected.value = false
  }

  watch(roomId, () => {
    disconnect()
    if (roomId()) {
      retryDelay = 2000
      connect()
    }
  }, { immediate: true })

  onBeforeUnmount(disconnect)

  return { isConnected, clockOffset, calibrate, serverNow }
}
