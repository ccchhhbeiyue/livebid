/**
 * 前端基础流程端到端冒烟（1-8）。
 *
 * 【为什么走 5173 而不是 8080】
 * 所有请求都经过 Vite dev server 的 HTTP 代理与 WebSocket 代理 ——
 * 这正是浏览器页面实际经过的网络路径。它同时验证了三件事：
 * 1. vite.config.ts 的 proxy 表覆盖了全部业务前缀（/users /rooms /goods /orders /ws）；
 * 2. WS 代理（ws: true）握手与帧转发正常；
 * 3. 后端返回的 JSON 形状与 frontend/src/api/types.ts 的假设一致
 *    （尤其 orderId 的字符串契约：雪花 ID 必须 typeof === 'string'）。
 *
 * 【为什么不用浏览器自动化】
 * 交互式浏览器在本机不可用；本脚本覆盖数据链路的全部业务环节，
 * 页面渲染由 headless 截图与 vue-tsc 类型检查补充验证。
 *
 * 输出：PASS/FAIL 逐条 + 汇总；失败条数 > 0 时进程以 1 退出。
 */

const ORIGIN = 'http://localhost:5173'
const BASE = ORIGIN + '/api'
const MERCHANT = { username: 'smoke_e2e_anchor', password: 'pass1234' }

let pass = 0
let fail = 0

function report(name, ok, detail = '') {
  if (ok) { pass++; console.log(`PASS  ${name}  ${detail}`) }
  else { fail++; console.log(`FAIL  ${name}  ${detail}`) }
}

