/**
 * 与后端契约一一对应的类型（1-8）。
 *
 * 【为什么手写而不是从 OpenAPI 生成】
 * 契约稳定且只有十来个类型，手写让每个字段的业务含义（状态码取值、可空性）
 * 直接以注释留在类型上；生成的代码只会得到类型、丢掉语义。
 * 字段名即 JSON 属性名，改名即改契约 —— 与后端 DTO 的纪律一致。
 *
 * 【两条全局约定】
 * 1. 金额一律 number：后端 BigDecimal 序列化为 JSON 数字。DECIMAL(12,2)
 *    整数位最多 10，远在 JS 安全整数（2^53）范围内，不需要字符串化。
 * 2. 时间两套形状：REST 接口是 "yyyy-MM-dd HH:mm:ss.SSS" 字符串；
 *    WebSocket 事件的时刻是 epoch 毫秒数字（后端刻意的差异，见 RoomEvent 注释）。
 */

/** 统一响应体 `Result<T>` */
export interface ApiResult<T> {
  code: number
  msg: string
  data: T
}

/** 分页结果 `PageResult<T>` */
export interface PageResult<T> {
  list: T[]
  total: number
  pageNum: number
  pageSize: number
  pages: number
}

/** 登录成功响应（UserLoginResponse） */
export interface LoginResponse {
  accessToken: string
  tokenType: string
  expiresInSeconds: number
  userId: number
  username: string
  nickname: string
  /** 0观众 1商家 2运营 */
  role: number
}

/** 直播间（LiveRoom）。status：0未开播 1直播中 2已结束 */
export interface LiveRoom {
  roomId: number
  /** 对外房间号：URL 里一律用它，roomId 只用于 WS 连接与查询 */
  roomCode: string
  anchorId: number
  roomTitle: string
  coverImg: string | null
  /** 自建直播流地址根地址（2-3）：开播时后端写入 {webrtcBaseUrl}/{roomCode}，下播清空；推流拼 /whip、拉流拼 /whep */
  streamUrl: string | null
  status: number
  onlineCount: number
  totalViewCount: number
  currentGoodsId: number | null
  startTime: string | null
  endTime: string | null
  createTime: string
  updateTime: string
}

/** 拍品（AuctionGoods）。status：0未开始 1竞拍中 2结算中 3已成交 4已流拍 5已取消 */
export interface AuctionGoods {
  goodsId: number
  roomId: number
  sellerId: number
  goodsName: string
  goodsImg: string | null
  /** 拍品视频地址（2-2 扩展）：站内相对路径 /uploads/...；null 表示无视频 */
  goodsVideo: string | null
  detail: string | null
  status: number
  startPrice: number
  stepPrice: number
  fixedPrice: number | null
  /** 竞拍中为冷快照，实时权威值来自排行榜/WS 事件 */
  currentPrice: number
  topUserId: number | null
  topBidTime: string | null
  bidCount: number
  plannedStartTime: string | null
  /**
   * 审计字段（2-1）：开拍时写入"首手窗口截止"= 开拍 + 30s，不再随出价改写。
   * 竞拍中的真实结束时刻以 /goods/{id}/live 快照或 WS 事件的 endTimeMillis 为准。
   */
  plannedEndTime: string | null
  actualStartTime: string | null
  actualEndTime: string | null
  extendCount: number
  version: number
  createTime: string
  updateTime: string
}

/** 排行榜条目（RankEntry），排名从 1 开始 */
export interface RankEntry {
  rank: number
  userId: number
  nickname: string
  bidPrice: number
}

/** 名次变化区间（RankDiff）：替换本地榜单 [from, to] 这一段 */
export interface RankDiff {
  from: number
  to: number
  entries: RankEntry[]
}

/** 业务事件帧（type=bid 出价 / type=settle 落锤） */
export interface BidSettleEvent {
  type: 'bid' | 'settle'
  roomId: number
  goodsId: number
  /** 出价事件：出价人；落锤事件：买受人（流拍为 0） */
  bidderId: number
  /** 出价事件：出价后最高价；落锤事件：成交价 */
  currentPrice: number
  bidCount: number
  /** 出价事件：本手出价重置后的结束时刻（2-1 起每手重置为 now+静默+确认）；落锤事件：落锤时刻（epoch 毫秒） */
  endTimeMillis: number
  /** 出价事件：名次变化区间；落锤事件：最终榜单（流拍为 null） */
  rankDiff: RankDiff | null
}

