/**
 * WHEP 拉流客户端（2-3/d）：观众端从 MediaMTX 的 WHEP 入口拉取主播推上来的
 * WebRTC 直播流（WHIP 的镜像协议：推流 POST /whip，拉流 POST /whep）。
 *
 * 【流程】
 *   1. RTCPeerConnection 建一对 recvonly transceiver（明确只收，不发任何本地媒体）；
 *   2. createOffer / setLocalDescription → 等 ICE 候选收集完成（非 trickle）；
 *   3. POST {streamUrl}/whep（Content-Type: application/sdp）→ 201 Created，
 *      响应体是 SDP answer，Location 头是本次拉流会话的资源地址；
 *   4. setRemoteDescription(answer) → ontrack 回调把 MediaStream 交给 <video> 播放。
 *
 * 【为什么关闭时必须 DELETE Location】
 * 服务端会话不释放的话，MediaMTX 会继续向一个没人看的会话转发媒体
 * （占用带宽与编码器引用），直到 ICE 保活超时才回收。
 */
import { waitIceGatheringComplete } from './webrtc'

export interface WhepSession {
  /** 服务端分配的会话资源地址（Location 头）；null = 服务端没给，无法主动 DELETE */
  readonly resourceUrl: string | null
  /** 关闭会话（幂等）：DELETE Location + 关本地 PeerConnection */
  stop(): Promise<void>
}

export interface WhepOptions {
  /** 收到远端媒体：每来一条轨会回调一次（同一 stream 重复赋值无害） */
  onStream: (stream: MediaStream) => void
  /**
   * ICE 连接状态回调。注意 disconnected 可能是网络瞬断，也可能是主播下播
   * （上游 WHIP 会话被删导致 MediaMTX 侧关闭转发）—— 由调用方决定怎么处理。
   */
  onStateChange?: (state: RTCPeerConnectionState) => void
}

/**
 * 发起一路 WHEP 拉流。
 *
 * @param streamUrl 房间流根地址（后端开播时分配的 {webrtcBaseUrl}/{roomCode}，无尾斜杠）
 * @returns         拉流会话（失败时已自行回收本地 PeerConnection，不留半连接）
 */
export async function startWhep(streamUrl: string, options: WhepOptions): Promise<WhepSession> {
  // 显式空 iceServers：与 WHIP 同理，本机/同网段只靠 host 候选互通
  const pc = new RTCPeerConnection({ iceServers: [] })
  let resourceUrl: string | null = null
  let closed = false

  const close = async () => {
    if (closed) return
    closed = true
    pc.onconnectionstatechange = null
    pc.ontrack = null
    pc.close()
    if (resourceUrl) {
      const url = resourceUrl
      resourceUrl = null
      // DELETE 失败不抛：收尾清理不该被一次网络抖动卡住；服务端会超时回收
      try {
        await fetch(url, { method: 'DELETE' })
      } catch {
        /* 已尽力释放会话资源 */
      }
    }
  }

  try {
    // recvonly transceiver：offer 里明确"想收 video + audio"，但不发送任何本地媒体
    pc.addTransceiver('video', { direction: 'recvonly' })
    pc.addTransceiver('audio', { direction: 'recvonly' })
    pc.onconnectionstatechange = () => options.onStateChange?.(pc.connectionState)
    pc.ontrack = (ev) => {
      const stream = ev.streams[0] ?? new MediaStream([ev.track])
      options.onStream(stream)
    }

    const offer = await pc.createOffer()
    await pc.setLocalDescription(offer)
    await waitIceGatheringComplete(pc)

    const sdp = pc.localDescription?.sdp
    if (!sdp) throw new Error('本地 SDP 生成失败')

    const res = await fetch(`${streamUrl}/whep`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/sdp' },
      body: sdp,
    })
    if (!res.ok) {
      // 主播尚未推流时 MediaMTX 回 404；错误原因透传给调用方（用于自动重试判断）
      const reason = (await res.text().catch(() => '')).trim()
      throw new Error(`拉流通道被拒绝（HTTP ${res.status}）${reason ? `：${reason}` : ''}`)
    }

    const answer = await res.text()
    const location = res.headers.get('Location')
    if (location) {
      // Location 可能是绝对地址或 /path/whep/id 相对地址；按 RFC 以请求 URL 为基解析
      resourceUrl = new URL(location, `${streamUrl}/whep`).toString()
    }
    await pc.setRemoteDescription({ type: 'answer', sdp: answer })
  } catch (e) {
    await close()
    throw e instanceof Error ? e : new Error('拉流初始化失败')
  }

  return {
    get resourceUrl() {
      return resourceUrl
    },
    stop: close,
  }
}