async function call(method, path, body, token) {
  const headers = {}
  if (body) headers['Content-Type'] = 'application/json'
  if (token) headers.Authorization = `Bearer ${token}`
  const resp = await fetch(BASE + path, {
    method,
    headers,
    body: body ? JSON.stringify(body) : undefined,
  })
  const text = await resp.text()
  return { status: resp.status, json: text ? JSON.parse(text) : null }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

async function login(username, password) {
  const r = await call('POST', '/users/login', { username, password })
  if (!r.json?.data?.accessToken) throw new Error(`login failed for ${username}: ${r.status} ${r.json?.msg}`)
  return r.json.data
}

async function registerAudience(username) {
  await call('POST', '/users', { username, nickname: username, password: 'pass1234' })
  return login(username, 'pass1234')
}

function waitEvent(events, predicate, timeoutMs) {
  return new Promise((resolve) => {
    const deadline = Date.now() + timeoutMs
    const tick = () => {
      const found = events.find(predicate)
      if (found) return resolve(found)
      if (Date.now() > deadline) return resolve(null)
      setTimeout(tick, 100)
    }
    tick()
  })
}

const ts = Date.now().toString().slice(-8)
const buyerA = await registerAudience(`ui_visitor_${ts}a`)

// ---------- 0. dev server 本身 ----------
const home = await fetch(ORIGIN + '/')
const homeHtml = await home.text()
report('dev server serves index.html', home.status === 200 && homeHtml.includes('id="app"'), `HTTP=${home.status}`)

// ---------- 1. 商家建房/开播/挂品/开拍（全部经 5173 代理） ----------
const anchor = await login(MERCHANT.username, MERCHANT.password)
report('merchant login via proxy', Boolean(anchor.accessToken), `role=${anchor.role}`)

const created = await call('POST', '/rooms', { roomTitle: `前端 E2E 验证间-${ts}` }, anchor.accessToken)
const roomCode = created.json?.data
report('create room returns roomCode', created.status === 200 && typeof roomCode === 'string', `roomCode=${roomCode}`)

const roomResp = await call('GET', `/rooms/${roomCode}`)
const room = roomResp.json?.data
report('room detail by code', roomResp.status === 200 && room?.roomCode === roomCode, `roomId=${room?.roomId}`)

const started = await call('POST', `/rooms/${roomCode}/start`, null, anchor.accessToken)
report('start room (live)', started.status === 200, `HTTP=${started.status}`)

const g1 = (await call('POST', '/goods', {
  roomId: room.roomId, goodsName: `E2E 竞拍品-${ts}`, startPrice: 100, stepPrice: 10,
}, anchor.accessToken)).json?.data
const g2 = (await call('POST', '/goods', {
  roomId: room.roomId, goodsName: `E2E 候场拍品-${ts}`, startPrice: 50, stepPrice: 5,
}, anchor.accessToken)).json?.data
report('add two goods', Boolean(g1) && Boolean(g2), `g1=${g1} g2=${g2}`)

const goodsPage = await call('GET', `/goods?roomId=${room.roomId}&pageSize=50`)
const names = (goodsPage.json?.data?.list ?? []).map((g) => g.goodsName)
report('goods list query by room', names.length === 2, `names=${names.join('|')}`)

const gs = await call('POST', `/goods/${g1}/start`, null, anchor.accessToken)
report('start first goods', gs.status === 200, `HTTP=${gs.status}`)
// 新规则：最后一手出价后 5s 静默 + 5s 确认 = 10s 自然落锤，无需干预热态

// ---------- 2. WS 连接（经 Vite ws 代理） ----------
const events = []
const ws = new WebSocket(`ws://localhost:5173/ws/rooms/${room.roomId}`)
const wsOpened = await new Promise((resolve) => {
  ws.onopen = () => resolve(true)
  ws.onerror = () => resolve(false)
  setTimeout(() => resolve(false), 8000)
})
report('WS handshake through vite proxy', wsOpened, `roomId=${room.roomId}`)
ws.onmessage = (e) => {
  try { events.push(JSON.parse(e.data)) } catch { /* 忽略非 JSON 帧 */ }
}

// ---------- 3. 观众出价 → 实时事件 ----------
const bidBody = (price) => ({ bidPrice: price, requestId: crypto.randomUUID(), clientTime: Date.now() })
const bidA = await call('POST', `/goods/${g1}/bid`, bidBody(110), buyerA.accessToken)
report('buyer A bid 110 accepted', bidA.status === 200 && bidA.json?.data?.currentPrice === 110 && bidA.json?.data?.bidCount === 1,
  `HTTP=${bidA.status} currentPrice=${bidA.json?.data?.currentPrice} bidCount=${bidA.json?.data?.bidCount}`)
report('bid response carries endTime string', typeof bidA.json?.data?.endTime === 'string', `endTime=${bidA.json?.data?.endTime}`)

const evA = await waitEvent(events, (ev) => ev.type === 'bid' && ev.currentPrice === 110, 8000)
report('WS bid event for A arrives', Boolean(evA), evA ? `bidderId=${evA.bidderId} rankDiff=${JSON.stringify(evA.rankDiff)}` : 'timeout')
report('WS event rankDiff first place is A', evA?.rankDiff?.entries?.[0]?.userId === buyerA.userId,
  `rank1=${evA?.rankDiff?.entries?.[0]?.userId} expect=${buyerA.userId}`)

// ---------- 4. 第二观众竞价 → 榜单区间语义 ----------
const buyerB = await registerAudience(`ui_visitor_${ts}b`)
const bidB = await call('POST', `/goods/${g1}/bid`, bidBody(220), buyerB.accessToken)
report('buyer B bid 220 accepted', bidB.status === 200 && bidB.json?.data?.currentPrice === 220,
  `HTTP=${bidB.status} currentPrice=${bidB.json?.data?.currentPrice}`)

const evB = await waitEvent(events, (ev) => ev.type === 'bid' && ev.currentPrice === 220, 8000)
report('WS bid event for B arrives', Boolean(evB), evB ? `from=${evB.rankDiff?.from} to=${evB.rankDiff?.to}` : 'timeout')
report('rankDiff covers ranks 1..2 with B on top',
  evB?.rankDiff?.from === 1 && evB?.rankDiff?.to >= 2 && evB?.rankDiff?.entries?.[0]?.userId === buyerB.userId,
  `from=${evB?.rankDiff?.from} to=${evB?.rankDiff?.to} rank1=${evB?.rankDiff?.entries?.[0]?.userId}`)

// ---------- 5. 等待自然落锤（最后一手后 5s 静默 + 5s 确认 = 10 秒）→ settle 事件 ----------
const evSettle = await waitEvent(events, (ev) => ev.type === 'settle' && ev.goodsId === g1, 30000)
report('WS settle event arrives', Boolean(evSettle),
  evSettle ? `bidderId=${evSettle.bidderId} price=${evSettle.currentPrice}` : 'timeout')
report('settle winner is buyer B at 220', evSettle?.bidderId === buyerB.userId && evSettle?.currentPrice === 220,
  `bidderId=${evSettle?.bidderId} price=${evSettle?.currentPrice}`)
report('settle carries final rank list', (evSettle?.rankDiff?.entries?.length ?? 0) >= 2,
  `entries=${evSettle?.rankDiff?.entries?.length}`)
ws.close()

// ---------- 6. 订单：字符串契约与支付 ----------
let order = null
for (let i = 0; i < 40 && !order; i++) {
  await sleep(500)
  const page = await call('GET', '/orders?role=buyer&pageNum=1&pageSize=10', null, buyerB.accessToken)
  order = (page.json?.data?.list ?? [])[0] ?? null
}
report('buyer B has the settled order', Boolean(order), order ? `goodsName=${order.goodsName} status=${order.status}` : 'timeout')
report('orderId is a JSON string (snowflake precision contract)', typeof order?.orderId === 'string', `typeof=${typeof order?.orderId} orderId=${order?.orderId}`)
report('order dealPrice snapshot is 220', Number(order?.dealPrice) === 220, `dealPrice=${order?.dealPrice}`)

const paid = await call('POST', `/orders/${order.orderId}/pay`, null, buyerB.accessToken)
report('pay by string orderId succeeds', paid.status === 200 && paid.json?.data?.status === 1,
  `HTTP=${paid.status} status=${paid.json?.data?.status}`)

const mine = await call('GET', '/orders?role=buyer&status=1', null, buyerB.accessToken)
report('paid order listed under status=1', (mine.json?.data?.list ?? []).some((o) => o.orderId === order.orderId),
  `total=${mine.json?.data?.total}`)

// ---------- 7. 房间广场数据源 ----------
const liveRooms = await call('GET', '/rooms?status=1&pageSize=50')
const found = (liveRooms.json?.data?.list ?? []).some((r) => r.roomCode === roomCode)
report('live room visible in rooms square', found, `roomCode=${roomCode}`)

// ---------- 8. 收尾：下播 ----------
// 验证期间必须在播才能挂品开拍；但不清理的话，每跑一次广场就多一间测试房。
// 下播后房间进不了"直播中"筛选，数据仍保留可查，兼顾环境整洁与可复查。
const stopped = await call('POST', `/rooms/${roomCode}/stop`, null, anchor.accessToken)
report('stop room after validation', stopped.status === 200, `HTTP=${stopped.status}`)

console.log('')
console.log(`========== frontend e2e: PASS ${pass} / FAIL ${fail} ==========`)
console.log(`roomCode=${roomCode} roomId=${room.roomId} goodsId=${g1} anchor=${MERCHANT.username} buyerA=${buyerA.username} buyerB=${buyerB.username}`)
if (fail > 0) process.exit(1)
