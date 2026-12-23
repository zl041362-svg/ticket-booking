'use strict'

// M5.3 WeChat page logic checks (Node VM, no IDE / ports / services).
// Real page <script> blocks and real shared/service modules are loaded.
// Only network calls and uni platform APIs are simulated.

const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const assert = require('node:assert/strict')
const { pathToFileURL } = require('node:url')

// 正式入口位于 scripts/internal/test，默认向上三级回到仓库根；可用 TICKET_M55_REPO 指向模拟仓库根验证。
const REPO = process.env.TICKET_M55_REPO
  ? path.resolve(process.env.TICKET_M55_REPO)
  : path.resolve(__dirname, '..', '..', '..')
const WX = path.join(REPO, 'weixing', 'src')
const ORIGIN = 'http://127.0.0.1:8080'
const MINUTE = 60 * 1000
const HOUR = 60 * MINUTE
const DAY = 24 * HOUR
const NOW = Date.now()

function beijingIso(instantMs) {
  const shifted = new Date(instantMs + 8 * HOUR)
  const pad = (value) => String(value).padStart(2, '0')
  return shifted.getUTCFullYear() + '-' + pad(shifted.getUTCMonth() + 1) + '-' + pad(shifted.getUTCDate()) +
    'T' + pad(shifted.getUTCHours()) + ':' + pad(shifted.getUTCMinutes()) + ':' + pad(shifted.getUTCSeconds()) + '+08:00'
}

const TODAY = beijingIso(NOW).slice(0, 10)
const FUTURE_START = beijingIso(NOW + 2 * DAY)
const FUTURE_END = beijingIso(NOW + 2 * DAY + 3 * HOUR)
const FUTURE_CUTOFF = beijingIso(NOW + 2 * DAY - 5 * MINUTE)
const CREATED_AT = beijingIso(NOW - HOUR)
const FUTURE_DEADLINE = beijingIso(NOW + 2 * DAY - 5 * MINUTE)
const CLOSED_AT = beijingIso(NOW - 10 * MINUTE)
const REJECT_APPLIED_AT = beijingIso(NOW - 30 * MINUTE)
const REJECT_REVIEWED_AT = beijingIso(NOW - 10 * MINUTE)
const FAIL_APPLIED_AT = beijingIso(NOW - 30 * MINUTE)
const ORDER_NO = 'TB-00000000000000000000000000000001'

function log(line) {
  console.log(line)
}

function tail(value) {
  const text = String(value || '')
  return text.length <= 4 ? '****' : '…' + text.slice(-4)
}

function readPage(relPath) {
  return fs.readFileSync(path.join(WX, relPath), 'utf8')
}

// Same import-stripping approach as scripts/internal/test/Check-M51Pages.cjs.
function makeState(relPath, deps = {}, options = {}) {
  const source = readPage(relPath)
  let script = source.split('<script>')[1].split('</script>')[0]
  script = script
    .replace(/^import [^}]*\} from .*$/gm, '')
    .replace(/^import .*$/gm, '')
    .replace('export default', 'module.exports =')
  const module = { exports: {} }
  const context = {
    module,
    NearbyPanel: {},
    process: options.process || { env: { NODE_ENV: 'production' } },
    console: { log() {}, warn() {}, error() {} },
    setTimeout: () => 0,
    clearTimeout() {},
    setInterval: () => 0,
    clearInterval() {},
    ...deps,
  }
  vm.runInNewContext(script, context, { filename: path.join(WX, relPath) })
  const hooks = module.exports
  const state = Object.assign(hooks.data(), hooks.methods || {}, hooks)
  for (const [key, getter] of Object.entries(hooks.computed || {})) {
    Object.defineProperty(state, key, { get: getter, configurable: true })
  }
  state.$nextTick = () => {}
  state.$emit = () => {}
  return state
}

function makeEnv() {
  const store = new Map()
  const calls = { navigate: [], titles: [], toasts: [], modals: [], clipboard: [] }
  let modalConfirm = true
  const uni = {
    getStorageSync(key) { return store.has(key) ? store.get(key) : '' },
    setStorageSync(key, value) { store.set(key, value) },
    removeStorageSync(key) { store.delete(key) },
    navigateTo(options) { calls.navigate.push(options.url) },
    navigateBack() { calls.navigate.push('back') },
    reLaunch(options) { calls.navigate.push(options.url) },
    setNavigationBarTitle(options) { calls.titles.push(options.title) },
    showToast(options) { calls.toasts.push(options.title) },
    showModal(options) {
      calls.modals.push(options.title)
      const confirm = modalConfirm
      if (typeof options.success === 'function') options.success({ confirm, cancel: !confirm })
    },
    setClipboardData(options) {
      calls.clipboard.push(options.data)
      if (typeof options.success === 'function') options.success({})
    },
    stopPullDownRefresh() {},
    request() { return Promise.reject(new Error('simulated network was not stubbed')) },
    createSelectorQuery() { throw new Error('selector query is not used in logic checks') },
    upx2px(value) { return value },
    getSystemInfoSync() { return { pixelRatio: 2 } },
    createCanvasContext() { throw new Error('canvas is not used in logic checks') },
  }
  return { store, calls, uni, setModalConfirm(value) { modalConfirm = value } }
}

function viewer(name = 'alice', token = 'test-token-a', expiresAt = new Date(Date.now() + 3600000).toISOString()) {
  return { token, username: name, role: 'TOURIST', expiresAt, origin: ORIGIN }
}

function ticket(ordinal, overrides = {}) {
  return {
    // M5.5 服务端票码格式：ET- 加 32 位十六进制；末两位保留票序便于断言。
    ticketCode: 'ET-' + String(ordinal).padStart(32, '0'),
    status: 'UNUSED',
    attractionName: '测试景点',
    startsAt: FUTURE_START,
    endsAt: FUTURE_END,
    ordinal,
    canDisplayCode: true,
    canRedeem: true,
    nextBoundaryAt: FUTURE_START,
    ...overrides,
  }
}