/**
 * 建连确认帧：服务端在 WS 握手后立刻推一帧，携带当前在线数与服务端时刻。
 * 它没有 goodsId/bidderId 等业务字段 —— 前端必须按 type 判别后忽略，
 * 否则会被误当成 settle 处理（1-8 集成验证踩过：页面加载即弹出空落锤横幅）。
 */
export interface ConnectedEvent {
  type: 'connected'
  roomId: number
  onlineCount: number
  /** 服务端发帧时刻（epoch 毫秒，3-1 时钟对齐）：客户端据此粗校准本地时钟偏移 */
  serverTimeMillis: number
}

/**
 * 心跳回包帧（3-1 时钟对齐）：`useRoomSocket` 内部消费用于时钟偏移校准，
 * 绝不转发给页面（RoomView 的 handleEvent 会把非 connected/bid 一律当 settle）。
 */
export interface PongEvent {
  type: 'pong'
  /** 服务端回包时刻（epoch 毫秒） */
  ts: number
  /** 回显客户端 ping 携带的 clientTs（无则缺省）：与 ts 配对做 RTT 中点估算 */
  clientTs?: number
}

/** 房间级实时事件（判别联合：先看 type 再取字段） */
export type RoomEvent = BidSettleEvent | ConnectedEvent

/** 出价请求体 */
export interface BidRequest {
  bidPrice: number
  /** 幂等请求号：前端每次点击生成一个 UUID，重试沿用同一个 */
  requestId: string
  /** 客户端发起时刻（epoch 毫秒），用于端到端延迟统计 */
  clientTime: number
}

/** 出价成功响应（BidResultVO） */
export interface BidResultVO {
  currentPrice: number
  bidCount: number
  /** 本次出价后的结束时刻（2-1 起每手重置为 now+静默+确认） */
  endTime: string
}

/** 竞拍阶段（2-1，对应后端 GoodsLiveVO.phase） */
type GoodsLivePhase = 'waiting_first_bid' | 'quiet' | 'closing'

/**
 * 拍品竞拍热态快照（2-1，GET /goods/{id}/live）。
 * 中途进房/刷新时对齐当前价、领先者、真实结束时刻与阶段；
 * 确认期由前端按 endTimeMillis - confirmMillis 本地推算（无需新的 WS 事件）。
 */
export interface GoodsLiveVO {
  /** 热态是否存在（false = 未开拍/已落锤，其余字段为 null） */
  running: boolean
  currentPrice: number | null
  bidCount: number | null
  endTimeMillis: number | null
  topUserId: number | null
  phase: GoodsLivePhase | null
  quietMillis: number
  confirmMillis: number
  /** 服务端生成快照的时刻（epoch 毫秒，3-1 时钟对齐）：客户端据此估算时钟偏移 */
  serverTimeMillis: number
}

/**
 * 成交订单（AuctionOrder）。
 * status：0待支付 1已支付 2已发货 3已完成 4买家取消 5超时关闭
 */
export interface AuctionOrder {
  /** 雪花 ID：超出 JS 安全整数，后端以字符串下发（@JsonFormat shape=STRING） */
  orderId: string
  goodsId: number
  roomId: number
  buyerId: number
  sellerId: number
  goodsName: string
  dealPrice: number
  status: number
  /** 雪花 ID，同上为字符串；可为 null（Lua 已接受但流水尚未落库的窗口） */
  finalBidId: string | null
  settleTime: string
  payExpireTime: string
  paidTime: string | null
  shipTime: string | null
  finishTime: string | null
  closeReason: string | null
  createTime: string
  updateTime: string
}

/** 创建直播间请求体（2-3 起不再接受 streamUrl：视频通道由平台开播时统一分配） */
export interface RoomCreateRequest {
  roomTitle: string
  coverImg?: string
}

/** 新增拍品请求体（编辑共用一个 DTO，编辑另带 version，前端本切片只做新增） */
export interface GoodsSaveRequest {
  roomId: number
  goodsName: string
  goodsImg?: string
  goodsVideo?: string
  detail?: string
  startPrice: number
  stepPrice: number
  fixedPrice?: number
}

/** 文件上传结果（2-2，图片/视频共用）：url 是站内相对路径 /uploads/yyyyMM/<uuid>.<ext>，可直接用作 <img>/<video> 的 src */
export interface FileUploadVO {
  url: string
  size: number
}
