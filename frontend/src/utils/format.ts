/**
 * 状态文案与格式化工具（1-8）。
 * 状态码与后端实体注释一一对应；集中一处，避免四个页面各写一份 switch 而逐渐漂移。
 */

export function roomStatusLabel(status: number): string {
  return status === 1 ? '直播中' : status === 0 ? '未开播' : '已结束'
}

export function goodsStatusLabel(status: number): string {
  switch (status) {
    case 0: return '未开始'
    case 1: return '竞拍中'
    case 2: return '结算中'
    case 3: return '已成交'
    case 4: return '已流拍'
    case 5: return '已取消'
    default: return '未知'
  }
}

export function orderStatusLabel(status: number): string {
  switch (status) {
    case 0: return '待支付'
    case 1: return '已支付'
    case 2: return '已发货'
    case 3: return '已完成'
    case 4: return '买家取消'
    case 5: return '超时关闭'
    default: return '未知'
  }
}

/** 订单状态 → 徽章样式类（待支付警示黄、已支付系成功绿、关闭系灰） */
export function orderStatusClass(status: number): string {
  switch (status) {
    case 0: return 'badge badge-warn'
    case 1:
    case 2:
    case 3: return 'badge badge-ok'
    default: return 'badge badge-dim'
  }
}

/** 金额展示：后端 BigDecimal 以 JSON 数字下发，统一两位小数 + ￥ */
export function formatYuan(value: number | null | undefined): string {
  return `¥${Number(value ?? 0).toFixed(2)}`
}

/**
 * 后端 REST 时间串 "yyyy-MM-dd HH:mm:ss.SSS" → epoch 毫秒。
 * 空格换 T 是为了兼容非 V8 的解析器（Safari 对空格分隔格式的历史解析有歧义）。
 * 3-1 时钟对齐：后端下发的墙钟串是 Asia/Shanghai（与 JDBC serverTimezone 一致），
 * 不带时区后缀；必须显式补 +08:00 再解析，否则 Date.parse 会按浏览器本地时区
 * 解释它 —— 观众浏览器不在东八区时倒计时会整段偏几个小时。
 * 解析失败返回 null，调用方按"无基准"处理而不是把 NaN 传下去。
 */
export function parseBackendTime(value: string | null | undefined): number | null {
  if (!value) return null
  const iso = value.replace(' ', 'T')
  const withZone = /(?:Z|[+-]\d{2}:?\d{2})$/.test(iso) ? iso : `${iso}+08:00`
  const ms = Date.parse(withZone)
  return Number.isNaN(ms) ? null : ms
}

/** 毫秒 → mm:ss 倒计时文本（向上取整：剩 0.3 秒也该显示 00:01） */
export function formatCountdown(ms: number): string {
  const total = Math.max(0, Math.ceil(ms / 1000))
  const minutes = Math.floor(total / 60)
  const seconds = total % 60
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`
}