function order(overrides = {}) {
  return {
    orderNo: ORDER_NO,
    requestId: 'req-test-1',
    status: 'PAID',
    sessionCode: 'SESSION-TEST',
    attractionName: '测试景点',
    ticketTypeCode: 'ADULT',
    ticketTypeName: '普通票',
    startsAt: FUTURE_START,
    endsAt: FUTURE_END,
    salesCutoffAt: FUTURE_CUTOFF,
    createdAt: CREATED_AT,
    payDeadlineAt: FUTURE_DEADLINE,
    refundRule: '开场前且全部未核销可整单全额退',
    quantity: 2,
    unitPriceFen: 8000,
    totalPriceFen: 16000,
    refundPolicy: { code: 'FULL_REFUND_BEFORE_START' },
    ...overrides,
  }
}

function issuance(tickets, orderNo = ORDER_NO) {
  return {
    orderNo,
    issuedTicketCount: tickets.length,
    payment: {
      paymentNo: 'PAY-TEST-1',
      status: 'SUCCEEDED',
      // 每张普通票 8000 分；与订单 quantity / totalPriceFen 保持一致。
      amountFen: tickets.length * 8000,
      paidAt: CREATED_AT,
    },
    tickets,
  }
}

function closedOrder(overrides = {}) {
  return order({
    status: 'CLOSED',
    closeReason: 'CANCELLED_BY_TOURIST',
    closedAt: CLOSED_AT,
    ...overrides,
  })
}

function rejectedProgress() {
  return {
    orderNo: ORDER_NO,
    orderStatus: 'PAID',
    useState: 'USABLE',
    latest: {
      refundNo: 'RF-TEST-1',
      status: 'REJECTED',
      attemptNo: 1,
      appliedAt: REJECT_APPLIED_AT,
      applyReason: '测试驳回',
      review: { reason: '资料不符', reviewedAt: REJECT_REVIEWED_AT },
      processing: null,
      refund: null,
    },
    history: [
      { refundNo: 'RF-TEST-1', status: 'REJECTED', attemptNo: 1, applyReason: '测试驳回' },
    ],
  }
}

function failedProgress() {
  return {
    orderNo: ORDER_NO,
    orderStatus: 'PAID',
    useState: 'USABLE',
    latest: {
      refundNo: 'RF-TEST-2',
      status: 'FAILED',
      attemptNo: 1,
      appliedAt: FAIL_APPLIED_AT,
      applyReason: '测试失败',
      review: null,
      processing: { lastErrorCode: 'REFUND_FAILED' },
      refund: null,
    },
    history: [
      { refundNo: 'RF-TEST-2', status: 'FAILED', attemptNo: 1, applyReason: '测试失败' },
    ],
  }
}

