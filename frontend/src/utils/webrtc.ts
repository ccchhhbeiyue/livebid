/**
 * WHIP / WHEP 共用的 WebRTC 小工具（2-3）。
 */

/** ICE 候选收集兜底超时：本地 host 候选毫秒级完成；超时后把已收集的候选先发出去 */
export const ICE_GATHERING_TIMEOUT_MS = 2000

/**
 * 等 ICE 候选收集完成。
 * 非 trickle 的 WHIP（推流）与 WHEP（拉流）都要求候选随 SDP 一起发出；
 * 兜底超时不算失败：已收集到的 host 候选足以建连，慢的候选不阻塞开播/拉流。
 */
export function waitIceGatheringComplete(
  pc: RTCPeerConnection,
  timeoutMs = ICE_GATHERING_TIMEOUT_MS,
): Promise<void> {
  if (pc.iceGatheringState === 'complete') return Promise.resolve()
  return new Promise((resolve) => {
    let done = false
    const finish = () => {
      if (done) return
      done = true
      pc.removeEventListener('icegatheringstatechange', onStateChange)
      window.clearTimeout(timer)
      resolve()
    }
    const onStateChange = () => {
      if (pc.iceGatheringState === 'complete') finish()
    }
    const timer = window.setTimeout(finish, timeoutMs)
    pc.addEventListener('icegatheringstatechange', onStateChange)
  })
}
