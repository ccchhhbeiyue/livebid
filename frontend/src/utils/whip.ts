/**
 * WHIP 推流客户端（2-3）：把浏览器采集的 MediaStream 经 MediaMTX 的 WHIP 入口
 * 推成一路 WebRTC 直播流（主播端专用；观众端拉流是 2-3/d 的 WHEP）。
 *
 * 【协议流程：WebRTC-HTTP Ingestion Protocol】
 * WHIP 不引入任何自定义信令服务器 —— SDP 交换就是一次普通 HTTP 请求：
 *   1. RTCPeerConnection 加轨 → createOffer / setLocalDescription；
 *   2. 等 ICE 候选收集完成（非 trickle 模式，候选必须随 offer 一起发）；
 *   3. POST {streamUrl}/whip（Content-Type: application/sdp）→ 201 Created，
 *      响应体是 SDP answer，Location 头是本次推流会话的资源地址；
 *   4. setRemoteDescription(answer) → ICE/DTLS 建连，媒体开始流动。
 *
 * 【为什么下播必须 DELETE Location】
 * 服务端按 Location 标识的会话持有编码器等资源。不 DELETE 的话，
 * 浏览器关掉后服务端这条 path 仍会挂着一路"幽灵流"，直到 ICE 保活超时
 * 才回收；期间重推同一 path 还可能撞上旧会话。
 */
import { waitIceGatheringComplete } from './webrtc'

export interface WhipSession {
  /** 服务端分配的会话资源地址（Location 头）；null = 服务端没给，无法主动 DELETE */
  readonly resourceUrl: string | null
  /**
   * 关闭会话（幂等）：先 DELETE 释放服务端资源，再关本地 PeerConnection。
   * 不负责停止采集轨 —— 采集轨归采集方（RoomView）所有，谁采集谁停止。
   */
  stop(): Promise<void>
}

export interface WhipOptions {
  /**
   * ICE 连接状态回调（推流 UI 显示"连接中/推流中/异常"用）。
   * 注意 disconnected 多为瞬时抖动，底层 ICE 会自愈，不要直接当失败处理。
   */
  onStateChange?: (state: RTCPeerConnectionState) => void
}

/**
 * 发起一路 WHIP 推流。
 *
 * @param streamUrl 房间流根地址（后端开播时分配的 {webrtcBaseUrl}/{roomCode}，无尾斜杠）
 * @param media     已采集的本地流（getUserMedia 的返回值）
 * @returns         推流会话（失败时已自行回收本地 PeerConnection，不留半连接）
 */
export async function startWhip(
  streamUrl: string,
  media: MediaStream,
  options: WhipOptions = {},
): Promise<WhipSession> {
  // 显式空 iceServers：流媒体服务器就在本机/同网段，只靠 host 候选互通，
  // 不依赖任何公网 STUN（避免内网环境白等 STUN 超时）
  const pc = new RTCPeerConnection({ iceServers: [] })
  let resourceUrl: string | null = null
  let closed = false

  const close = async () => {
    if (closed) return
    closed = true
    pc.onconnectionstatechange = null
    pc.close()
    if (resourceUrl) {
      const url = resourceUrl
      resourceUrl = null
      // DELETE 失败不抛：下播主流程（房间状态）不该被一次网络抖动卡死；
      // 服务端没收到 DELETE 也会在保活超时后自行回收这条流
      try {
        await fetch(url, { method: 'DELETE' })
      } catch {
        /* 已尽力释放会话资源 */
      }
    }
  }

  try {
    for (const track of media.getTracks()) {
      pc.addTrack(track, media)
    }
    pc.onconnectionstatechange = () => options.onStateChange?.(pc.connectionState)

    const offer = await pc.createOffer()
    await pc.setLocalDescription(offer)
    await waitIceGatheringComplete(pc)

    const sdp = pc.localDescription?.sdp
    if (!sdp) throw new Error('本地 SDP 生成失败')

    const res = await fetch(`${streamUrl}/whip`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/sdp' },
      body: sdp,
    })
    if (!res.ok) {
      // MediaMTX 4xx/5xx 的响应体是纯文本原因，透传给调用方展示
      const reason = (await res.text().catch(() => '')).trim()
      throw new Error(`推流通道被拒绝（HTTP ${res.status}）${reason ? `：${reason}` : ''}`)
    }

    const answer = await res.text()
    const location = res.headers.get('Location')
    if (location) {
      // Location 可能是绝对地址或 /path/whip/id 相对地址；按 RFC 以请求 URL 为基解析
      resourceUrl = new URL(location, `${streamUrl}/whip`).toString()
    }
    await pc.setRemoteDescription({ type: 'answer', sdp: answer })
  } catch (e) {
    await close()
    throw e instanceof Error ? e : new Error('推流初始化失败')
  }

  return {
    get resourceUrl() {
      return resourceUrl
    },
    stop: close,
  }
}