async function main() {
  log('# M5.3 WeChat page logic checks')
  log('# Network and uni platform APIs are simulated; no IDE/ports/services are used.')

  global.uni = makeEnv().uni
  const booking = await import(pathToFileURL(path.join(WX, 'services', 'booking.js')).href)
  const contracts = await import(pathToFileURL(path.join(WX, 'services', 'contracts.js')).href)
  const session = await import(pathToFileURL(path.join(WX, 'services', 'session-store.js')).href)
  const payment = await import(pathToFileURL(path.join(WX, 'services', 'payment.js')).href)
  const qr = await import(pathToFileURL(path.join(WX, 'utils', 'qr.js')).href)
  // 2be69eb 的 ticket.vue 使用 parseInstant 计算并校验票面有效期，必须注入真实实现。
  const time = await import(pathToFileURL(path.join(WX, 'utils', 'time.js')).href)

  const indexDeps = (env) => ({
    SESSION_CODE: 'DEMO-AM-001',
    fetchSession: async () => ({ statusCode: 500, data: null }),
    isValidSession: () => false,
    BookingPanel: {},
    formatBeijing: booking.beijingDateTime,
    fetchCalendar: async () => ({ statusCode: 500, data: null }),
    calendarDays: () => [],
    boundaryDelay: () => 0,
    uni: env.uni,
  })
  const attractionsDeps = (env, extra = {}) => ({
    fetchAvailability: async () => ({ statusCode: 200, data: { date: TODAY, today: TODAY, items: [] } }),
    fetchOrder: async () => ({ statusCode: 404, data: { code: 'NOT_FOUND' } }),
    logout: async () => ({ statusCode: 204, data: null }),
    beijingToday: () => TODAY,
    offer: (item) => item,
    mediaUrl: () => '',
    validDate: () => true,
    loadSession: session.loadSession,
    clearSession: session.clearSession,
    beijingDateTime: booking.beijingDateTime,
    orderStorageKeys: booking.orderStorageKeys,
    validOrder: booking.validOrder,
    SESSION_CODE: 'DEMO-AM-001',
    StateCard: {},
    uni: env.uni,
    ...extra,
  })
  const ordersDeps = (env, fetchOrders) => ({
    LoginForm: {},
    loadSession: session.loadSession,
    clearSession: session.clearSession,
    fetchOrders,
    money: booking.money,
    beijingDateTime: booking.beijingDateTime,
    uni: env.uni,
  })
  const ticketsDeps = (env, extra = {}) => ({
    fetchIssuance: async () => ({ statusCode: 404, data: {} }),
    fetchOrder: async () => ({ statusCode: 404, data: {} }),
    ...contracts,
    ...booking,
    clearSession: session.clearSession,
    loadSession: session.loadSession,
    StateCard: {},
    TicketList: {},
    LoginForm: {},
    uni: env.uni,
    ...extra,
  })
  const ticketDeps = (env, state) => ({
    encodeQr: qr.encodeQr,
    fetchIssuance: async () => ({ statusCode: 200, data: state.issuance }),
    fetchOrder: async () => ({ statusCode: 200, data: state.order }),
    parseInstant: time.parseInstant,
    ...contracts,
    ...booking,
    loadSession: session.loadSession,
    StateCard: {},
    uni: env.uni,
    ...(state.extra || {}),
  })
  const orderPage = (env, extra = {}) => makeState('pages/order/order.vue', {
    submitRefundApplication: async () => ({ statusCode: 500, data: {} }),
    cancelOrder: async () => ({ statusCode: 500, data: {} }),
    fetchIssuance: async () => ({ statusCode: 404, data: {} }),
    fetchOrder: async () => ({ statusCode: 404, data: {} }),
    fetchRefund: async () => ({ statusCode: 404, data: {} }),
    fetchRefundByRequest: async () => ({ statusCode: 404, data: {} }),
    payOrder: async () => ({ statusCode: 500, data: {} }),
    ...contracts,
    ...booking,
    ...payment,
    clearSession: session.clearSession,
    loadSession: session.loadSession,
    StateCard: {},
    TicketList: {},
    LoginForm: {},
    uni: env.uni,
    setInterval: () => 0,
    clearInterval() {},
    ...extra,
  })

  const results = []
  async function test(id, label, fn) {
    try {
      const detail = await fn()
      results.push({ id, ok: true })
      log(`PASS ${id} ${label}${detail ? ' | ' + detail : ''}`)
    } catch (error) {
      results.push({ id, ok: false, error: error.message })
      log(`FAIL ${id} ${label} | ${String(error.message).replace(/\s+/g, ' ').slice(0, 500)}`)
    }
  }

  // W1: "我的电子票" paid entry
  await test('W1-1', 'index 首页“我的电子票”进入已付列表', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const page = makeState('pages/index/index.vue', indexDeps(env))
    page.goTickets()
    assert.equal(env.calls.navigate[0], '/pages/orders/orders?tickets=1')
    return 'url=/pages/orders/orders?tickets=1'
  })

  await test('W1-2', 'attractions 顶部入口与订单号直达电子票', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const page = makeState('pages/attractions/attractions.vue', attractionsDeps(env))
    page.myTickets()
    assert.equal(env.calls.navigate[0], '/pages/orders/orders?tickets=1')
    page.lookupOrderNo = 'TB-ENTRY-1'
    page.latestOrderNo = 'TB-LATEST-1'
    page.openTickets()
    assert.equal(env.calls.navigate[1], '/pages/tickets/tickets?orderNo=TB-ENTRY-1')
    page.lookupOrderNo = ''
    page.openTickets()
    assert.equal(env.calls.navigate[2], '/pages/tickets/tickets?orderNo=TB-LATEST-1')
    page.latestOrderNo = ''
    page.openTickets()
    assert.equal(env.calls.navigate[3], '/pages/tickets/tickets')
    return 'myTickets=orders?tickets=1; openTickets keeps orderNo when present'
  })

  await test('W1-3', 'orders?tickets=1 默认只查 PAID 并进入电子票页', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const calls = []
    const paid = order({ status: 'PAID' })
    const fetchOrders = async (token, group, cursor) => {
      calls.push({ token, group, cursor })
      return {
        statusCode: 200,
        data: {
          items: [{
            orderNo: paid.orderNo, status: 'PAID', totalPriceFen: 16000, usedCount: 0,
            quantity: 2, attractionName: '测试景点', ticketTypeName: '普通票', startsAt: FUTURE_START,
          }],
          nextCursor: null,
        },
      }
    }
    const page = makeState('pages/orders/orders.vue', ordersDeps(env, fetchOrders))
    page.onLoad({ tickets: '1' })
    assert.equal(page.tickets, true)
    assert.equal(env.calls.titles[0], '我的电子票')
    await page.login(v)
    assert.equal(page.filter, 2)
    assert.equal(calls.length, 1)
    assert.equal(calls[0].group, 'PAID')
    assert.equal(calls[0].cursor, null)
    assert.equal(page.items.length, 1)
    assert.equal(page.items[0].total, '¥160.00')
    page.open(paid.orderNo)
    assert.equal(env.calls.navigate.pop(), '/pages/tickets/tickets?orderNo=' + encodeURIComponent(paid.orderNo))
    return 'group=PAID, filter=2, items=1, open=/pages/tickets/tickets'
  })

  await test('W1-4', '普通 orders 入口仍查 ALL 并进入订单详情', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const calls = []
    const paid = order({ status: 'PAID' })
    const fetchOrders = async (token, group, cursor) => {
      calls.push({ group, cursor })
      return {
        statusCode: 200,
        data: {
          items: [{
            orderNo: paid.orderNo, status: 'PAID', totalPriceFen: 16000, usedCount: 0,
            quantity: 2, attractionName: '测试景点', ticketTypeName: '普通票', startsAt: FUTURE_START,
          }],
          nextCursor: null,
        },
      }
    }
    const page = makeState('pages/orders/orders.vue', ordersDeps(env, fetchOrders))
    page.onLoad({})
    assert.equal(page.tickets, false)
    await page.login(v)
    assert.equal(page.filter, 0)
    assert.equal(calls[0].group, 'ALL')
    page.open(paid.orderNo)
    assert.equal(env.calls.navigate.pop(), '/pages/order/order?orderNo=' + encodeURIComponent(paid.orderNo))
    return 'group=ALL, filter=0, open=/pages/order/order'
  })

  // W2: logout / expiry clears private data
  await test('W2-1', 'attractions 退出登录清本地会话与最近订单展示', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const o = order()
    const logoutCalls = []
    const page = makeState('pages/attractions/attractions.vue', attractionsDeps(env, {
      fetchOrder: async () => ({ statusCode: 200, data: o }),
      logout: async (token) => { logoutCalls.push(token); return { statusCode: 204 } },
    }))
    page.viewer = v
    page.lookupOrderNo = o.orderNo
    page.latestOrderNo = o.orderNo
    page.latestOrder = o
    await page.signOut()
    assert.equal(session.loadSession(), null)
    assert.equal(page.viewer, null)
    assert.equal(page.lookupOrderNo, '')
    assert.equal(page.latestOrder, null)
    assert.equal(page.latestOrderNo, '')
    assert.equal(logoutCalls.length, 1)
    return 'session cleared; viewer/lookupOrderNo/latestOrder/latestOrderNo empty'
  })

  await test('W2-2', 'attractions 会话过期后刷新清空私有展示', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    env.uni.setStorageSync('ticket-booking:auth', { ...v, expiresAt: new Date(Date.now() - 1000).toISOString() })
    const o = order()
    const page = makeState('pages/attractions/attractions.vue', attractionsDeps(env))
    page.viewer = v
    page.lookupOrderNo = o.orderNo
    page.latestOrderNo = o.orderNo
    page.latestOrder = o
    page.refreshViewer()
    assert.equal(session.loadSession(), null)
    assert.equal(page.viewer, null)
    assert.equal(page.lookupOrderNo, '')
    assert.equal(page.latestOrder, null)
    assert.equal(page.latestOrderNo, '')
    return 'expired session rejected; private display fields cleared'
  })

  await test('W2-3', 'orders 会话过期 onShow 清空列表与游标', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    let fetchCalls = 0
    const fetchOrders = async () => {
      fetchCalls += 1
      return {
        statusCode: 200,
        data: {
          items: [{
            orderNo: ORDER_NO, status: 'PAID', totalPriceFen: 16000, usedCount: 0,
            quantity: 2, attractionName: '测试景点', ticketTypeName: '普通票', startsAt: FUTURE_START,
          }],
          nextCursor: 'page-2',
        },
      }
    }
    const page = makeState('pages/orders/orders.vue', ordersDeps(env, fetchOrders))
    page.onLoad({})
    await page.login(v)
    assert.equal(page.items.length, 1)
    assert.equal(page.cursor, 'page-2')
    session.clearSession()
    page.onShow()
    await Promise.resolve()
    assert.equal(page.viewer, null)
    assert.equal(page.items.length, 0)
    assert.equal(page.cursor, null)
    assert.equal(fetchCalls, 1)
    return 'items=0, cursor=null, no extra request'
  })

  await test('W2-4', 'orders 请求中会话过期丢弃迟到数据', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    let resolveFetch
    const fetchOrders = () => new Promise((resolve) => { resolveFetch = resolve })
    const page = makeState('pages/orders/orders.vue', ordersDeps(env, fetchOrders))
    page.onLoad({})
    const pending = page.login(v)
    await Promise.resolve()
    session.clearSession()
    resolveFetch({
      statusCode: 200,
      data: {
        items: [{
          orderNo: ORDER_NO, status: 'PAID', totalPriceFen: 16000, usedCount: 0,
          quantity: 2, attractionName: '测试景点', ticketTypeName: '普通票', startsAt: FUTURE_START,
        }],
        nextCursor: 'page-2',
      },
    })
    await pending
    assert.equal(page.items.length, 0)
    assert.equal(page.cursor, null)
    assert.equal(page.viewer, null)
    assert.ok(/登录状态已变化/.test(page.error))
    return 'late rows discarded; error=登录状态已变化，请重新登录。'
  })

  await test('W2-5', 'tickets 会话过期 onShow 清空出票与订单', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const page = makeState('pages/tickets/tickets.vue', ticketsDeps(env))
    page.viewer = v
    page.needsLogin = false
    page.orderNo = ORDER_NO
    page.inputOrderNo = ORDER_NO
    page.issuance = issuance([ticket(1), ticket(2)])
    page.order = order()
    page.status = 'ready'
    session.clearSession()
    page.onShow()
    assert.equal(page.viewer, null)
    assert.equal(page.needsLogin, true)
    assert.equal(page.orderNo, '')
    assert.equal(page.inputOrderNo, '')
    assert.equal(page.status, 'idle')
    assert.equal(page.issuance, null)
    assert.equal(page.order, null)
    return 'issuance/order/orderNo/input cleared; needsLogin=true'
  })

  await test('W2-6', 'tickets 401 清会话与私有数据', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const page = makeState('pages/tickets/tickets.vue', ticketsDeps(env, {
      fetchIssuance: async () => ({ statusCode: 401, data: { code: 'UNAUTHENTICATED' } }),
      fetchOrder: async () => ({ statusCode: 200, data: order() }),
    }))
    page.viewer = v
    page.orderNo = ORDER_NO
    page.inputOrderNo = ORDER_NO
    page.issuance = issuance([ticket(1)])
    page.order = order()
    await page.load()
    assert.equal(session.loadSession(), null)
    assert.equal(page.viewer, null)
    assert.equal(page.needsLogin, true)
    assert.equal(page.issuance, null)
    assert.equal(page.order, null)
    assert.equal(page.status, 'idle')
    assert.equal(page.error, '登录已失效，请重新登录后查询。')
    return '401 clears session and issuance/order'
  })

  await test('W2-7', 'ticket onHide/无会话核对时清票码与矩阵', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const state = { issuance: issuance([ticket(1), ticket(2)]), order: order() }
    const page = makeState('pages/ticket/ticket.vue', ticketDeps(env, state))
    page.onLoad({ orderNo: ORDER_NO, ordinal: '1' })
    await page.verifyWithServer()
    assert.ok(page.matrix)
    assert.ok(page.ticketCode)
    page.onHide()
    assert.equal(page.ticketCode, '')
    assert.equal(page.matrix, null)
    assert.equal(page.nextOrdinal, 0)
    assert.equal(page.verifying, true)
    session.clearSession()
    // 2be69eb 起 verifyWithServer 在 onHide 后直接返回；按真实生命周期回前台触发核对。
    page.onShow()
    for (let i = 0; i < 50 && page.verifying; i += 1) await new Promise((resolve) => setTimeout(resolve, 5))
    assert.equal(page.error, '请返回订单页登录后再查看电子票。')
    assert.equal(page.matrix, null)
    assert.equal(page.ticketCode, '')
    return 'hide clears code/matrix/nextOrdinal; no session blocks'
  })

  await test('W2-8', 'order onShow 会话过期清空订单/出票/退票状态', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const page = orderPage(env)
    page.viewer = v
    page.orderNo = ORDER_NO
    page.order = order()
    page.issuance = issuance([ticket(1)])
    page.refund = { latest: null, history: [] }
    page.refundLatest = { refundNo: 'RF-OLD', status: 'PENDING_REVIEW', attemptNo: 1, appliedAt: CREATED_AT }
    page.attempt = { requestId: 'pay-old', amountFen: 16000 }
    page.status = 'ready'
    page.needsLogin = false
    session.clearSession()
    page.onShow()
    assert.equal(page.viewer, null)
    assert.equal(page.needsLogin, true)
    assert.equal(page.order, null)
    assert.equal(page.issuance, null)
    assert.equal(page.refund, null)
    assert.equal(page.refundLatest, null)
    assert.equal(page.attempt, null)
    return 'order/issuance/refund/refundLatest/attempt all null'
  })

  await test('W2-9', 'order 页面内过期(activeViewer)清空私有字段', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    env.uni.setStorageSync('ticket-booking:auth', { ...v, expiresAt: new Date(Date.now() - 1000).toISOString() })
    const page = orderPage(env)
    page.viewer = { ...v, expiresAt: new Date(Date.now() - 1000).toISOString() }
    page.orderNo = ORDER_NO
    page.order = order()
    page.issuance = issuance([ticket(1)])
    page.refund = { latest: null, history: [] }
    page.refundLatest = { refundNo: 'RF-OLD', status: 'PENDING_REVIEW', attemptNo: 1, appliedAt: CREATED_AT }
    page.attempt = { requestId: 'pay-old', amountFen: 16000 }
    page.status = 'ready'
    page.needsLogin = false
    const current = page.activeViewer()
    assert.equal(current, null)
    assert.equal(page.viewer, null)
    assert.equal(page.needsLogin, true)
    const leftovers = {
      order: page.order !== null,
      issuance: page.issuance !== null,
      refund: page.refund !== null,
      refundLatest: page.refundLatest !== null,
      attempt: page.attempt !== null,
    }
    assert.deepEqual(leftovers, {
      order: false, issuance: false, refund: false, refundLatest: false, attempt: false,
    }, 'in-page expiry left private fields: ' + JSON.stringify(leftovers))
    return 'all private fields cleared in activeViewer expiry'
  })

  await test('W2-10', 'order 页面内过期后换号登录不会闪现旧订单', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    env.uni.setStorageSync('ticket-booking:auth', { ...v, expiresAt: new Date(Date.now() - 1000).toISOString() })
    let resolveOldOrder
    const page = orderPage(env, {
      fetchOrder: (no) => {
        if (no === ORDER_NO) return new Promise((resolve) => { resolveOldOrder = resolve })
        return Promise.resolve({ statusCode: 404, data: { code: 'NOT_FOUND' } })
      },
    })
    page.viewer = { ...v, expiresAt: new Date(Date.now() - 1000).toISOString() }
    page.orderNo = ORDER_NO
    page.order = order()
    page.issuance = issuance([ticket(1)])
    page.refund = { latest: null, history: [] }
    page.refundLatest = { refundNo: 'RF-OLD', status: 'PENDING_REVIEW', attemptNo: 1, appliedAt: CREATED_AT }
    page.attempt = { requestId: 'pay-old', amountFen: 16000 }
    page.status = 'ready'
    page.needsLogin = false
    page.activeViewer()
    const v2 = viewer('bob', 'test-token-b')
    session.saveSession(v2)
    page.onLoggedIn(v2)
    const exposed = page.order !== null && page.status === 'ready' && page.needsLogin === false
    if (typeof resolveOldOrder === 'function') {
      resolveOldOrder({ statusCode: 404, data: { code: 'NOT_FOUND' } })
    }
    await new Promise((resolve) => setTimeout(resolve, 10))
    assert.equal(exposed, false, 'previous account order remains rendered while new account load is pending')
    return 'old order not rendered during re-login load'
  })

  await test('W2-11', 'order 401 清除会话与全部私有字段', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const page = orderPage(env, {
      fetchOrder: async () => ({ statusCode: 401, data: { code: 'UNAUTHENTICATED' } }),
    })
    page.viewer = v
    page.needsLogin = false
    page.orderNo = ORDER_NO
    page.order = order()
    page.issuance = issuance([ticket(1)])
    page.refund = { latest: null, history: [] }
    page.refundLatest = { refundNo: 'RF-OLD', status: 'PENDING_REVIEW', attemptNo: 1, appliedAt: CREATED_AT }
    page.attempt = { requestId: 'pay-old', amountFen: 16000 }
    page.refundAttempt = { requestId: 'refund-old', reason: '旧申请' }
    page.cancelRequestId = 'cancel-old'
    page.status = 'ready'
    page.paying = true
    page.message = '旧消息'
    await page.load()
    assert.equal(session.loadSession(), null)
    assert.equal(page.viewer, null)
    assert.equal(page.needsLogin, true)
    assert.equal(page.order, null)
    assert.equal(page.issuance, null)
    assert.equal(page.refund, null)
    assert.equal(page.refundLatest, null)
    assert.equal(page.attempt, null)
    assert.equal(page.refundAttempt, null)
    assert.equal(page.cancelRequestId, '')
    assert.equal(page.paying, false)
    assert.equal(page.error, '')
    assert.equal(page.message, '登录已失效，请重新登录后继续。')
    assert.equal(page.messageKind, 'warn')
    return '401 -> session cleared; order/issuance/refund/refundLatest/attempt/refundAttempt cleared'
  })

  await test('W2-12', 'order 切账号后旧账号迟到响应不回填', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const va = viewer('alice', 'test-token-a')
    const vb = viewer('bob', 'test-token-b')
    session.saveSession(va)
    let resolveA
    const fetchOrder = (no, token) => {
      if (token === va.token) return new Promise((resolve) => { resolveA = resolve })
      return Promise.resolve({ statusCode: 404, data: { code: 'NOT_FOUND' } })
    }
    const page = orderPage(env, { fetchOrder })
    page.viewer = va
    page.orderNo = ORDER_NO
    page.needsLogin = false
    page.status = 'loading'
    page.order = null
    page.issuance = null
    page.refund = null
    page.refundLatest = null
    page.attempt = null
    const pendingA = page.load()
    await Promise.resolve()
    session.saveSession(vb)
    page.onShow()
    for (let i = 0; i < 50 && page.status !== 'error'; i += 1) await new Promise((resolve) => setTimeout(resolve, 5))
    assert.equal(page.viewer && page.viewer.token, vb.token)
    assert.equal(page.status, 'error')
    assert.ok(page.error.includes('未查到该订单'))
    resolveA({ statusCode: 200, data: order({ attractionName: 'A景点' }) })
    await pendingA
    assert.equal(page.viewer && page.viewer.token, vb.token)
    assert.equal(page.order, null)
    assert.equal(page.status, 'error')
    return 'late A 200 ignored; B 404 state kept'
  })

  await test('W2-13', 'order 旧请求迟到 401 不注销新账号', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const va = viewer('alice', 'test-token-a')
    const vb = viewer('bob', 'test-token-b')
    session.saveSession(va)
    let resolveA
    const fetchOrder = (no, token) => {
      if (token === va.token) return new Promise((resolve) => { resolveA = resolve })
      return Promise.resolve({ statusCode: 200, data: order({ attractionName: 'B景点' }) })
    }
    const page = orderPage(env, { fetchOrder })
    page.viewer = va
    page.orderNo = ORDER_NO
    page.needsLogin = false
    page.status = 'loading'
    page.order = null
    page.issuance = null
    page.refund = null
    page.refundLatest = null
    page.attempt = null
    const pendingA = page.load()
    await Promise.resolve()
    session.saveSession(vb)
    page.onShow()
    for (let i = 0; i < 50 && page.status !== 'ready'; i += 1) await new Promise((resolve) => setTimeout(resolve, 5))
    assert.equal(page.status, 'ready')
    assert.equal(page.order && page.order.attractionName, 'B景点')
    assert.equal(page.viewer && page.viewer.token, vb.token)
    resolveA({ statusCode: 401, data: { code: 'UNAUTHENTICATED' } })
    await pendingA
    assert.ok(session.loadSession())
    assert.equal(session.loadSession().token, vb.token)
    assert.equal(page.viewer && page.viewer.token, vb.token)
    assert.equal(page.needsLogin, false)
    assert.equal(page.status, 'ready')
    assert.equal(page.order && page.order.attractionName, 'B景点')
    return 'late A 401 ignored; B session and order intact'
  })

  await test('W2-14', 'order onShow 切账号立即清空旧私有字段', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const va = viewer('alice', 'test-token-a')
    const vb = viewer('bob', 'test-token-b')
    let resolveB
    const page = orderPage(env, {
      fetchOrder: (no, token) => {
        if (token === vb.token) return new Promise((resolve) => { resolveB = resolve })
        return Promise.resolve({ statusCode: 404, data: { code: 'NOT_FOUND' } })
      },
    })
    page.viewer = va
    page.needsLogin = false
    page.orderNo = ORDER_NO
    page.order = order()
    page.issuance = issuance([ticket(1)])
    page.refund = { latest: null, history: [] }
    page.refundLatest = { refundNo: 'RF-OLD', status: 'PENDING_REVIEW', attemptNo: 1, appliedAt: CREATED_AT }
    page.attempt = { requestId: 'pay-old', amountFen: 16000 }
    page.refundAttempt = { requestId: 'refund-old', reason: '旧申请' }
    page.status = 'ready'
    session.saveSession(vb)
    page.onShow()
    assert.equal(page.viewer && page.viewer.token, vb.token)
    assert.equal(page.needsLogin, false)
    assert.equal(page.order, null)
    assert.equal(page.issuance, null)
    assert.equal(page.refund, null)
    assert.equal(page.refundLatest, null)
    assert.equal(page.attempt, null)
    assert.equal(page.refundAttempt, null)
    assert.equal(page.status, 'loading')
    if (typeof resolveB === 'function') resolveB({ statusCode: 404, data: { code: 'NOT_FOUND' } })
    await new Promise((resolve) => setTimeout(resolve, 10))
    return 'switch to B clears private fields immediately, status=loading'
  })

  // W3: production hides debug
  await test('W3-1', 'index/attractions/order 的 debug 仅 development 为真', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const deps = {
      SESSION_CODE: 'DEMO-AM-001',
      beijingToday: () => TODAY,
      beijingDateTime: booking.beijingDateTime,
      money: booking.money,
      refundStatusText: contracts.refundStatusText,
      BookingPanel: {},
      StateCard: {},
      TicketList: {},
      LoginForm: {},
    }
    for (const rel of ['pages/index/index.vue', 'pages/attractions/attractions.vue', 'pages/order/order.vue']) {
      const prod = makeState(rel, deps, { process: { env: { NODE_ENV: 'production' } } })
      const dev = makeState(rel, deps, { process: { env: { NODE_ENV: 'development' } } })
      assert.equal(prod.debug, false, rel + ' production debug should be false')
      assert.equal(dev.debug, true, rel + ' development debug should be true')
    }
    return 'production debug=false, development debug=true (3 pages)'
  })

  await test('W3-2', '调试块在模板中带 v-if=debug 守卫', async () => {
    const index = readPage('pages/index/index.vue').split('<template>')[1].split('</template>')[0]
    const attractions = readPage('pages/attractions/attractions.vue').split('<template>')[1].split('</template>')[0]
    const order = readPage('pages/order/order.vue').split('<template>')[1].split('</template>')[0]
    assert.ok((index.match(/v-if="debug"/g) || []).length >= 3, 'index debug guards')
    assert.ok((attractions.match(/v-if="debug"/g) || []).length >= 1, 'attractions debug guard')
    assert.ok(order.includes('v-if="usable && debug"'), 'order replay debug guard')
    return 'template guards present (not rendered in Node)'
  })

  // W4: next unused ticket / frozen copy
  await test('W4-1', '同单下一张未用跳过已用并回绕；可用时可复制', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const state = {
      issuance: issuance([
        ticket(1),
        ticket(2, { status: 'USED', canDisplayCode: false }),
        ticket(3),
      ]),
      // 2be69eb 的单票页会核对 tickets.length === order.quantity 且 payment.amountFen === totalPriceFen。
      order: order({ quantity: 3, totalPriceFen: 24000 }),
    }
    const page = makeState('pages/ticket/ticket.vue', ticketDeps(env, state))
    page.onLoad({ orderNo: ORDER_NO, ordinal: '1' })
    await page.verifyWithServer()
    assert.equal(page.blocked, false)
    assert.equal(page.nextOrdinal, 3)
    assert.equal(env.calls.clipboard.length, 0)
    page.copyCode()
    assert.equal(env.calls.clipboard.length, 1)
    assert.equal(env.calls.clipboard[0], page.ticketCode)
    page.switchTicket()
    for (let i = 0; i < 50 && page.verifying; i += 1) await new Promise((resolve) => setTimeout(resolve, 5))
    assert.equal(page.ordinal, 3)
    assert.equal(page.blocked, false)
    assert.equal(page.nextOrdinal, 1)
    assert.ok(/03$/.test(page.ticketCode))
    assert.equal(page.nextOrdinal === 2, false, 'USED ticket must not be offered as next')
    return '1 -> 3 -> 1; used ticket 2 skipped; clipboard 1 call'
  })

  await test('W4-2', '退票冻结后不显示票码且不能复制', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const state = {
      issuance: issuance([ticket(1), ticket(2)]),
      order: order({ status: 'REFUND_REVIEWING' }),
    }
    const page = makeState('pages/ticket/ticket.vue', ticketDeps(env, state))
    page.onLoad({ orderNo: ORDER_NO, ordinal: '1' })
    await page.verifyWithServer()
    assert.equal(page.useState, 'REFUND_FROZEN')
    assert.equal(page.blocked, true)
    assert.equal(page.blockedShort, '退票办理中')
    assert.equal(page.matrix, null)
    assert.equal(page.ticketCode, '')
    page.copyCode()
    assert.equal(env.calls.clipboard.length, 0)
    return 'blocked=退票办理中; matrix/code empty; clipboard unchanged'
  })

  // W5: cancel (simulated network)
  await test('W5-1', '取消确认框点“暂不取消”不发请求', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    env.setModalConfirm(false)
    let cancelCalls = 0
    const page = orderPage(env, {
      cancelOrder: async () => { cancelCalls += 1; return { statusCode: 500, data: {} } },
    })
    page.viewer = v
    page.orderNo = ORDER_NO
    page.order = order({ status: 'PENDING_PAYMENT', canPay: true })
    page.status = 'ready'
    await page.cancelOrder()
    assert.equal(env.calls.modals[0], '取消订单')
    assert.equal(cancelCalls, 0)
    assert.equal(page.cancelling, false)
    return 'modal cancel -> cancellations=0'
  })

  await test('W5-2', '取消成功关闭订单并展示关闭原因', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    env.setModalConfirm(true)
    const calls = []
    const page = orderPage(env, {
      cancelOrder: async (orderNo, requestId, token) => {
        calls.push({ orderNo, requestId, token })
        return { statusCode: 200, data: closedOrder() }
      },
      fetchOrder: async () => ({ statusCode: 200, data: closedOrder() }),
    })
    page.viewer = v
    page.orderNo = ORDER_NO
    page.order = order({ status: 'PENDING_PAYMENT', canPay: true })
    page.status = 'ready'
    await page.cancelOrder()
    assert.equal(calls.length, 1)
    assert.ok(/^cancel-/.test(calls[0].requestId))
    assert.equal(page.order.status, 'CLOSED')
    assert.equal(page.cancelVerifyNeeded, false)
    assert.equal(page.messageKind, 'ok')
    assert.ok(page.message.includes('订单已关闭：游客主动取消'))
    return 'HTTP 200 CLOSED; message includes 游客主动取消; requestId=cancel-*'
  })

  await test('W5-3', '取消遇 5xx 先查单，仍待支付时复用同一请求号重试', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    env.setModalConfirm(true)
    const ids = []
    let cancelCount = 0
    const pending = order({ status: 'PENDING_PAYMENT', canPay: true })
    const page = orderPage(env, {
      cancelOrder: async (orderNo, requestId) => {
        ids.push(requestId)
        cancelCount += 1
        return cancelCount === 1
          ? { statusCode: 500, data: {} }
          : { statusCode: 200, data: closedOrder() }
      },
      fetchOrder: async () => ({ statusCode: 200, data: pending }),
    })
    page.viewer = v
    page.orderNo = ORDER_NO
    page.order = pending
    page.status = 'ready'
    await page.cancelOrder()
    assert.equal(cancelCount, 2)
    assert.equal(ids.length, 2)
    assert.equal(ids[0], ids[1])
    assert.equal(page.order.status, 'CLOSED')
    assert.equal(page.cancelVerifyNeeded, false)
    return '5xx -> fetch PENDING -> retry same requestId -> CLOSED'
  })

  // W6: refund failure recovery / rejection display (simulated network)
  await test('W6-1', '驳回后恢复已支付、清未知申请、展示驳回原因与历史', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const page = orderPage(env, {
      fetchRefund: async () => ({ statusCode: 200, data: rejectedProgress() }),
    })
    page.viewer = v
    page.orderNo = ORDER_NO
    page.order = order({ status: 'REFUND_REVIEWING' })
    page.issuance = issuance([ticket(1), ticket(2)])
    page.status = 'ready'
    page.refundAttempt = { requestId: 'refund-old', reason: '旧申请' }
    page.refundVerifyNeeded = true
    await page.loadRefundProgress(false)
    assert.equal(page.order.status, 'PAID')
    assert.equal(page.useState, 'USABLE')
    assert.equal(page.refundLatest.status, 'REJECTED')
    assert.equal(page.refund.history.length, 1)
    assert.equal(page.refundAttempt, null)
    assert.equal(page.refundVerifyNeeded, false)
    assert.equal(page.refundEligible, true)
    assert.equal(page.canApplyRefund, true)
    assert.equal(page.refundOutcome.kind, 'warn')
    assert.equal(page.refundOutcome.title, '退票申请已驳回，订单恢复为已支付')
    assert.ok(page.refundOutcome.detail.includes('资料不符'))
    assert.ok(page.refundOutcome.detail.includes(booking.beijingDateTimeFull(REJECT_REVIEWED_AT)))
    return 'PAID/USABLE restored; outcome shows 资料不符 + time; history=1; retry allowed'
  })

  await test('W6-2', '退款执行失败后恢复已支付、展示 REFUND_FAILED 原因', async () => {
    const env = makeEnv()
    global.uni = env.uni
    const v = viewer('alice')
    session.saveSession(v)
    const page = orderPage(env, {
      fetchRefund: async () => ({ statusCode: 200, data: failedProgress() }),
    })
    page.viewer = v
    page.orderNo = ORDER_NO
    page.order = order({ status: 'REFUNDING' })
    page.issuance = issuance([ticket(1), ticket(2)])
    page.status = 'ready'
    page.refundAttempt = { requestId: 'refund-old', reason: '旧申请' }
    page.refundVerifyNeeded = true
    await page.loadRefundProgress(false)
    assert.equal(page.order.status, 'PAID')
    assert.equal(page.useState, 'USABLE')
    assert.equal(page.refundLatest.status, 'FAILED')
    assert.equal(page.refundAttempt, null)
    assert.equal(page.refundVerifyNeeded, false)
    assert.equal(page.refundEligible, true)
    assert.equal(page.canApplyRefund, true)
    assert.equal(page.refundOutcome.kind, 'error')
    assert.equal(page.refundOutcome.title, '退款处理失败，订单恢复为已支付')
    assert.ok(page.refundOutcome.detail.includes('模拟退款渠道失败'))
    assert.ok(page.refundOutcome.detail.includes('票码已恢复可用'))
    return 'PAID/USABLE restored; outcome shows 模拟退款渠道失败; retry allowed'
  })

  await test('W6-3', '生产模板包含退票申请记录（历史）卡片', async () => {
    const source = readPage('pages/order/order.vue')
    const template = source.split('<template>')[1].split('</template>')[0]
    assert.ok(template.includes('v-if="refund && refund.history && refund.history.length"'), 'history card condition')
    assert.ok(template.includes('退票申请记录'), 'history card title')
    assert.ok(template.includes('v-for="item in refund.history"'), 'history list loop')
    assert.ok(template.includes('item.attemptNo'), 'attemptNo displayed')
    assert.ok(template.includes('refundStatusText(item.status)'), 'status text displayed')
    assert.ok(template.includes('item.refundNo'), 'refundNo displayed')
    assert.ok(template.includes('item.applyReason'), 'applyReason displayed')
    const start = template.indexOf('v-if="refund && refund.history')
    const end = template.indexOf('class="card message"', start)
    assert.ok(start >= 0 && end > start, 'history card block bounds')
    assert.equal(template.slice(start, end).includes('debug'), false, 'history card must not be debug-gated')
    assert.ok(source.includes('refundStatusText,'), 'refundStatusText method available to template')
    return 'template has unconditional refund.history card; fields attemptNo/status/refundNo/applyReason'
  })

  const failed = results.filter((item) => !item.ok)
  log(`# SUMMARY total=${results.length} passed=${results.length - failed.length} failed=${failed.length}`)
  if (failed.length) log('# FAILED_IDS ' + failed.map((item) => item.id).join(','))
  process.exitCode = failed.length ? 1 : 0
}

main().catch((error) => {
  console.error('FATAL ' + (error && error.stack ? error.stack : String(error)))
  process.exitCode = 2
})
