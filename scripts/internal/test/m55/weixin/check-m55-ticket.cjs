'use strict'

/*
 * M5.5 微信“电子票展示与连续出示”逻辑回归（正式测试脚本，不是业务代码）。
 *
 * 做法：读取仓库 weixing/src 下真实页面 <script> 和真实共享模块（contracts / booking /
 * session-store / qr），在 Node VM 中执行；只注入假时钟、假定时器、假 uni 和可控网络。
 * 不连接后端、不写数据库、不调用微信开发者工具、不安装依赖、不修改仓库任何文件。
 *
 * 约束：
 *  - 所有票码、订单号、用户名均为合成值，脚本不会打印完整票码。
 *  - 页面处理函数优先从 <template> 的 @tap/@retry 绑定解析；解析不到时才回退到现有方法名，
 *    回退会写进“备注”，用于实现冻结后核对。
 *  - 基线或开发中的实现缺少可选入口时，用例以 SKIP 报告，不当作缺陷；只有明确的契约
 *    违背才 FAIL。服务端是否拒绝核销不在本脚本证明范围（见 计划.md 的 XT-M05）。
 *
 * 用法：
 *   node check-m55-ticket.cjs                    # 运行全部自动用例
 *   node check-m55-ticket.cjs --case XT-20       # 只跑一个；可重复或用逗号
 *   node check-m55-ticket.cjs --list             # 列出用例（含人工项）
 *   node check-m55-ticket.cjs --out "草稿/M5.5/<批次>/weixin/xx.json" # 只写仓库草稿内的新文件，拒绝覆盖
 *   node check-m55-ticket.cjs --strict           # SKIP 也视为非零退出
 * 退出码：0 全部通过（允许 SKIP）；1 有 FAIL（--strict 时 SKIP 也算）；2 环境/参数错误。
 *
 * 仓库根默认按本脚本位置向上五级推算（scripts/internal/test/m55/weixin → 仓库根）；也可用环境变量 TICKET_M55_REPO 指定。
 * 不传 --out 时只输出控制台；--out 必须位于仓库草稿目录内，且不会删除或覆盖已有证据。
 */

const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const assert = require('node:assert/strict')
const { pathToFileURL } = require('node:url')

const HERE = __dirname
const REPO = process.env.TICKET_M55_REPO
  ? path.resolve(process.env.TICKET_M55_REPO)
  : path.resolve(HERE, '..', '..', '..', '..', '..')
const WX = path.join(REPO, 'weixing', 'src')
const DRAFT_ROOT = path.join(REPO, '草稿')
const ORIGIN = 'http://127.0.0.1:8080'
const MINUTE = 60 * 1000
const HOUR = 60 * MINUTE
const DAY = 24 * HOUR
// 固定假时钟起点，保证每次运行结果可重复（2026-12-20 10:00:00 北京时间）。
const T0 = Date.parse('2026-12-20T10:00:00+08:00')
const ORDER_NO = 'TB-M55TEST00000000000000000000001'
const TICKET_REL = 'pages/ticket/ticket.vue'
const TICKETS_REL = 'pages/tickets/tickets.vue'
const LIST_REL = 'components/TicketList.vue'

const realSetImmediate = setImmediate

class Skip extends Error {}

// ---------------------------------------------------------------------------
// 用例台账（与 计划.md 的 XT 编号一一对应）
// ---------------------------------------------------------------------------
const CASES = [
  { id: 'XT-01', kind: 'auto', title: '第 1 张正常出示：票码/二维码/下一张/无自动复制' },
  { id: 'XT-02', kind: 'auto', title: '下一张未用：跳过已用并回绕' },
  { id: 'XT-03', kind: 'auto', title: '按序号切换：列表只传订单号+票序，打开第 2 张显示第 2 张' },
  { id: 'XT-04', kind: 'auto', title: '前后切换：上一张按钮或票序标签，含已用票阻塞态' },
  { id: 'XT-05', kind: 'auto', title: '已核销进度：0/2→1/2→2/2，已用票入口关闭' },
  { id: 'XT-06', kind: 'auto', title: 'onHide：立即遮蔽、清计时、复制禁用' },
  { id: 'XT-07', kind: 'auto', title: 'onShow：先遮蔽再重查，旧显示不得保留' },
  { id: 'XT-08', kind: 'auto', title: '隐藏后旧请求迟到：不得回填或重新显示' },
  { id: 'XT-09', kind: 'auto', title: '切换账号后旧账号迟到响应：不得回填旧票码' },
  { id: 'XT-10', kind: 'auto', title: '退出登录后 onShow：清展示、不发请求、复制禁用' },
  { id: 'XT-11', kind: 'auto', title: '旧账号迟到 401：不得注销新会话或覆盖新状态' },
  { id: 'XT-12', kind: 'auto', title: '仅暂停销售：已购票照常出示与复制' },
  { id: 'XT-13', kind: 'auto', title: '尚未开场且未闭园：可预览并标注入园时段' },
  { id: 'XT-14', kind: 'auto', title: '当前临时闭园：隐藏票码/二维码，标恢复时间，可重新核对' },
  { id: 'XT-15', kind: 'auto', title: '已过期：场次结束或 canDisplayCode=false 均隐藏' },
  { id: 'XT-16', kind: 'auto', title: '已核销/作废/已退款：隐藏票码并区分文案' },
  { id: 'XT-17', kind: 'auto', title: '退票冻结（REFUND_REVIEWING/REFUNDING）：隐藏票码' },
  { id: 'XT-18', kind: 'auto', title: '订单读不到/状态未知/出票格式异常：失败关闭' },
  { id: 'XT-19', kind: 'auto', title: '30 秒复核：30 秒内至少一次，连续两个周期' },
  { id: 'XT-20', kind: 'auto', title: 'nextBoundaryAt 边界：不提前、边界后 1 秒内触发；已过边界 1 秒内触发' },
  { id: 'XT-21', kind: 'auto', title: 'nextBoundaryAt 早于 30 秒时按边界复核' },
  { id: 'XT-22', kind: 'auto', title: '慢响应：核对期间保持隐藏/禁复制，返回后恢复' },
  { id: 'XT-23', kind: 'auto', title: '错误响应：500/401/数据异常/网络失败均隐藏，可重试，无密集自动重试' },
  { id: 'XT-24', kind: 'auto', title: '乱序响应：旧的成功快照不得覆盖新的已核销状态' },
  { id: 'XT-25', kind: 'auto', title: '电子票列表：隐藏遮蔽、回前台重查、切号清空、迟到不回填、401 清会话' },
  { id: 'XT-26', kind: 'auto', title: '复制门禁：仅正常展示且用户点击时写入剪贴板' },
  { id: 'XT-27', kind: 'auto', title: '二维码绘制：本地 canvas 绘制、内容为票码、阻塞不绘制、重绘不联网' },
  { id: 'XT-28', kind: 'auto', title: '票码不落持久缓存/URL/请求/日志' },
  { id: 'XT-29', kind: 'auto', title: '展示页不发起核销写请求（静态检查）' },
  { id: 'XT-30', kind: 'auto', title: '停留期间远端核销：30 秒复核发现已用并立即遮蔽' },
  { id: 'XT-31', kind: 'auto', title: '模板层门禁：阻塞分支不含票码/画布，正常分支才展示' },
  { id: 'XT-32', kind: 'auto', title: '网络断开/恢复：offline 立即清码清计时禁复制，迟到响应不回填，online 重查恢复' },
  { id: 'XT-33', kind: 'auto', title: '网络监听生命周期：onShow 注册，onHide/onUnload 解绑，再 onShow 重新注册' },
  { id: 'XT-34', kind: 'auto', title: '旧画布：已用/冻结/闭园重查不重绘；恢复/换票后重绘且旧矩阵无残留' },
  { id: 'XT-35', kind: 'auto', title: '逐票切换重查：先清旧码再请求，等待期间不可复制，返回后显示新票' },
  { id: 'XT-M01', kind: 'manual', title: 'T10 实扫：真实手机亮码+电脑摄像头两次，仅两笔核销' },
  { id: 'XT-M02', kind: 'manual', title: '真机预览与真实渲染（开发者工具导入/真机）' },
  { id: 'XT-M03', kind: 'manual', title: '真机弱网、切后台/回前台、锁屏恢复' },
  { id: 'XT-M04', kind: 'manual', title: '摄像头权限拒绝/多码/设备占用/退出释放与手输、导图并列' },
  { id: 'XT-M05', kind: 'manual', title: '服务端仍拒绝核销：已用/闭园/过期/旧截图/旧客户端，真实 checker 接口' },
  { id: 'XT-M06', kind: 'manual', title: '核销后台端与微信端进度 1/2→2/2 同步；复扫不新增凭证' },
  { id: 'XT-M07', kind: 'manual', title: '构建产物真实 WXML/WXSS/canvas 渲染与构建校验' },
]

const ACTION_SPECS = {
  next: { label: '下一张', pattern: /下一张/, fallback: ['switchTicket'] },
  prev: { label: '上一张', pattern: /上一张|前一张/, fallback: ['prevTicket', 'previousTicket', 'switchToPreviousTicket'] },
  copy: { label: '复制', pattern: /复制票码|复制/, fallback: ['copyCode'] },
  retry: { label: '重新核对', pattern: /重新核对|重新查询|重试/, fallback: ['verifyWithServer'] },
  redraw: { label: '重新绘制', pattern: /重新绘制/, fallback: ['renderQr'] },
}

// ---------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------
function beijingIso(ms) {
  const shifted = new Date(ms + 8 * HOUR)
  const pad = (value) => String(value).padStart(2, '0')
  return shifted.getUTCFullYear() + '-' + pad(shifted.getUTCMonth() + 1) + '-' + pad(shifted.getUTCDate()) +
    'T' + pad(shifted.getUTCHours()) + ':' + pad(shifted.getUTCMinutes()) + ':' + pad(shifted.getUTCSeconds()) + '+08:00'
}

function ticketCode(ordinal) {
  // 客户端已按 ET-<32 位十六进制> 校验票码；夹具也必须满足同一格式，不能用测试前缀绕过正规校验。
  return 'ET-' + String(ordinal).padStart(32, '0')
}

function maskCode(value) {
  if (!value) return '无'
  const text = String(value)
  return text.length <= 4 ? '****' : '…' + text.slice(-4)
}

function clone(value) {
  return value === undefined ? undefined : JSON.parse(JSON.stringify(value))
}

function makeTicket(ordinal, overrides = {}) {
  return {
    ticketCode: ticketCode(ordinal),
    status: 'UNUSED',
    attractionName: '青岚山测试景点',
    startsAt: beijingIso(T0 - 30 * MINUTE),
    endsAt: beijingIso(T0 + 2 * HOUR),
    ordinal,
    canDisplayCode: true,
    canRedeem: true,
    redeemReason: null,
    nextBoundaryAt: beijingIso(T0 + DAY),
    ...overrides,
  }
}

function usedTicket(ordinal) {
  return makeTicket(ordinal, { status: 'USED', canDisplayCode: false, canRedeem: false })
}

function closedTicket(ordinal) {
  return makeTicket(ordinal, {
    canDisplayCode: false,
    canRedeem: false,
    redeemReason: 'TEMPORARY_CLOSURE',
    closureStartsAt: beijingIso(T0 - 10 * MINUTE),
    closureEndsAt: beijingIso(T0 + 30 * MINUTE),
    nextBoundaryAt: beijingIso(T0 + 30 * MINUTE),
  })
}

function makeOrder(overrides = {}) {
  return {
    orderNo: ORDER_NO,
    requestId: 'req-m55-test-1',
    status: 'PAID',
    sessionCode: 'M55-TEST-01',
    attractionName: '青岚山测试景点',
    ticketTypeCode: 'ADULT',
    ticketTypeName: '普通票',
    startsAt: beijingIso(T0 - 30 * MINUTE),
    endsAt: beijingIso(T0 + 2 * HOUR),
    salesCutoffAt: beijingIso(T0 - 2 * HOUR),
    createdAt: beijingIso(T0 - DAY),
    payDeadlineAt: beijingIso(T0 - DAY + 15 * MINUTE),
    refundRule: '开场前且全部未核销可整单全额退',
    quantity: 2,
    unitPriceFen: 8000,
    totalPriceFen: 16000,
    refundPolicy: { code: 'FULL_REFUND_BEFORE_START' },
    ...overrides,
  }
}

function makeIssuance(tickets, orderNo = ORDER_NO) {
  return {
    orderNo,
    issuedTicketCount: tickets.length,
    payment: {
      paymentNo: 'PAY-M55-TEST-1',
      status: 'SUCCEEDED',
      amountFen: tickets.length * 8000,
      paidAt: beijingIso(T0 - DAY),
    },
    tickets,
  }
}

function ok(data) {
  return { statusCode: 200, data }
}

function err(statusCode, code = 'ERROR', detail = '') {
  return { statusCode, data: { code, detail } }
}

// ---------------------------------------------------------------------------
// 假时钟 + 假定时器
// ---------------------------------------------------------------------------
function createClock(startMs) {
  let current = startMs
  let nextId = 0
  const timers = new Map()
  const clock = {
    errors: [],
    now() { return current },
    set(ms) { current = ms },
    clearAll() { timers.clear() },
    pendingCount() { return timers.size },
    pending() { return [...timers.values()].map((t) => ({ id: t.id, due: t.due, delay: t.delay, interval: t.interval })) },
    setTimeout(fn, delay, ...args) { return schedule('timeout', fn, delay, args) },
    clearTimeout(id) { timers.delete(id) },
    setInterval(fn, delay, ...args) { return schedule('interval', fn, delay, args) },
    clearInterval(id) { timers.delete(id) },
    advance(ms) {
      const target = current + Math.max(0, Number(ms) || 0)
      let fired = 0
      for (;;) {
        let next = null
        for (const timer of timers.values()) {
          if (timer.due > target) continue
          if (!next || timer.due < next.due || (timer.due === next.due && timer.id < next.id)) next = timer
        }
        if (!next) break
        current = next.due
        if (next.interval) next.due = current + next.delay
        else timers.delete(next.id)
        fired += 1
        if (fired > 5000) throw new Error('假时钟检测到定时器失控（同一时间窗触发超过 5000 次）')
        try {
          const out = next.fn.apply(undefined, next.args)
          if (out && typeof out.then === 'function') out.catch((error) => clock.errors.push(error))
        } catch (error) {
          clock.errors.push(error)
        }
      }
      current = target
    },
  }

  function schedule(kind, fn, delay, args) {
    const base = Number.isFinite(Number(delay)) ? Math.max(0, Number(delay)) : 0
    const wait = kind === 'interval' ? Math.max(1, base) : base
    const id = ++nextId
    timers.set(id, { id, fn, args, delay: wait, due: current + wait, interval: kind === 'interval' })
    return id
  }

  return clock
}

function makeFakeDate(clock) {
  return class FakeDate extends Date {
    constructor(...args) {
      if (args.length === 0) super(clock.now())
      else super(...args)
    }
    static now() { return clock.now() }
  }
}

async function settle(turns = 20) {
  for (let index = 0; index < turns; index += 1) {
    await new Promise((resolve) => realSetImmediate(resolve))
  }
}

async function advance(ctx, ms) {
  ctx.clock.advance(ms)
  await settle()
}

// ---------------------------------------------------------------------------
// 假 uni / 存储 / 剪贴板 / 画布
// ---------------------------------------------------------------------------
function createCanvasRecorder() {
  // 逻辑画布 300x300 的持久模型：每次 fillRect 都落到同一张位图，模拟真实 canvas
  // 在一次渲染结束后仍保留旧像素；每次取上下文视为一次新的“渲染会话”。
  const SIZE = 300
  const WHITE = 0
  const BLACK = 1
  const OTHER = 2
  const recorder = {
    size: SIZE,
    rects: [],
    contexts: 0,
    draws: 0,
    sessions: [],
    raster: new Uint8Array(SIZE * SIZE),
    node: null,
  }

  function colorOf(fill) {
    const text = String(fill || '')
    if (/fff|white/i.test(text)) return WHITE
    if (/000|black/i.test(text)) return BLACK
    return OTHER
  }

  function paint(x, y, w, h, fill) {
    const color = colorOf(fill)
    const left = Math.max(0, Math.floor(x))
    const top = Math.max(0, Math.floor(y))
    const right = Math.min(SIZE, Math.ceil(x + w))
    const bottom = Math.min(SIZE, Math.ceil(y + h))
    for (let row = top; row < bottom; row += 1) {
      for (let col = left; col < right; col += 1) recorder.raster[row * SIZE + col] = color
    }
  }

  function applyOps(target, ops) {
    for (const op of ops) {
      const color = colorOf(op.fill)
      const left = Math.max(0, Math.floor(op.x))
      const top = Math.max(0, Math.floor(op.y))
      const right = Math.min(SIZE, Math.ceil(op.x + op.w))
      const bottom = Math.min(SIZE, Math.ceil(op.y + op.h))
      for (let row = top; row < bottom; row += 1) {
        for (let col = left; col < right; col += 1) target[row * SIZE + col] = color
      }
    }
    return target
  }

  function equalRaster(left, right) {
    for (let index = 0; index < left.length; index += 1) {
      if (left[index] !== right[index]) return false
    }
    return true
  }

  function newContext() {
    recorder.contexts += 1
    const session = { index: recorder.sessions.length + 1, ops: [] }
    recorder.sessions.push(session)
    let currentPath = null
    const record = (x, y, w, h, fill) => {
      const op = { x, y, w, h, fill: String(fill) }
      recorder.rects.push(op)
      session.ops.push(op)
      paint(x, y, w, h, op.fill)
    }
    return {
      fillStyle: '#000000',
      setFillStyle(color) { this.fillStyle = String(color) },
      fillRect(x, y, w, h) { record(x, y, w, h, this.fillStyle) },
      clearRect(x, y, w, h) { record(x, y, w, h, '#ffffff') },
      rect(x, y, w, h) { currentPath = { x, y, w, h } },
      fill() {
        if (currentPath) record(currentPath.x, currentPath.y, currentPath.w, currentPath.h, this.fillStyle)
        currentPath = null
      },
      beginPath() {}, closePath() {}, save() {}, restore() {}, scale() {}, translate() {},
      draw() { recorder.draws += 1 },
    }
  }

  recorder.node = { width: 0, height: 0, getContext() { return newContext() } }
  recorder.getContext = newContext
  recorder.lastSession = () => recorder.sessions[recorder.sessions.length - 1] || null
  // 把最近一次渲染的操作单独重放到空白画布，与持久位图比较：
  // 相等说明旧内容已被本次渲染完整覆盖，没有旧矩阵残留。
  recorder.lastRenderSelfContained = () => {
    const session = recorder.lastSession()
    if (!session || !session.ops.length) return false
    const replay = applyOps(new Uint8Array(SIZE * SIZE), session.ops)
    return equalRaster(replay, recorder.raster)
  }
  recorder.rasterChecksum = () => {
    let hash = 2166136261
    for (let index = 0; index < recorder.raster.length; index += 1) {
      hash ^= recorder.raster[index]
      hash = Math.imul(hash, 16777619)
    }
    return (hash >>> 0).toString(16)
  }
  recorder.replayLastOnBlank = () => {
    const session = recorder.lastSession()
    return session ? applyOps(new Uint8Array(SIZE * SIZE), session.ops) : new Uint8Array(SIZE * SIZE)
  }
  return recorder
}

function createEnv(clock) {
  const store = new Map()
  const canvas = createCanvasRecorder()
  const consoleLines = []
  const calls = {
    navigate: [], titles: [], toasts: [], modals: [], clipboard: [],
    storageWrites: [], storageRemoves: [], requests: [],
    networkOn: 0, networkOff: 0,
  }
  const networkListeners = new Set()
  let networkConnected = true
  function emitNetwork(isConnected) {
    networkConnected = isConnected !== false
    for (const listener of [...networkListeners]) {
      listener({ isConnected: networkConnected, networkType: networkConnected ? 'wifi' : 'none' })
    }
  }

  const uni = {
    getStorageSync(key) { return store.has(key) ? clone(store.get(key)) : '' },
    setStorageSync(key, value) {
      calls.storageWrites.push({ key, value: clone(value) })
      store.set(key, clone(value))
    },
    removeStorageSync(key) { calls.storageRemoves.push(key); store.delete(key) },
    navigateTo(options) { calls.navigate.push(options && options.url) },
    navigateBack() { calls.navigate.push('back') },
    redirectTo(options) { calls.navigate.push(options && options.url) },
    reLaunch(options) { calls.navigate.push(options && options.url) },
    switchTab(options) { calls.navigate.push(options && options.url) },
    setNavigationBarTitle(options) { calls.titles.push(options && options.title) },
    showToast(options) { calls.toasts.push(options && options.title) },
    showModal(options) {
      calls.modals.push(options && options.title)
      if (options && typeof options.success === 'function') options.success({ confirm: true, cancel: false })
    },
    setClipboardData(options) {
      calls.clipboard.push(options && options.data)
      if (options && typeof options.success === 'function') options.success({})
    },
    stopPullDownRefresh() {},
    onNetworkStatusChange(listener) {
      if (typeof listener !== 'function') return
      networkListeners.add(listener)
      calls.networkOn += 1
    },
    offNetworkStatusChange(listener) {
      if (networkListeners.delete(listener)) calls.networkOff += 1
    },
    getNetworkType(options) {
      if (options && typeof options.success === 'function') {
        options.success({ networkType: networkConnected ? 'wifi' : 'none' })
      }
    },
    getSystemInfoSync() { return { pixelRatio: 2 } },
    upx2px(value) { return value },
    createSelectorQuery() {
      const query = {
        select() { return query },
        selectAll() { return query },
        fields() { return query },
        in() { return query },
        boundingClientRect() { return query },
        exec(callback) {
          if (typeof callback === 'function') callback([{ width: 300, height: 300, node: canvas.node }])
          return query
        },
      }
      return query
    },
    createCanvasContext() { return canvas.getContext() },
    request(options) {
      calls.requests.push({ url: options && options.url, method: options && options.method, data: options && options.data })
      throw new Error('测试不提供 uni.request：页面应通过注入的 fetchIssuance/fetchOrder 访问网络')
    },
  }

  function snapshot() {
    const out = {}
    for (const [key, value] of store) out[key] = clone(value)
    return out
  }

  return {
    store, calls, uni, canvas, consoleLines, snapshot,
    emitNetwork,
    listenerCount: () => networkListeners.size,
  }
}

function createConsoleSink(env) {
  const push = (level) => (...args) => {
    const line = args.map((arg) => {
      if (typeof arg === 'string') return arg
      try { return JSON.stringify(arg) } catch (error) { return String(arg) }
    }).join(' ')
    env.consoleLines.push(level + ': ' + line)
  }
  return { log: push('log'), warn: push('warn'), error: push('error'), info: push('info') }
}

// ---------------------------------------------------------------------------
// 可控网络：fetchIssuance / fetchOrder
//  - handler 返回 undefined → 挂起，由用例调用 reply/fail 控制先后；
//  - 返回 Promise → 采用其结果；返回普通对象 → 立即返回。
// ---------------------------------------------------------------------------
function createNet(clock) {
  const calls = []
  let handler = () => undefined

  function call(kind, orderNo, token) {
    const entry = { kind, orderNo, token, at: clock.now(), settled: false }
    entry.promise = new Promise((resolve, reject) => {
      entry.reply = (response) => {
        if (entry.settled) return
        entry.settled = true
        resolve(response)
      }
      entry.fail = (error) => {
        if (entry.settled) return
        entry.settled = true
        reject(error)
      }
    })
    calls.push(entry)
    let out
    try {
      out = handler(entry)
    } catch (error) {
      entry.fail(error)
      return entry.promise
    }
    if (out && typeof out.then === 'function') out.then(entry.reply, entry.fail)
    else if (out !== undefined) entry.reply(out)
    return entry.promise
  }

  return {
    calls,
    setHandler(fn) { handler = typeof fn === 'function' ? fn : () => undefined },
    fetchIssuance(orderNo, token) { return call('issuance', orderNo, token) },
    fetchOrder(orderNo, token) { return call('order', orderNo, token) },
    count(kind) { return calls.filter((entry) => !kind || entry.kind === kind).length },
    pending(kind) { return calls.filter((entry) => !entry.settled && (!kind || entry.kind === kind)) },
  }
}

// holder 在每次调用时读取，便于用例中途替换“服务器状态”。
function autoHandler(holder) {
  return (entry) => {
    const source = entry.kind === 'issuance' ? holder.issuance : holder.order
    const value = typeof source === 'function' ? source(entry) : source
    if (value === undefined) return undefined
    if (value === null) return err(404, 'NOT_FOUND')
    return value
  }
}

// ---------------------------------------------------------------------------
// 页面装载（仅剥离 import/export，脚本正文原样执行）
// ---------------------------------------------------------------------------
const IMPORT_FROM = /^\s*import\s+(?:[\s\S]*?)\s+from\s+['"][^'"]+['"]\s*;?\s*$/gm
const IMPORT_SIDE_EFFECT = /^\s*import\s+['"][^'"]+['"]\s*;?\s*$/gm
const EXPORT_DEFAULT = /^\s*export\s+default\s+/gm
const EXPORT_NAMED = /^\s*export\s+(?=(?:const|let|var|function|class)\b)/gm

function readSource(relPath) {
  return fs.readFileSync(path.join(WX, relPath), 'utf8')
}

function templateOf(relPath) {
  const text = readSource(relPath)
  const scriptIndex = text.indexOf('<script')
  const startMatch = /<template(?:\s[^>]*)?>/.exec(text)
  if (!startMatch) throw new Error(relPath + ' 没有 <template>')
  const start = startMatch.index + startMatch[0].length
  const end = scriptIndex > start ? text.lastIndexOf('</template>', scriptIndex) : text.lastIndexOf('</template>')
  if (end <= start) throw new Error(relPath + ' 的 <template> 范围无法识别（模板结构可能已变化）')
  return text.slice(start, end)
}

function makeState(relPath, deps, options = {}) {
  const source = readSource(relPath)
  const scriptMatch = /<script(?:\s[^>]*)?>([\s\S]*?)<\/script>/.exec(source)
  if (!scriptMatch) throw new Error(relPath + ' 没有 <script> 块，无法以 Options API 方式加载')
  const script = scriptMatch[1]
    .replace(IMPORT_FROM, '')
    .replace(IMPORT_SIDE_EFFECT, '')
    .replace(EXPORT_DEFAULT, 'module.exports = ')
    .replace(EXPORT_NAMED, '')

  const module = { exports: {} }
  const clock = options.clock
  const context = {
    NearbyPanel: {},
    module,
    exports: module.exports,
    console: options.console || { log() {}, warn() {}, error() {}, info() {} },
    setTimeout: clock ? clock.setTimeout : setTimeout,
    clearTimeout: clock ? clock.clearTimeout : clearTimeout,
    setInterval: clock ? clock.setInterval : setInterval,
    clearInterval: clock ? clock.clearInterval : clearInterval,
    ...deps,
  }
  if (clock) context.Date = makeFakeDate(clock)

  try {
    vm.runInNewContext(script, context, { filename: path.join(WX, relPath) })
  } catch (error) {
    const hint = /is not defined/.test(String(error && error.message))
      ? '（页面可能新增了依赖标识符；请在 check-m55-ticket.cjs 的依赖注入处补充）'
      : ''
    throw new Error('加载 ' + relPath + ' 失败：' + (error && error.message) + hint)
  }

  const hooks = module.exports
  if (!hooks || typeof hooks !== 'object') throw new Error(relPath + ' 的 export default 不是对象')
  const state = Object.assign(
    typeof hooks.data === 'function' ? hooks.data() : {},
    hooks.methods || {},
    hooks,
  )
  for (const [key, getter] of Object.entries(hooks.computed || {})) {
    Object.defineProperty(state, key, { get: getter, configurable: true })
  }
  state.$emitted = []
  state.$emit = (event, payload) => { state.$emitted.push({ event, payload }) }
  state.$nextTick = options.nextTick || ((fn) => { if (typeof fn === 'function') fn() })
  return state
}

function findButtonByLabel(relPath, pattern) {
  const template = templateOf(relPath)
  const button = /<button\b([^>]*)>([\s\S]*?)<\/button>/g
  let match
  while ((match = button.exec(template))) {
    if (!pattern.test(match[2])) continue
    const attrs = match[1]
    const handlerMatch = /(?:@|v-on:)(?:tap|click)(?:\.[\w.-]+)?\s*=\s*(?:"([^"]*)"|'([^']*)')/.exec(attrs)
    const expression = handlerMatch ? (handlerMatch[1] !== undefined ? handlerMatch[1] : handlerMatch[2]) : ''
    return {
      attrs,
      label: match[2].replace(/\s+/g, ' ').trim(),
      expression,
      handler: directHandlerName(expression),
    }
  }
  return null
}

function directHandlerName(expression) {
  const match = /^\s*([A-Za-z_$][\w$]*)\s*(?:\(|$)/.exec(String(expression || ''))
  return match ? match[1] : ''
}

function hasDisabledBinding(attrs) {
  return /(?:^|\s)(?::disabled|v-bind:disabled|disabled)(?=\s|=|$)/.test(String(attrs || ''))
}

function resolveAction(page, relPath, role, ctx) {
  const spec = ACTION_SPECS[role]
  let name = ''
  let via = ''
  const button = findButtonByLabel(relPath, spec.pattern)
  if (button && button.handler) {
    name = button.handler
    via = 'button'
  }
  if (!name && role === 'retry') {
    const retry = /<(?:StateCard|state-card)\b[^>]*(?:@|v-on:)retry\s*=\s*(?:"([^"]*)"|'([^']*)')/.exec(templateOf(relPath))
    if (retry) {
      name = directHandlerName(retry[1] !== undefined ? retry[1] : retry[2])
      via = 'StateCard'
    }
  }
  if (name) {
    if (typeof page[name] !== 'function') {
      throw new Error('模板“' + spec.label + '”入口绑定的处理函数 ' + name + ' 在页面脚本中不存在')
    }
    return { name, via }
  }
  for (const candidate of spec.fallback) {
    if (typeof page[candidate] === 'function') {
      ctx.note('未能从模板解析“' + spec.label + '”入口，回退到现有方法 ' + candidate + '；实现冻结后请确认方法名')
      return { name: candidate, via: 'fallback' }
    }
  }
  return null
}

function lifecycle(page, name, ...args) {
  assert.equal(typeof page[name], 'function', '页面缺少生命周期 ' + name + '，无法按真实入口驱动')
  return page[name](...args)
}

function openTicketPage(page, query) {
  lifecycle(page, 'onLoad', query)
  if (typeof page.onShow === 'function') page.onShow()
  if (typeof page.onReady === 'function') page.onReady()
}

function openTicketsPage(page, query) {
  lifecycle(page, 'onLoad', query || {})
  if (typeof page.onShow === 'function') page.onShow()
  if (typeof page.onReady === 'function') page.onReady()
}

function pageText(page) {
  return Object.keys(page)
    .filter((key) => key !== 'ticketCode' && typeof page[key] === 'string')
    .map((key) => page[key])
    .join(' | ')
}

function assertDisplayed(page, label) {
  assert.ok(page.ticketCode, label + '：应展示票码')
  assert.ok(page.matrix, label + '：应生成二维码矩阵')
  assert.equal(page.blocked, false, label + '：不应处于阻塞态')
}

function assertHidden(page, label) {
  assert.ok(!page.ticketCode, label + '：票码应清空')
  assert.ok(!page.matrix, label + '：二维码矩阵应清空')
}

function assertCopyBlocked(h, page, label, ctx) {
  const action = resolveAction(page, TICKET_REL, 'copy', ctx)
  assert.ok(action, label + '：找不到复制入口，无法验证复制门禁')
  const before = h.env.calls.clipboard.length
  page[action.name]()
  assert.equal(h.env.calls.clipboard.length, before, label + '：复制本应被禁止，但写入了剪贴板')
}

function assertCopyAllowed(h, page, label, ctx) {
  const action = resolveAction(page, TICKET_REL, 'copy', ctx)
  assert.ok(action, label + '：找不到复制入口')
  const before = h.env.calls.clipboard.length
  page[action.name]()
  assert.equal(h.env.calls.clipboard.length, before + 1, label + '：点击复制应写入剪贴板一次')
  assert.equal(h.env.calls.clipboard[h.env.calls.clipboard.length - 1], page.ticketCode, label + '：复制的应仅是当前票码')
}

function assertCanvasSelfContained(env, label) {
  assert.ok(env.canvas.lastSession(), label + '：应存在一次二维码渲染会话')
  assert.ok(env.canvas.lastSession().ops.length > 0, label + '：最近一次渲染不应为空')
  assert.ok(env.canvas.lastRenderSelfContained(),
    label + '：持久画布内容应只由最近一次渲染的操作决定（背景须完整覆盖旧矩阵，不得残留旧像素）')
}

// ---------------------------------------------------------------------------
// 参数与帮助
// ---------------------------------------------------------------------------
function parseOptions(argv) {
  const options = { cases: [], list: false, out: '', strict: false, help: false }
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index]
    if (arg === '--list') options.list = true
    else if (arg === '--strict') options.strict = true
    else if (arg === '--help' || arg === '-h') options.help = true
    else if (arg === '--case' || arg === '-c') {
      const value = argv[index + 1]
      if (!value) throw new Error('--case 缺少用例编号')
      options.cases.push(...value.split(',').map((item) => item.trim()).filter(Boolean))
      index += 1
    } else if (arg.startsWith('--case=')) {
      options.cases.push(...arg.slice('--case='.length).split(',').map((item) => item.trim()).filter(Boolean))
    } else if (arg === '--out') {
      const value = argv[index + 1]
      if (!value) throw new Error('--out 缺少文件路径')
      options.out = value
      index += 1
    } else if (arg.startsWith('--out=')) {
      options.out = arg.slice('--out='.length)
    } else {
      throw new Error('未知参数：' + arg + '（用 --help 查看用法）')
    }
  }
  return options
}

function helpText() {
  return [
    'M5.5 微信电子票展示 Node VM 逻辑回归',
    '',
    '用法：node check-m55-ticket.cjs [选项]',
    '  --case <ID[,ID]>   只运行指定用例（可重复；人工项 XT-Mxx 不能运行）',
    '  --list             列出自动用例和人工项',
    '  --out <文件或目录> 将结果 JSON 写入仓库草稿内；目录（或带分隔符的路径）自动生成 m55-<时间>.json，拒绝覆盖已有文件',
    '  --strict           有任何 SKIP 也返回非零',
    '  --help             显示本帮助',
    '环境变量 TICKET_M55_REPO 可指定仓库根（默认按脚本位置推算）。',
  ].join('\n')
}

function listCases() {
  for (const item of CASES) {
    const suffix = item.kind === 'manual'
      ? ' [人工/待条件]'
      : (item.conditional ? ' [条件用例：' + item.conditional + ']' : '')
    console.log(item.id + '\t' + item.kind + '\t' + item.title + suffix)
  }
}

function requireSources() {
  const required = [
    TICKET_REL, TICKETS_REL, LIST_REL,
    'services/contracts.js', 'services/booking.js', 'services/session-store.js',
    'utils/qr.js', 'api/booking.js', 'config/index.js',
  ]
  const missing = required.filter((rel) => !fs.existsSync(path.join(WX, rel)))
  if (missing.length) {
    throw new Error('仓库路径不正确或页面文件缺失。仓库根=' + REPO + '；缺少：' + missing.join(', ') +
      '。可用 TICKET_M55_REPO 指定仓库根。')
  }
}

// ---------------------------------------------------------------------------
// 主流程
// ---------------------------------------------------------------------------
async function main() {
  const options = parseOptions(process.argv.slice(2))
  if (options.help) {
    console.log(helpText())
    return 0
  }
  if (options.list) {
    listCases()
    return 0
  }

  requireSources()

  if (options.out) {
    const rawOut = options.out
    let outPath = path.resolve(process.cwd(), rawOut)
    const insideDraft = (target) => {
      const rel = path.relative(DRAFT_ROOT, target)
      return !!rel && !rel.startsWith('..') && !path.isAbsolute(rel)
    }
    if (!insideDraft(outPath)) {
      throw new Error('--out 必须位于仓库草稿目录内：' + DRAFT_ROOT)
    }
    const directoryLike = /[\\/]$/.test(rawOut)
    if (fs.existsSync(outPath) && fs.statSync(outPath).isDirectory()) {
      const stamp = new Date().toISOString().replace(/[:.]/g, '-')
      outPath = path.join(outPath, `m55-${stamp}.json`)
      if (fs.existsSync(outPath)) throw new Error('拒绝覆盖已有证据文件：' + outPath)
    } else if (fs.existsSync(outPath)) {
      throw new Error('拒绝覆盖已有证据文件：' + outPath)
    } else if (directoryLike) {
      const stamp = new Date().toISOString().replace(/[:.]/g, '-')
      outPath = path.join(outPath, `m55-${stamp}.json`)
      if (fs.existsSync(outPath)) throw new Error('拒绝覆盖已有证据文件：' + outPath)
    }
    if (!insideDraft(outPath)) {
      throw new Error('--out 必须位于仓库草稿目录内：' + DRAFT_ROOT)
    }
    options.outPath = outPath
  }

  const known = new Map(CASES.map((item) => [item.id, item]))
  for (const id of options.cases) {
    const item = known.get(id)
    if (!item) throw new Error('未知用例编号：' + id)
    if (item.kind !== 'auto') throw new Error(id + ' 是人工/待条件项，只能由真机或真实服务完成，脚本不执行')
  }

  const bootEnv = createEnv(createClock(T0))
  global.uni = bootEnv.uni
  const importModule = (rel) => import(pathToFileURL(path.join(WX, rel)).href)
  const mods = {
    booking: await importModule('services/booking.js'),
    contracts: await importModule('services/contracts.js'),
    session: await importModule('services/session-store.js'),
    qr: await importModule('utils/qr.js'),
    // 2be69eb 的 ticket.vue 用 parseInstant 计算并校验有效期，注入真实实现。
    time: await importModule('utils/time.js'),
  }

  // 页面依赖：真实共享模块 + 受控网络 + 假 uni。新增 API 需在此补充。
  function setupTicket(ctx, holder, opts = {}) {
    const env = createEnv(ctx.clock)
    global.uni = env.uni
    const net = createNet(ctx.clock)
    net.setHandler(opts.handler || autoHandler(holder))
    const page = makeState(TICKET_REL, {
      ...mods.contracts,
      ...mods.booking,
      parseInstant: mods.time.parseInstant,
      encodeQr: mods.qr.encodeQr,
      fetchIssuance: net.fetchIssuance,
      fetchOrder: net.fetchOrder,
      loadSession: mods.session.loadSession,
      StateCard: {},
      uni: env.uni,
      console: createConsoleSink(env),
      ...(opts.deps || {}),
    }, { clock: ctx.clock, console: createConsoleSink(env) })
    return { env, net, page, holder }
  }

  function setupTickets(ctx, holder, opts = {}) {
    const env = createEnv(ctx.clock)
    global.uni = env.uni
    const net = createNet(ctx.clock)
    net.setHandler(opts.handler || autoHandler(holder))
    const page = makeState(TICKETS_REL, {
      ...mods.contracts,
      ...mods.booking,
      fetchIssuance: net.fetchIssuance,
      fetchOrder: net.fetchOrder,
      loadSession: mods.session.loadSession,
      clearSession: mods.session.clearSession,
      StateCard: {},
      TicketList: {},
      LoginForm: {},
      uni: env.uni,
      console: createConsoleSink(env),
      ...(opts.deps || {}),
    }, { clock: ctx.clock, console: createConsoleSink(env) })
    return { env, net, page, holder }
  }

  function setupTicketList(ctx, env) {
    return makeState(LIST_REL, {
      ...mods.booking,
      ...mods.contracts,
      uni: env.uni,
      console: createConsoleSink(env),
    }, { clock: ctx.clock, console: createConsoleSink(env) })
  }

  function signIn(ctx, env, name, token) {
    global.uni = env.uni
    const viewer = {
      token,
      username: name,
      role: 'TOURIST',
      expiresAt: new Date(ctx.clock.now() + 8 * HOUR).toISOString(),
      origin: ORIGIN,
    }
    mods.session.saveSession(viewer)
    return viewer
  }

  // 能力探针：只提示，不作为对未冻结实现的结论。
  function probeCapabilities() {
    const source = readSource(TICKET_REL)
    const copyButton = findButtonByLabel(TICKET_REL, /复制票码|复制/)
    const retryButton = findButtonByLabel(TICKET_REL, /重新核对|重新查询|重试/)
    const retryComponent = /<(?:StateCard|state-card)\b[^>]*(?:@|v-on:)retry\s*=/.test(templateOf(TICKET_REL))
    return {
      'ticket.vue 使用 canDisplayCode 门禁': /canDisplayCode/.test(source),
      'ticket.vue 使用 canRedeem / redeemReason': /canRedeem/.test(source) && /redeemReason/.test(source),
      'ticket.vue 使用 nextBoundaryAt': /nextBoundaryAt/.test(source),
      'ticket.vue 存在约 30 秒复核常量': /30000|30\s*\*\s*1000/.test(source),
      'ticket.vue 声明 onHide': /onHide\s*\(/.test(source),
      'ticket.vue 声明 onShow': /onShow\s*\(/.test(source),
      '模板“下一张”按钮': !!findButtonByLabel(TICKET_REL, /下一张/),
      '模板“上一张/前一张”按钮': !!findButtonByLabel(TICKET_REL, /上一张|前一张/),
      '模板“复制”按钮带 disabled 绑定': !!(copyButton && hasDisabledBinding(copyButton.attrs)),
      '模板“重新核对”按钮或 StateCard @retry': !!(retryButton || retryComponent),
      'ticket.vue 引入 encodeQr': /encodeQr/.test(source),
      'ticket.vue 引入 fetchIssuance 与 fetchOrder': /fetchIssuance/.test(source) && /fetchOrder/.test(source),
      'ticket.vue 未引用核销写接口': !/checker\/redemptions|\/redemptions\/(?:preview|confirm)/i.test(source),
    }
  }

  console.log('# M5.5 微信电子票展示 Node VM 逻辑回归（测试准备件）')
  console.log('# 仅模拟网络、时钟、uni 与画布；不连接真实后端、不调用开发者工具、不安装依赖。')
  console.log('# 仓库：' + REPO)
  console.log('# 固定假时钟起点：' + beijingIso(T0) + '（仅作测试时钟）')
  const capabilities = probeCapabilities()
  console.log('# 能力探针（实现未冻结，仅提示；缺失的可选入口按 SKIP/备注处理）：')
  for (const [label, present] of Object.entries(capabilities)) {
    console.log('#   ' + (present ? '有' : '无') + '  ' + label)
  }

  const runners = new Map()
  const define = (id, fn) => runners.set(id, fn)

  // =========================================================================
  // A. 逐票切换与进度
  // =========================================================================

  define('XT-01', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()

    assert.ok(h.net.count('issuance') >= 1, '应发读取取出票记录')
    for (const call of h.net.calls) {
      assert.equal(call.orderNo, ORDER_NO, '请求应带订单号')
      assert.equal(call.token, 'token-a', '请求应带当前会话令牌')
    }
    assert.equal(h.page.error, '', '正常出示不应有错误')
    assert.equal(h.page.verifying, false, '核对结束后 verifying 应为 false')
    assert.equal(h.page.ordinal, 1, '应显示第 1 张')
    assert.equal(h.page.ticketCode, ticketCode(1), '应显示第 1 张的票码')
    assert.equal(h.page.matrix.text, ticketCode(1), '二维码内容应等于当前票码')
    assert.equal(h.page.nextOrdinal, 2, '下一张应为第 2 张')
    assert.equal(h.page.statusText, '待使用', '状态文案应为待使用')
    assert.equal(h.env.calls.clipboard.length, 0, '出示本身不得自动复制票码')
    assert.ok(h.env.canvas.rects.length > 0, '应已在本机画布绘制二维码')
    assert.ok(resolveAction(h.page, TICKET_REL, 'next', ctx), '应存在“下一张”入口')
    assert.ok(resolveAction(h.page, TICKET_REL, 'copy', ctx), '应存在“复制”入口')
    return '票码' + maskCode(h.page.ticketCode) + ' 已显示，二维码已绘制；next=2；issuance 请求=' +
      h.net.count('issuance') + '；未自动复制'
  })

  define('XT-02', async (ctx) => {
    const holder = {
      issuance: ok(makeIssuance([makeTicket(1), usedTicket(2), makeTicket(3)])),
      order: ok(makeOrder({ quantity: 3, totalPriceFen: 24000 })),
    }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()

    assert.equal(h.page.blocked, false, '第 1 张应正常出示')
    assert.equal(h.page.nextOrdinal, 3, '下一张应跳过已用的第 2 张，指向第 3 张')
    const next = resolveAction(h.page, TICKET_REL, 'next', ctx)
    assert.ok(next, '应存在“下一张”入口')

    h.page[next.name]()
    await settle()
    assert.equal(h.page.ordinal, 3, '切换后应显示第 3 张')
    assert.equal(h.page.ticketCode, ticketCode(3), '切换后票码应为第 3 张')
    assert.equal(h.page.nextOrdinal, 1, '第 3 张之后应回绕到第 1 张')
    assert.notEqual(h.page.nextOrdinal, 2, '已用第 2 张不得再作为下一张')

    h.page[next.name]()
    await settle()
    assert.equal(h.page.ordinal, 1, '回绕后应显示第 1 张')
    assert.equal(h.page.ticketCode, ticketCode(1), '回绕后票码应为第 1 张')
    assert.equal(h.page.nextOrdinal, 3, '第 1 张的下一张仍应跳过第 2 张')
    return '1 → 3 → 1；已用第 2 张从未被提供；issuance 请求=' + h.net.count('issuance')
  })

  define('XT-03', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const list = setupTickets(ctx, holder)
    signIn(ctx, list.env, 'alice', 'token-a')
    openTicketsPage(list.page, { orderNo: ORDER_NO })
    await settle()
    assert.equal(list.page.status, 'ready', '电子票列表应读取成功')
    assert.equal(typeof list.page.openTicket, 'function', '列表页缺少 openTicket（由 TicketList select 事件驱动）')
    list.page.openTicket({ ordinal: 2 })
    const url = list.env.calls.navigate[list.env.calls.navigate.length - 1] || ''
    assert.ok(url.startsWith('/pages/ticket/ticket?'), '应跳转到票面页，实际=' + url)
    assert.ok(url.includes('orderNo=' + encodeURIComponent(ORDER_NO)), 'URL 应带订单号')
    assert.ok(url.includes('ordinal=2'), 'URL 应带票序 2')
    assert.ok(!url.includes(ticketCode(1)) && !url.includes(ticketCode(2)) &&
      !/ticketCode/i.test(url), 'URL 不得包含票码')

    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '2' })
    await settle()
    assert.equal(h.page.ordinal, 2, '按票序 2 打开应显示第 2 张')
    assert.equal(h.page.ticketCode, ticketCode(2), '票码应为第 2 张')
    assert.equal(h.page.nextOrdinal, 1, '第 2 张之后应回绕到第 1 张')
    return '列表跳转 URL=' + url.replace(ORDER_NO, '<订单号>') + '；票面打开第 2 张正确；URL 不含票码'
  })

  define('XT-04', async (ctx) => {
    const holder = {
      issuance: ok(makeIssuance([makeTicket(1), usedTicket(2), makeTicket(3)])),
      order: ok(makeOrder({ quantity: 3, totalPriceFen: 24000 })),
    }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '3' })
    await settle()
    assert.equal(h.page.blocked, false, '第 3 张应正常出示')
    assert.equal(h.page.ticketCode, ticketCode(3), '初始应显示第 3 张')
    const prev = resolveAction(h.page, TICKET_REL, 'prev', ctx)
    if (prev) {
      h.page[prev.name]()
      await settle()
      assert.equal(h.page.ordinal, 1, '上一张应跳过已用第 2 张，回绕到第 1 张')
      assert.equal(h.page.ticketCode, ticketCode(1), '回绕后票码应为第 1 张')
      h.page[prev.name]()
      await settle()
      assert.equal(h.page.ordinal, 3, '第 1 张的上一张应回绕到第 3 张')
      assert.equal(h.page.ticketCode, ticketCode(3), '回绕后票码应为第 3 张')
      return '通过入口 ' + prev.name + '（' + prev.via + '）：3 → 1 → 3；已用第 2 张被跳过'
    }

    // 最终实现可能用票序标签而不是单独的“上一张”按钮提供前后切换。
    // 标签仍是同样的可观察切换行为，不能因为缺少一个按钮文案而漏测“前后切换”。
    assert.equal(typeof h.page.switchTicket, 'function',
      '既没有上一张入口，也没有可用的 switchTicket 票序切换方法')
    assert.deepEqual(h.page.ticketChoices.map(item => item.ordinal), [1, 2, 3],
      '应能看到本单全部票序标签')
    h.page.switchTicket(2)
    await settle()
    assert.equal(h.page.ordinal, 2, '票序标签应能切到已用的第 2 张')
    assert.equal(h.page.blocked, true, '已用票应保留票序并进入阻塞态')
    assert.equal(h.page.ticketCode, '', '已用票不得显示票码')
    h.page.switchTicket(1)
    await settle()
    assert.equal(h.page.ordinal, 1, '票序标签应能向后切回第 1 张')
    assert.equal(h.page.ticketCode, ticketCode(1), '切回后应显示第 1 张票码')
    h.page.switchTicket(3)
    await settle()
    assert.equal(h.page.ordinal, 3, '票序标签应能向前切回第 3 张')
    assert.equal(h.page.ticketCode, ticketCode(3), '切回后应显示第 3 张票码')
    return '通过票序标签前后切换：3 → 2(已用阻塞) → 1 → 3；不要求独立“上一张”按钮'
  })

  define('XT-05', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTickets(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketsPage(h.page, { orderNo: ORDER_NO })
    await settle()
    assert.equal(h.page.status, 'ready', '列表应读取成功')
    assert.equal(h.page.useState, 'USABLE', '已支付订单应为 USABLE')

    const listState = () => {
      const component = setupTicketList(ctx, h.env)
      component.issuance = h.page.issuance
      component.useState = h.page.useState
      return component
    }

    let component = listState()
    assert.equal(component.usedCount, 0, '初始已核销应为 0')
    assert.equal(component.ticketCount, 2, '总票数应为 2')
    assert.equal(component.canShowQr(h.page.issuance.tickets[0]), true, '未用票应可进入二维码')
    assert.equal(component.canShowQr(h.page.issuance.tickets[1]), true, '未用票应可进入二维码')

    // 第一张被核销：返回列表时 onShow 重查
    holder.issuance = ok(makeIssuance([usedTicket(1), makeTicket(2)]))
    lifecycle(h.page, 'onShow')
    await settle()
    assert.equal(h.page.status, 'ready', '返回列表重查后应为 ready')
    component = listState()
    assert.equal(component.usedCount, 1, '服务端重查后已核销应为 1')
    assert.equal(component.ticketCount, 2, '总票数仍为 2')
    assert.equal(component.canShowQr(component.issuance.tickets[0]), false, '已核销票不得进入二维码')
    assert.equal(component.canShowQr(component.issuance.tickets[1]), true, '未用票仍可进入二维码')
    const emitsBefore = component.$emitted.length
    component.selectTicket(component.issuance.tickets[0])
    assert.equal(component.$emitted.length, emitsBefore, '点击已核销票不得发出 select')
    assert.ok(/已核销/.test(String(h.env.calls.toasts[h.env.calls.toasts.length - 1] || '')), '点击已核销票应提示已核销')
    component.selectTicket(component.issuance.tickets[1])
    assert.equal(component.$emitted.length, emitsBefore + 1, '点击未用票应发出 select')

    // 第二张也被核销
    holder.issuance = ok(makeIssuance([usedTicket(1), usedTicket(2)]))
    lifecycle(h.page, 'onShow')
    await settle()
    component = listState()
    assert.equal(component.usedCount, 2, '服务端重查后已核销应为 2')
    assert.equal(component.canShowQr(component.issuance.tickets[0]), false, '全部已用：第 1 张入口关闭')
    assert.equal(component.canShowQr(component.issuance.tickets[1]), false, '全部已用：第 2 张入口关闭')
    const emitsBefore2 = component.$emitted.length
    component.selectTicket(component.issuance.tickets[1])
    assert.equal(component.$emitted.length, emitsBefore2, '点击最后一张已核销票不得发出 select')

    const listTemplate = templateOf(LIST_REL)
    assert.ok(/已核销\s*\{\{\s*usedCount\s*\}\}\s*\/\s*\{\{\s*ticketCount\s*\}\}/.test(listTemplate),
      'TicketList 模板应展示“已核销 usedCount/ticketCount”（UI 文案层）')
    return '0/2 → 1/2 → 2/2；已用票入口关闭且提示已核销；模板含“已核销 usedCount/ticketCount”'
  })

  // =========================================================================
  // B. 生命周期与账号
  // =========================================================================

  define('XT-06', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '隐藏前')

    lifecycle(h.page, 'onHide')
    assertHidden(h.page, 'onHide 同步阶段')
    assertCopyBlocked(h, h.page, 'onHide 后', ctx)
    const base = h.net.count('issuance')
    await advance(ctx, 60000)
    assert.equal(h.net.count('issuance'), base, '隐藏期间不得继续 30 秒复核或恢复展示')
    assertHidden(h.page, '隐藏 60 秒后')
    return 'onHide 立即清票码/矩阵，复制无效；假时钟快进 60 秒无新复核请求'
  })

  define('XT-07', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '首次出示')

    lifecycle(h.page, 'onHide')
    let holding = true
    const auto = autoHandler(holder)
    h.net.setHandler((call) => (holding && call.kind === 'issuance') ? undefined : auto(call))
    lifecycle(h.page, 'onShow')
    assertHidden(h.page, 'onShow 同步阶段（先遮蔽）')
    await settle()
    assertHidden(h.page, '等待重查响应期间')
    const pending = h.net.pending('issuance')
    assert.ok(pending.length >= 1, 'onShow 应发起新的出票核对')
    assertCopyBlocked(h, h.page, '重查期间', ctx)

    holding = false
    for (const call of pending) call.reply(holder.issuance)
    await settle()
    assertDisplayed(h.page, '重查成功后')
    assert.equal(h.page.ticketCode, ticketCode(1), '重查后应显示当前第 1 张的新票码')
    return 'onShow 同步清空旧显示，等待响应期间无票码/不可复制，成功后恢复'
  })

  define('XT-08', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '首次出示')

    const auto = autoHandler(holder)
    h.net.setHandler((call) => call.kind === 'issuance' ? undefined : auto(call))
    lifecycle(h.page, 'onShow')
    await settle()
    const pending = h.net.pending('issuance')
    assert.ok(pending.length >= 1, '应存在进行中的核对请求')
    const oldCall = pending[pending.length - 1]

    lifecycle(h.page, 'onHide')
    oldCall.reply(holder.issuance)
    await settle()
    assertHidden(h.page, '隐藏后旧请求返回时')
    const base = h.net.count('issuance')
    await advance(ctx, 60000)
    assert.equal(h.net.count('issuance'), base, '隐藏后旧请求返回不得重新安排复核')
    assertHidden(h.page, '旧请求返回 60 秒后')
    return '隐藏后旧的成功响应被丢弃：票码/矩阵保持为空，无后续复核'
  })

  define('XT-09', async (ctx) => {
    const holderA = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holderA)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '账号 A 首次出示')

    // A 的核对挂起；订单查询失败，出票查询待用例控制。
    h.net.setHandler((call) => call.kind === 'order' ? err(404, 'NOT_FOUND') : undefined)
    lifecycle(h.page, 'onShow')
    await settle()
    const pendingA = h.net.pending('issuance')
    assert.ok(pendingA.length >= 1, '账号 A 应存在挂起的核对请求')
    const oldCall = pendingA[pendingA.length - 1]

    signIn(ctx, h.env, 'bob', 'token-b')
    lifecycle(h.page, 'onShow')
    await settle()

    oldCall.reply(holderA.issuance)
    await settle()
    assertHidden(h.page, '切到账号 B 后 A 的迟到响应')
    assert.equal(mods.session.loadSession() && mods.session.loadSession().token, 'token-b', '当前会话应仍为 B')

    // B 若发起了请求，按 B 无权读取 A 订单返回 404；残余挂起请求一并收尾。
    for (const call of h.net.pending('issuance')) call.reply(err(404, 'NOT_FOUND'))
    await settle()
    assertHidden(h.page, '账号 B 收到 404 后')
    assert.equal(mods.session.loadSession() && mods.session.loadSession().token, 'token-b', '当前会话应仍为 B')
    return 'B 会话下 A 的迟到 200 被丢弃；页面无 A 票码；B 读取失败也保持隐藏'
  })

  define('XT-10', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '登录状态出示')

    mods.session.clearSession()
    const base = h.net.count('issuance')
    lifecycle(h.page, 'onShow')
    await settle()
    assertHidden(h.page, '退出登录后 onShow')
    assert.ok(h.page.error, '退出登录后应提示重新登录')
    assert.ok(/登录/.test(String(h.page.error)), '退出登录后的提示应包含“登录”')
    assert.equal(h.net.count('issuance'), base, '无会话时不得继续请求出票')
    assertCopyBlocked(h, h.page, '退出登录后', ctx)
    const baseAgain = h.net.count('issuance')
    await advance(ctx, 60000)
    assert.equal(h.net.count('issuance'), baseAgain, '退出登录后不得有定时复核')
    return '退出后 onShow：清票码/矩阵，提示“' + h.page.error + '”，无网络请求、复制无效'
  })

  define('XT-11', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a1')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '旧令牌首次出示')

    const autoOld = autoHandler(holder)
    h.net.setHandler((call) => call.kind === 'issuance' ? undefined : autoOld(call))
    lifecycle(h.page, 'onShow')
    await settle()
    const pendingOld = h.net.pending('issuance')
    assert.ok(pendingOld.length >= 1, '旧令牌应存在挂起的核对请求')
    const oldCall = pendingOld[pendingOld.length - 1]

    // 同账号重新登录获得新令牌；服务端最新状态：第 1 张已核销。
    signIn(ctx, h.env, 'alice', 'token-a2')
    holder.issuance = ok(makeIssuance([usedTicket(1), makeTicket(2)]))
    h.net.setHandler(autoHandler(holder))
    lifecycle(h.page, 'onShow')
    await settle()
    const freshBlocked = h.page.blocked === true

    oldCall.reply(err(401, 'UNAUTHENTICATED', '旧令牌已失效'))
    await settle()
    const session = mods.session.loadSession()
    assert.equal(session && session.token, 'token-a2', '旧请求迟到的 401 不得注销新令牌会话')
    assertHidden(h.page, '旧 401 到达后')
    if (freshBlocked) {
      assert.equal(h.page.blocked, true, '旧 401 不得把新状态（已核销阻塞）改成其他状态')
    }
    return '新令牌 a2 保持登录；旧请求迟到 401 被忽略' +
      (freshBlocked ? '；新状态仍为已核销阻塞' : '；实现未对新令牌发起重查，页面保持隐藏（仅记录）')
  })

  // =========================================================================
  // C. 票面状态与门禁
  // =========================================================================

  define('XT-12', async (ctx) => {
    const ticket = makeTicket(1, { canDisplayCode: true, canRedeem: true, redeemReason: null, nextBoundaryAt: null })
    const holder = { issuance: ok(makeIssuance([ticket, makeTicket(2, { nextBoundaryAt: null })])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '仅暂停销售')
    assert.ok(!h.page.blockedShort, '仅暂停销售不应进入阻塞文案')
    assert.equal(h.page.status, 'UNUSED', '仍为未使用')
    assertCopyAllowed(h, h.page, '仅暂停销售', ctx)
    return '仅暂停销售（canDisplayCode/canRedeem=true）仍出示并可复制；nextBoundaryAt=null 不报错'
  })

  define('XT-13', async (ctx) => {
    const holder = {
      issuance: ok(makeIssuance([
        makeTicket(1, {
          startsAt: beijingIso(T0 + 2 * HOUR),
          endsAt: beijingIso(T0 + 5 * HOUR),
          canDisplayCode: true,
          canRedeem: false,
          redeemReason: null,
          nextBoundaryAt: beijingIso(T0 + 2 * HOUR),
        }),
        makeTicket(2, {
          startsAt: beijingIso(T0 + 2 * HOUR),
          endsAt: beijingIso(T0 + 5 * HOUR),
          canRedeem: false,
          redeemReason: null,
          nextBoundaryAt: beijingIso(T0 + 2 * HOUR),
        }),
      ])),
      order: ok(makeOrder({ startsAt: beijingIso(T0 + 2 * HOUR), endsAt: beijingIso(T0 + 5 * HOUR) })),
    }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assert.equal(h.page.blocked, false, '尚未开场且未闭园应允许预览')
    assert.ok(h.page.ticketCode && h.page.matrix, '预览应展示票码与二维码')
    assert.ok(/尚未开场|入场时段|开场/.test(pageText(h.page)), '应标明尚未开场/入园时段')
    const copyAction = resolveAction(h.page, TICKET_REL, 'copy', ctx)
    let copyState = '无复制入口'
    if (copyAction) {
      const before = h.env.calls.clipboard.length
      h.page[copyAction.name]()
      copyState = h.env.calls.clipboard.length > before ? '可复制' : '不可复制'
    }
    ctx.note('尚未开场时复制行为：' + copyState + '（“仅预览”口径下是否允许复制待实现后确认，本用例不据此判失败）')
    return '未开场可预览，票码/二维码已显示，文案含“入场时段”；复制=' + copyState
  })

  define('XT-14', async (ctx) => {
    const endsAt = beijingIso(T0 + 30 * MINUTE)
    const ticket = makeTicket(1, {
      canDisplayCode: false, canRedeem: false, redeemReason: 'TEMPORARY_CLOSURE',
      closureStartsAt: beijingIso(T0 - 10 * MINUTE), closureEndsAt: endsAt, nextBoundaryAt: endsAt,
    })
    const holder = { issuance: ok(makeIssuance([ticket, makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assert.equal(h.page.blocked, true, '临时闭园应进入阻塞态')
    assertHidden(h.page, '临时闭园')
    assert.ok(/闭园/.test(pageText(h.page)), '阻塞文案应包含“闭园”')
    const recovery = mods.booking.beijingDateTime(endsAt)
    assert.ok(pageText(h.page).includes(recovery), '应展示预计恢复时间 ' + recovery)
    assert.ok(/闭园/.test(String(h.page.blockedShort || '')), '阻塞短文案应标明闭园')
    assertCopyBlocked(h, h.page, '临时闭园', ctx)
    assert.equal(h.env.canvas.rects.length, 0, '闭园阻塞态不得绘制二维码')
    const retry = resolveAction(h.page, TICKET_REL, 'retry', ctx)
    assert.ok(retry, '阻塞态应提供重新核对入口')

    holder.issuance = ok(makeIssuance([makeTicket(1), makeTicket(2)]))
    h.page[retry.name]()
    await settle()
    assertDisplayed(h.page, '闭园恢复后重新核对')
    return '闭园：阻塞、隐藏、禁止复制、未绘制二维码；文案含预计恢复 ' + recovery + '；重新核对后恢复出示'
  })

  define('XT-15', async (ctx) => {
    const scenarios = [
      {
        name: '场次已结束（即使 canDisplayCode=true）',
        ticket: makeTicket(1, {
          endsAt: beijingIso(T0 - 1), canDisplayCode: true, canRedeem: true,
          nextBoundaryAt: beijingIso(T0 - 1),
        }),
      },
      {
        name: 'canDisplayCode=false（场次尚未结束）',
        ticket: makeTicket(1, {
          canDisplayCode: false, canRedeem: false, redeemReason: null,
          nextBoundaryAt: beijingIso(T0 + 30 * MINUTE),
        }),
      },
    ]
    for (const item of scenarios) {
      const holder = { issuance: ok(makeIssuance([item.ticket, makeTicket(2)])), order: ok(makeOrder()) }
      const h = setupTicket(ctx, holder)
      signIn(ctx, h.env, 'alice', 'token-a')
      openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
      await settle()
      assert.equal(h.page.blocked, true, item.name + '：应进入阻塞态')
      assertHidden(h.page, item.name)
      assert.ok(/失效|结束|过期|不可出示/.test(pageText(h.page)), item.name + '：应展示失效/过期原因')
      assertCopyBlocked(h, h.page, item.name, ctx)
      assert.equal(h.env.canvas.rects.length, 0, item.name + '：阻塞态不得绘制二维码')
    }
    return '场次结束、canDisplayCode=false 两种过期均隐藏票码/二维码、禁止复制'
  })

  define('XT-16', async (ctx) => {
    const scenarios = [
      {
        name: '第 1 张已核销',
        holder: { issuance: ok(makeIssuance([usedTicket(1), makeTicket(2)])), order: ok(makeOrder()) },
        expect: /已核销|不可再用|重复入园/,
      },
      {
        name: '第 1 张已作废',
        holder: {
          issuance: ok(makeIssuance([makeTicket(1, { status: 'VOID', canDisplayCode: false, canRedeem: false }), makeTicket(2)])),
          order: ok(makeOrder()),
        },
        expect: /作废|退款/,
      },
      {
        name: '订单已退款但出票标记仍为可出示（不一致夹具）',
        holder: { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder({ status: 'REFUNDED' })) },
        expect: /作废|退款/,
      },
    ]
    let usedStatusText = ''
    for (const item of scenarios) {
      const h = setupTicket(ctx, item.holder)
      signIn(ctx, h.env, 'alice', 'token-a')
      openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
      await settle()
      assert.equal(h.page.blocked, true, item.name + '：应进入阻塞态')
      assertHidden(h.page, item.name)
      assert.ok(item.expect.test(pageText(h.page)), item.name + '：阻塞文案应匹配 ' + item.expect)
      assertCopyBlocked(h, h.page, item.name, ctx)
      assert.equal(h.env.canvas.rects.length, 0, item.name + '：阻塞态不得绘制二维码')
      if (item.name === '第 1 张已核销') usedStatusText = h.page.statusText
    }
    assert.equal(usedStatusText, '已核销', 'USED 票的状态文案应为“已核销”')
    return 'USED/VOID/订单 REFUNDED 三种均隐藏并禁止复制；USED 状态文案=已核销'
  })

  define('XT-17', async (ctx) => {
    for (const status of ['REFUND_REVIEWING', 'REFUNDING']) {
      const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder({ status })) }
      const h = setupTicket(ctx, holder)
      signIn(ctx, h.env, 'alice', 'token-a')
      openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
      await settle()
      assert.equal(h.page.blocked, true, status + '：冻结应进入阻塞态')
      assert.equal(h.page.useState, 'REFUND_FROZEN', status + '：派生状态应为 REFUND_FROZEN')
      assertHidden(h.page, status + ' 冻结')
      assert.ok(/退票办理中|冻结|退票/.test(pageText(h.page)), status + '：应展示退票冻结原因')
      assertCopyBlocked(h, h.page, status + ' 冻结', ctx)
      assert.equal(h.env.canvas.rects.length, 0, status + '：冻结态不得绘制二维码')
    }
    return 'REFUND_REVIEWING / REFUNDING 均隐藏票码并提示退票办理中（即使逐票 canDisplayCode 仍为 true）'
  })

  define('XT-18', async (ctx) => {
    // a. 订单 404 → 无法确认是否冻结 → 状态待确认
    const holderA = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: null }
    const a = setupTicket(ctx, holderA)
    signIn(ctx, a.env, 'alice', 'token-a')
    openTicketPage(a.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assert.ok(a.page.blocked === true || !!a.page.error, '订单 404 时应失败关闭（阻塞态或错误态）')
    assertHidden(a.page, '订单 404')
    assert.ok(/待确认|无法确认|尚未核对一致/.test(pageText(a.page)), '订单 404 应提示状态待确认')
    assertCopyBlocked(a, a.page, '订单 404', ctx)

    // b. 订单请求失败 → 同样失败关闭
    const autoB = autoHandler({ issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])) })
    const b = setupTicket(ctx, { issuance: null, order: null }, {
      handler: (call) => call.kind === 'order' ? Promise.reject(new Error('simulated order failure')) : autoB(call),
    })
    signIn(ctx, b.env, 'alice', 'token-a')
    openTicketPage(b.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assert.ok(b.page.blocked === true || !!b.page.error, '订单请求失败时应失败关闭（阻塞态或错误态）')
    assertHidden(b.page, '订单请求失败')
    assert.ok(/待确认|无法确认|尚未核对一致/.test(pageText(b.page)), '订单失败应提示状态待确认')
    assertCopyBlocked(b, b.page, '订单请求失败', ctx)

    // c. 出票响应格式异常 → 错误态，不得出示
    const holderC = {
      issuance: ok({ orderNo: ORDER_NO, issuedTicketCount: 1, payment: null, tickets: 'not-an-array' }),
      order: ok(makeOrder()),
    }
    const c = setupTicket(ctx, holderC)
    signIn(ctx, c.env, 'alice', 'token-a')
    openTicketPage(c.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertHidden(c.page, '出票数据格式异常')
    assert.ok(c.page.error, '出票数据格式异常应显示错误')
    assert.ok(/无法核对|格式|异常/.test(pageText(c.page)), '格式异常应有错误文案')
    assertCopyBlocked(c, c.page, '出票数据格式异常', ctx)
    return '订单 404/请求失败 → 状态待确认；出票格式异常 → 错误态；三者均不出示、不可复制'
  })

  // =========================================================================
  // D. 定时与边界
  // =========================================================================

  define('XT-19', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '初始')
    const base = h.net.count('issuance')

    await advance(ctx, 29999)
    assert.equal(h.net.count('issuance'), base, '29.999 秒内不应提前复核')
    assertDisplayed(h.page, '29.999 秒')

    await advance(ctx, 2)
    assert.ok(h.net.count('issuance') > base, '30 秒后应至少复核一次（1 秒容差内）')
    const base2 = h.net.count('issuance')
    assertDisplayed(h.page, '第一周期复核后')

    await advance(ctx, 29998)
    assert.equal(h.net.count('issuance'), base2, '第二个 30 秒窗口内不应提前复核')
    await advance(ctx, 2)
    assert.ok(h.net.count('issuance') > base2, '第二个周期 30 秒后应再次复核')
    assertDisplayed(h.page, '第二周期复核后')
    return 't=0 出示；29.999s 无新请求，30.001s 有；59.999s 前无，60.001s 有；期间持续显示'
  })

  define('XT-20', async (ctx) => {
    // a. 边界在未来 1 秒：不提前，边界后 1 秒内触发
    const boundary = beijingIso(T0 + 1000)
    const a = setupTicket(ctx, {
      issuance: ok(makeIssuance([makeTicket(1, { nextBoundaryAt: boundary }), makeTicket(2)])),
      order: ok(makeOrder()),
    })
    signIn(ctx, a.env, 'alice', 'token-a')
    openTicketPage(a.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(a.page, '边界前')
    const base = a.net.count('issuance')
    await advance(ctx, 999)
    assert.equal(a.net.count('issuance'), base, '边界前 1 毫秒不应提前复核')
    await advance(ctx, 1001)
    assert.ok(a.net.count('issuance') > base, '边界后 1 秒内应触发复核（允许实现加少量余量）')

    // b. 边界已过：1 秒内触发
    const past = setupTicket(ctx, {
      issuance: ok(makeIssuance([makeTicket(1, { nextBoundaryAt: beijingIso(T0 - 1) }), makeTicket(2)])),
      order: ok(makeOrder()),
    })
    signIn(ctx, past.env, 'alice', 'token-a')
    openTicketPage(past.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    const pastBase = past.net.count('issuance')
    await advance(ctx, 1000)
    assert.ok(past.net.count('issuance') > pastBase, '已过边界后 1 秒内应触发复核')
    return '未来边界 1s：不提前，边界后 1s 内复核；已过边界：1s 内复核'
  })

  define('XT-21', async (ctx) => {
    const boundary = beijingIso(T0 + 10 * 1000)
    const h = setupTicket(ctx, {
      issuance: ok(makeIssuance([makeTicket(1, { nextBoundaryAt: boundary }), makeTicket(2)])),
      order: ok(makeOrder()),
    })
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    const base = h.net.count('issuance')
    await advance(ctx, 9000)
    assert.equal(h.net.count('issuance'), base, '边界前（9 秒）不应提前复核')
    await advance(ctx, 2000)
    assert.ok(h.net.count('issuance') > base, 'nextBoundaryAt 早于 30 秒时，应在边界后 1 秒内复核，而不是等 30 秒')
    return 'nextBoundaryAt=+10s：9s 无请求，11s 内已复核（取 30 秒与边界较早者）'
  })

  // =========================================================================
  // E. 异常与乱序
  // =========================================================================

  define('XT-22', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '首次出示')

    let holding = true
    const auto = autoHandler(holder)
    h.net.setHandler((call) => (holding && call.kind === 'issuance') ? undefined : auto(call))
    lifecycle(h.page, 'onHide')
    lifecycle(h.page, 'onShow')
    await settle()
    assertHidden(h.page, '慢请求进行中')
    assertCopyBlocked(h, h.page, '慢请求进行中', ctx)
    await advance(ctx, 5000)
    assertHidden(h.page, '慢请求 5 秒后仍未返回')
    assertCopyBlocked(h, h.page, '慢请求 5 秒后', ctx)

    const pending = h.net.pending('issuance')
    assert.ok(pending.length >= 1, '应存在挂起的核对请求')
    holding = false
    for (const call of pending) call.reply(holder.issuance)
    await settle()
    assertDisplayed(h.page, '慢响应返回后')
    assert.equal(h.page.ticketCode, ticketCode(1), '慢响应返回后应显示当前第 1 张')
    return '请求挂起 5 秒：保持隐藏/不可复制；放行后恢复出示'
  })

  define('XT-23', async (ctx) => {
    // 1) 500：错误态、可重试、不得密集自动重试
    const holder = { issuance: err(500, 'INTERNAL', '服务暂时不可用'), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertHidden(h.page, '500 响应')
    assert.ok(h.page.error, '500 应显示错误')
    assert.ok(/无法核对|失败|异常/.test(pageText(h.page)), '500 应有错误文案')
    assertCopyBlocked(h, h.page, '500 响应', ctx)
    const base = h.net.count('issuance')
    await advance(ctx, 60000)
    assert.ok(h.net.count('issuance') - base <= 3, '错误后 60 秒内自动重试不得超过 3 次（防密集重试）')
    const retry = resolveAction(h.page, TICKET_REL, 'retry', ctx)
    assert.ok(retry, '错误态应提供重试入口')
    holder.issuance = ok(makeIssuance([makeTicket(1), makeTicket(2)]))
    h.page[retry.name]()
    await settle()
    assert.equal(h.page.error, '', '重试成功后应清除错误')
    assertDisplayed(h.page, '500 后重试成功')

    // 2) 401：隐藏、提示登录失效、不得密集重试
    const unauthorized = setupTicket(ctx, { issuance: err(401, 'UNAUTHENTICATED', '登录已失效'), order: ok(makeOrder()) })
    signIn(ctx, unauthorized.env, 'alice', 'token-a')
    openTicketPage(unauthorized.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertHidden(unauthorized.page, '401 响应')
    assert.ok(/登录/.test(String(unauthorized.page.error || '')), '401 应提示登录失效')
    assertCopyBlocked(unauthorized, unauthorized.page, '401 响应', ctx)
    const base401 = unauthorized.net.count('issuance')
    await advance(ctx, 60000)
    assert.ok(unauthorized.net.count('issuance') - base401 <= 3, '401 后不得形成密集自动重试')

    // 3) 200 但数据格式异常
    const malformed = setupTicket(ctx, {
      issuance: ok({ orderNo: ORDER_NO, issuedTicketCount: 1, payment: null, tickets: 'bad' }),
      order: ok(makeOrder()),
    })
    signIn(ctx, malformed.env, 'alice', 'token-a')
    openTicketPage(malformed.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertHidden(malformed.page, '出票数据异常')
    assert.ok(malformed.page.error, '出票数据异常应显示错误')
    assertCopyBlocked(malformed, malformed.page, '出票数据异常', ctx)

    // 4) 网络失败（请求被拒绝）
    const networkFailure = setupTicket(ctx, { issuance: null, order: ok(makeOrder()) }, {
      handler: (call) => call.kind === 'issuance'
        ? Promise.reject(new Error('simulated timeout'))
        : { statusCode: 200, data: makeOrder() },
    })
    signIn(ctx, networkFailure.env, 'alice', 'token-a')
    openTicketPage(networkFailure.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertHidden(networkFailure.page, '网络失败')
    assert.ok(/网络|无法|连接|超时/.test(String(networkFailure.page.error || '')), '网络失败应提示网络/无法核对')
    assertCopyBlocked(networkFailure, networkFailure.page, '网络失败', ctx)
    return '500/401/格式异常/网络失败均隐藏且不可复制；500 重试成功；60 秒内自动重试不超过 3 次'
  })

  define('XT-24', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '第 1 张')
    const next = resolveAction(h.page, TICKET_REL, 'next', ctx)
    assert.ok(next, '应存在“下一张”入口')
    h.page[next.name]()
    await settle()
    assert.equal(h.page.ordinal, 2, '应切到第 2 张')
    assertDisplayed(h.page, '第 2 张')

    // 两次核对在途：V_old 由 onShow 发起，V_new 由隐藏再回前台发起。
    const auto = autoHandler(holder)
    h.net.setHandler((call) => call.kind === 'issuance' ? undefined : auto(call))
    lifecycle(h.page, 'onShow')
    await settle()
    const oldPending = h.net.pending('issuance')
    assert.ok(oldPending.length >= 1, 'V_old 应挂起')
    const oldCall = oldPending[oldPending.length - 1]
    lifecycle(h.page, 'onHide')
    lifecycle(h.page, 'onShow')
    await settle()
    const allPending = h.net.pending('issuance')
    assert.ok(allPending.length >= 2, '应有 V_old 与 V_new 两个在途请求')
    const newCall = allPending[allPending.length - 1]
    assert.notEqual(newCall, oldCall, 'V_new 应为较新的请求')

    // 新响应：第 2 张已核销；旧响应：第 2 张仍未用（服务器旧快照）。
    newCall.reply(ok(makeIssuance([makeTicket(1), usedTicket(2)])))
    await settle()
    assert.equal(h.page.ordinal, 2, '当前票序应为 2')
    assert.equal(h.page.blocked, true, '新响应表明第 2 张已核销，应阻塞')
    assertHidden(h.page, '新响应已核销')

    oldCall.reply(ok(makeIssuance([makeTicket(1), makeTicket(2)])))
    await settle()
    assert.equal(h.page.ordinal, 2, '旧响应不得改变当前票序')
    assert.equal(h.page.blocked, true, '旧的成功快照不得覆盖新的已核销状态')
    assertHidden(h.page, '旧响应迟到后')
    return 'V_new（已核销）先返回、V_old（未用旧快照）后返回：保持阻塞与隐藏，未回填旧状态'
  })

  define('XT-25', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTickets(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketsPage(h.page, { orderNo: ORDER_NO })
    await settle()
    assert.equal(h.page.status, 'ready', '首次列表读取应成功')
    assert.ok(h.page.issuance, '首次读取应有出票数据')
    assert.equal(h.page.viewer && h.page.viewer.token, 'token-a', '页面应绑定账号 A')

    lifecycle(h.page, 'onHide')
    assert.equal(h.page.issuance, null, 'onHide 应清空出票')
    assert.equal(h.page.order, null, 'onHide 应清空订单')
    assert.equal(h.page.status, 'idle', 'onHide 后应为 idle')

    // 回前台：重查期间不得回显旧出票
    let holding = true
    const auto = autoHandler(holder)
    h.net.setHandler((call) => (holding && call.kind === 'issuance') ? undefined : auto(call))
    lifecycle(h.page, 'onShow')
    await settle()
    assert.equal(h.page.issuance, null, '回前台重查期间不得回显旧出票')
    const afterShow = h.net.pending('issuance')
    assert.ok(afterShow.length >= 1, '回前台应重新查询出票')
    holding = false
    for (const call of afterShow) call.reply(holder.issuance)
    await settle()
    assert.equal(h.page.status, 'ready', '重查完成后应为 ready')
    assert.ok(h.page.issuance, '重查完成后应有出票')

    // 账号 A 的刷新在途时切到账号 B
    h.net.setHandler((call) => call.kind === 'issuance' ? undefined : auto(call))
    lifecycle(h.page, 'onShow')
    await settle()
    const pendingA = h.net.pending('issuance')
    assert.ok(pendingA.length >= 1, '账号 A 的刷新应挂起')
    const callA = pendingA[pendingA.length - 1]

    signIn(ctx, h.env, 'bob', 'token-b')
    lifecycle(h.page, 'onShow')
    await settle()
    assert.equal(h.page.viewer && h.page.viewer.token, 'token-b', 'onShow 切号后页面应绑定账号 B')
    assert.equal(h.page.issuance, null, '切号后应立即清空 A 的出票')
    assert.equal(h.page.needsLogin, false, 'B 已登录，不应要求重新登录')

    callA.reply(holder.issuance)
    await settle()
    assert.equal(h.page.issuance, null, 'A 的迟到出票不得回填到 B 的页面')
    assert.equal(h.page.viewer && h.page.viewer.token, 'token-b', '页面应仍绑定账号 B')
    for (const call of h.net.pending('issuance')) call.reply(err(404, 'NOT_FOUND'))
    await settle()
    assert.equal(h.page.issuance, null, 'B 读取不到 A 的订单时不得显示任何出票')

    // 401：清会话并回到登录
    const unauthorized = setupTickets(ctx, {
      issuance: err(401, 'UNAUTHENTICATED', '登录已失效'),
      order: ok(makeOrder()),
    })
    signIn(ctx, unauthorized.env, 'alice', 'token-a')
    openTicketsPage(unauthorized.page, { orderNo: ORDER_NO })
    await settle()
    assert.equal(mods.session.loadSession(), null, '401 应清除本地会话')
    assert.equal(unauthorized.page.viewer, null, '401 后页面 viewer 应为空')
    assert.equal(unauthorized.page.needsLogin, true, '401 后应要求重新登录')
    assert.equal(unauthorized.page.issuance, null, '401 后不得保留出票')
    assert.ok(unauthorized.page.error && /登录/.test(unauthorized.page.error), '401 应提示登录失效')
    return '隐藏清空、回前台遮蔽重查、切号清空且 A 迟到不回填、401 清会话；列表层门禁通过'
  })

  // =========================================================================
  // F. 复制、二维码与持久化
  // =========================================================================

  define('XT-26', async (ctx) => {
    // 正常展示：只有用户点击才复制，且只复制票码
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '可复制状态')
    assert.equal(h.env.calls.clipboard.length, 0, '未点击时不得写剪贴板')
    assertCopyAllowed(h, h.page, '正常展示', ctx)
    assertCopyAllowed(h, h.page, '正常展示（第二次）', ctx)

    // 阻塞：不得复制
    const closedHolder = { issuance: ok(makeIssuance([closedTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const closed = setupTicket(ctx, closedHolder)
    signIn(ctx, closed.env, 'alice', 'token-a')
    openTicketPage(closed.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assert.equal(closed.page.blocked, true, '闭园夹具应阻塞')
    assertCopyBlocked(closed, closed.page, '阻塞态', ctx)

    // 核对中：不得复制
    let holding = true
    const auto = autoHandler(holder)
    h.net.setHandler((call) => (holding && call.kind === 'issuance') ? undefined : auto(call))
    lifecycle(h.page, 'onHide')
    lifecycle(h.page, 'onShow')
    await settle()
    assertHidden(h.page, '复核中')
    assertCopyBlocked(h, h.page, '复核中', ctx)
    holding = false
    for (const call of h.net.pending('issuance')) call.reply(holder.issuance)
    await settle()

    const copyButton = findButtonByLabel(TICKET_REL, /复制票码|复制/)
    if (copyButton && hasDisabledBinding(copyButton.attrs)) {
      ctx.note('模板复制按钮已带 disabled 绑定（未做模板编译渲染，仅记录）')
    } else {
      ctx.note('模板复制按钮没有 disabled 绑定；行为门禁已由本用例验证，按钮禁用态待实现后确认')
    }
    return '正常展示点击复制 2 次，均只写当前票码；阻塞与核对中复制无效；无自动复制'
  })

  define('XT-27', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '二维码绘制')
    assert.equal(h.page.matrix.text, h.page.ticketCode, '二维码内容应等于当前票码')
    assert.ok(h.page.matrix.size >= 21, '二维码矩阵尺寸应至少为 21')
    assert.equal(h.page.matrix.modules.length, h.page.matrix.size, '二维码行数应与尺寸一致')

    const canvas = h.env.canvas
    const rects = canvas.rects
    assert.ok(rects.length > 0, '应通过 canvas 绘制二维码')
    assert.ok(rects.some((item) => /fff|white/i.test(item.fill)), '应有白色背景填充')
    assert.ok(rects.some((item) => /000|black/i.test(item.fill)), '应有黑色模块填充')
    const drawLimit = Math.max(300, canvas.node.width || 300)
    assert.ok(rects.every((item) => item.x >= 0 && item.y >= 0 && item.x + item.w <= drawLimit + 0.001 && item.y + item.h <= drawLimit + 0.001),
      '绘制内容不得超出画布范围（逻辑坐标 300px，或按 dpr 放大后的物理坐标）')
    assert.ok(canvas.contexts > 0, '应获取画布上下文')

    const networkBase = h.net.count('issuance')
    const storageBase = h.env.calls.storageWrites.length
    const redraw = resolveAction(h.page, TICKET_REL, 'redraw', ctx)
    if (redraw) {
      const before = canvas.rects.length
      h.page[redraw.name](0)
      await settle()
      assert.ok(canvas.rects.length > before, '点击“重新绘制二维码”应重新绘制')
      assert.equal(h.net.count('issuance'), networkBase, '重绘二维码不得发起网络请求')
      assert.equal(h.env.calls.storageWrites.length, storageBase, '重绘二维码不得写本地存储')
    } else {
      ctx.note('未找到“重新绘制二维码”入口；重绘检查跳过（不影响成功出示时的绘制断言）')
    }

    const closedHolder = { issuance: ok(makeIssuance([closedTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const closed = setupTicket(ctx, closedHolder)
    signIn(ctx, closed.env, 'alice', 'token-a')
    openTicketPage(closed.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assert.equal(closed.env.canvas.rects.length, 0, '阻塞态不得绘制二维码')
    return '矩阵内容=票码；canvas 有白底与黑色模块且不越界；阻塞不绘制；重绘不联网、不写存储'
  })

  define('XT-28', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    const next = resolveAction(h.page, TICKET_REL, 'next', ctx)
    assert.ok(next, '应存在“下一张”入口')
    h.page[next.name]()
    await settle()
    const copy = resolveAction(h.page, TICKET_REL, 'copy', ctx)
    assert.ok(copy, '应存在“复制”入口')
    h.page[copy.name]()
    await settle()

    const storageBlob = JSON.stringify(h.env.snapshot())
    const writeBlob = JSON.stringify(h.env.calls.storageWrites)
    const navigateBlob = JSON.stringify(h.env.calls.navigate)
    const requestBlob = JSON.stringify(h.env.calls.requests)
    const networkBlob = JSON.stringify(h.net.calls.map((call) => ({ kind: call.kind, orderNo: call.orderNo, token: call.token })))
    const consoleBlob = JSON.stringify(h.env.consoleLines)
    for (const [label, blob] of [
      ['持久存储', storageBlob], ['存储写入', writeBlob], ['页面跳转 URL', navigateBlob],
      ['uni.request', requestBlob], ['注入网络请求', networkBlob], ['console 日志', consoleBlob],
    ]) {
      assert.ok(!/ET-[0-9A-F]{32}/.test(blob), '票码不得出现在' + label + '中')
    }
    assert.ok(!/ticketCode/i.test(storageBlob), '持久存储的键/值不得包含 ticketCode 字段')
    assert.ok(!/ticketCode/i.test(writeBlob), '存储写入不得包含 ticketCode 字段')
    return '展示→切票→显式复制之后，持久存储/存储写入/跳转 URL/网络请求/日志均无票码；剪贴板仅用户显式复制'
  })

  define('XT-29', async (ctx) => {
    const source = readSource(TICKET_REL)
    assert.ok(!/checker\/redemptions|\/redemptions\/(?:preview|confirm)/i.test(source),
      '票面展示页不应引用核销预检/确认接口')
    assert.ok(!/method\s*:\s*['"]post['"]/i.test(source), '票面展示页不应发起 POST 写请求')
    assert.ok(/fetchIssuance/.test(source) && /fetchOrder/.test(source), '票面页应使用只读的出票/订单查询')
    return '静态检查：ticket.vue 无核销/redemptions 路径、无 POST 写法，仅用 fetchIssuance/fetchOrder 只读查询'
  })

  define('XT-30', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '初始')
    const base = h.net.count('issuance')

    // 停留在票面期间，核销台把第 1 张核销（只改服务器状态，不触碰页面）。
    holder.issuance = ok(makeIssuance([usedTicket(1), makeTicket(2)]))
    await advance(ctx, 30001)
    assert.ok(h.net.count('issuance') > base, '停留期间应进行 30 秒复核')
    assert.equal(h.page.blocked, true, '复核发现已核销后应进入阻塞态')
    assertHidden(h.page, '远端核销后')
    assert.ok(/已核销/.test(pageText(h.page)), '应提示已核销')
    assert.equal(h.page.usedCount, 1, '票面进度应更新为已核销 1/2')
    assert.equal(h.page.ticketCount, 2, '票面总票数应为 2')
    assertCopyBlocked(h, h.page, '远端核销后', ctx)
    return '远端把第 1 张核销后，30 秒复核返回：立刻隐藏票码/二维码、禁止复制、文案提示已核销'
  })

  define('XT-31', async (ctx) => {
    const template = templateOf(TICKET_REL)
    const blockedIndex = template.search(/v-if=["']blocked["']/)
    assert.ok(blockedIndex >= 0, '模板缺少 blocked 分支')
    const codeIndex = template.indexOf('ticketCode', blockedIndex)
    assert.ok(codeIndex > blockedIndex, '正常展示分支应在 blocked 分支之后引用 ticketCode')
    const normalIndex = template.lastIndexOf('v-else', codeIndex)
    assert.ok(normalIndex > blockedIndex, '未找到 blocked 之后的正常展示分支（v-else）')
    const blockedRegion = template.slice(blockedIndex, normalIndex)
    const normalRegion = template.slice(normalIndex)
    assert.ok(!/ticketCode/.test(blockedRegion), '阻塞分支不得引用 ticketCode')
    assert.ok(!/<canvas\b|canvas-id/i.test(blockedRegion), '阻塞分支不得包含二维码画布')
    assert.ok(/ticketCode/.test(normalRegion), '正常分支应展示 ticketCode')
    assert.ok(/<canvas\b|canvas-id/i.test(normalRegion), '正常分支应包含二维码画布')
    const copyButton = findButtonByLabel(TICKET_REL, /复制票码|复制/)
    if (copyButton && !hasDisabledBinding(copyButton.attrs)) {
      ctx.note('复制按钮无 disabled 绑定；阻塞/核对/隐藏状态由整个正常分支不渲染来保证，按钮禁用态待实现后确认')
    }
    return '源码模板：blocked 分支不含 ticketCode/画布，正常分支才包含（静态检查，不等于真机渲染）'
  })

  define('XT-32', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '联网初始')
    assert.ok(h.env.calls.networkOn >= 1 && h.env.listenerCount() === 1,
      'onShow 应注册一个网络状态监听（on=' + h.env.calls.networkOn + '，active=' + h.env.listenerCount() + '）')

    // 一次在途核对：断网后它迟到的成功响应不得回填。
    const auto = autoHandler(holder)
    let holding = true
    h.net.setHandler((call) => (holding && call.kind === 'issuance') ? undefined : auto(call))
    lifecycle(h.page, 'onShow')
    await settle()
    const pending = h.net.pending('issuance')
    assert.ok(pending.length >= 1, '应存在挂起的核对请求')
    const oldCall = pending[pending.length - 1]

    h.env.emitNetwork(false)
    await settle()
    assertHidden(h.page, 'offline 事件后')
    assert.equal(h.page.verifying, false, 'offline 后不应停留在核对中')
    assert.ok(/网络/.test(String(h.page.error || '')), 'offline 应提示网络断开')
    assert.ok(/网络/.test(pageText(h.page)), 'offline 文案应包含网络提示')
    assert.equal(ctx.clock.pendingCount(), 0, 'offline 事件必须清空 refresh/render/session 定时器')
    const offlineBase = h.net.count('issuance')
    await advance(ctx, 60000)
    assert.equal(h.net.count('issuance'), offlineBase, 'offline 期间不得继续 30 秒复核或发起请求')
    assertHidden(h.page, 'offline 60 秒后')

    oldCall.reply(holder.issuance)
    await settle()
    assertHidden(h.page, 'offline 后旧成功响应迟到')
    assert.ok(/网络/.test(String(h.page.error || '')), '断网后的旧响应不得覆盖网络提示')
    assert.equal(h.page.blocked, false, '断网不应把页面变成票状态阻塞')

    assertCopyBlocked(h, h.page, 'offline 状态', ctx)

    holding = false
    h.net.setHandler(auto)
    h.env.emitNetwork(true)
    await settle()
    assert.ok(h.net.count('issuance') > offlineBase, 'online 后应重新核对')
    assertDisplayed(h.page, 'online 恢复后')
    assert.equal(h.page.ticketCode, ticketCode(1), 'online 恢复后应显示当前第 1 张')
    assert.equal(h.page.error, '', 'online 恢复成功后应清除错误')
    return 'offline：立即清码/清定时器/禁复制/提示网络，迟到 200 与 60 秒等待均不回填；online 重查后恢复'
  })

  define('XT-33', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '初始')
    assert.equal(h.env.listenerCount(), 1, '首次 onShow 后应只有一个生效的网络监听')
    assert.equal(h.env.calls.networkOn, 1, '首次 onShow 应调用一次 onNetworkStatusChange')

    lifecycle(h.page, 'onHide')
    assert.equal(h.env.listenerCount(), 0, 'onHide 必须解绑网络监听')
    assert.equal(h.env.calls.networkOff, 1, 'onHide 应调用 offNetworkStatusChange')
    const onBeforeShow = h.env.calls.networkOn
    lifecycle(h.page, 'onShow')
    await settle()
    assert.equal(h.env.listenerCount(), 1, '再次 onShow 应重新注册且只保留一个监听')
    assert.ok(h.env.calls.networkOn > onBeforeShow, '再次 onShow 应重新调用 onNetworkStatusChange')
    assertDisplayed(h.page, '重新回前台')

    lifecycle(h.page, 'onUnload')
    assert.equal(h.env.listenerCount(), 0, 'onUnload 必须解绑网络监听')
    assert.ok(h.env.calls.networkOff >= 2, 'onUnload 应再次调用 offNetworkStatusChange')
    assertHidden(h.page, 'onUnload 后')
    return '监听：onShow 注册 1 个；onHide 解绑（off=1）；onShow 再注册 1 个；onUnload 再解绑；无重复/泄漏监听'
  })

  define('XT-34', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '初始第 1 张')
    assert.equal(h.page.ticketCode, ticketCode(1), '初始应显示第 1 张')
    assert.equal(h.page.matrix.text, ticketCode(1), '初始矩阵应来自第 1 张票码')
    assertCanvasSelfContained(h.env, '初始第 1 张')

    const canvas = h.env.canvas
    const sessionsInitial = canvas.sessions.length
    const checksum1 = canvas.rasterChecksum()

    // 1) 当前第 1 张被核销 → 阻塞态：不得重绘，也不得复用旧矩阵。
    holder.issuance = ok(makeIssuance([usedTicket(1), makeTicket(2)]))
    lifecycle(h.page, 'onShow')
    await settle()
    assert.equal(h.page.blocked, true, '第 1 张已核销应阻塞')
    assertHidden(h.page, '已核销阻塞')
    assert.equal(h.page.matrix, null, '阻塞态矩阵应为空，不得复用旧矩阵')
    assert.equal(h.page.usedCount, 1, '票面进度应为已核销 1/2')
    assert.equal(h.page.ticketCount, 2, '票面总票数应为 2')
    assert.equal(canvas.sessions.length, sessionsInitial, '阻塞态不得新建二维码渲染会话')
    assert.equal(canvas.rasterChecksum(), checksum1, '阻塞态不得重绘/改写持久画布')

    // 2) 切到未用的第 2 张 → 必须画出新矩阵，且旧像素被完整覆盖。
    h.page.switchTicket(2)
    await settle()
    assert.equal(h.page.ordinal, 2, '应切到第 2 张')
    assertDisplayed(h.page, '切到第 2 张')
    assert.equal(h.page.matrix.text, ticketCode(2), '重绘矩阵应来自第 2 张票码')
    assert.equal(canvas.sessions.length, sessionsInitial + 1, '切到新票应新建一次渲染会话')
    assertCanvasSelfContained(h.env, '第 2 张重绘')
    const checksum2 = canvas.rasterChecksum()
    assert.notEqual(checksum2, checksum1, '第 2 张二维码位图应与第 1 张不同（新矩阵而非旧像素）')
    const sessionsAfterSwitch = canvas.sessions.length

    // 3) 退票冻结 → 阻塞不重绘；恢复后重绘第 2 张，位图与干净渲染一致。
    holder.order = ok(makeOrder({ status: 'REFUND_REVIEWING' }))
    lifecycle(h.page, 'onShow')
    await settle()
    assert.equal(h.page.blocked, true, '退票冻结应阻塞')
    assert.equal(h.page.useState, 'REFUND_FROZEN', '派生状态应为 REFUND_FROZEN')
    assertHidden(h.page, '退票冻结')
    assert.equal(canvas.sessions.length, sessionsAfterSwitch, '冻结阻塞不得新建渲染会话')
    assert.equal(canvas.rasterChecksum(), checksum2, '冻结阻塞不得改写持久画布')

    holder.order = ok(makeOrder())
    lifecycle(h.page, 'onShow')
    await settle()
    assertDisplayed(h.page, '解冻恢复后')
    assert.equal(h.page.matrix.text, ticketCode(2), '解冻后矩阵仍应来自第 2 张')
    assert.equal(canvas.sessions.length, sessionsAfterSwitch + 1, '解冻恢复后应重新渲染')
    assertCanvasSelfContained(h.env, '解冻恢复')
    assert.equal(canvas.rasterChecksum(), checksum2, '解冻后的位图应与干净的第 2 张渲染一致，旧像素无残留')

    // 4) 当前第 2 张临时闭园 → 阻塞不重绘；恢复后重绘，位图一致。
    holder.issuance = ok(makeIssuance([usedTicket(1), closedTicket(2)]))
    lifecycle(h.page, 'onShow')
    await settle()
    assert.equal(h.page.blocked, true, '临时闭园应阻塞')
    assert.ok(/闭园/.test(pageText(h.page)), '闭园阻塞文案应包含闭园')
    assertHidden(h.page, '临时闭园')
    assert.equal(canvas.sessions.length, sessionsAfterSwitch + 1, '闭园阻塞不得新建渲染会话')
    assert.equal(canvas.rasterChecksum(), checksum2, '闭园阻塞不得改写持久画布')

    holder.issuance = ok(makeIssuance([usedTicket(1), makeTicket(2)]))
    lifecycle(h.page, 'onShow')
    await settle()
    assertDisplayed(h.page, '闭园恢复后')
    assert.equal(canvas.sessions.length, sessionsAfterSwitch + 2, '闭园恢复后应重新渲染')
    assertCanvasSelfContained(h.env, '闭园恢复')
    assert.equal(canvas.rasterChecksum(), checksum2, '闭园恢复后的位图应与干净的第 2 张渲染一致，旧像素无残留')
    return '已用/冻结/闭园阻塞期间渲染会话与位图均不变、矩阵为空；换票/恢复后每次新建渲染会话，自包含背景覆盖旧像素，位图与干净第 2 张一致'
  })

  define('XT-35', async (ctx) => {
    const holder = { issuance: ok(makeIssuance([makeTicket(1), makeTicket(2)])), order: ok(makeOrder()) }
    const h = setupTicket(ctx, holder)
    signIn(ctx, h.env, 'alice', 'token-a')
    openTicketPage(h.page, { orderNo: ORDER_NO, ordinal: '1' })
    await settle()
    assertDisplayed(h.page, '第 1 张')
    assert.equal(typeof h.page.switchTicket, 'function', '缺少 switchTicket 票序切换入口')
    assert.deepEqual(h.page.ticketChoices.map((item) => item.ordinal), [1, 2], '应能看到本单两张票的票序')

    const auto = autoHandler(holder)
    let holding = true
    h.net.setHandler((call) => (holding && call.kind === 'issuance') ? undefined : auto(call))
    const issuanceBefore = h.net.count('issuance')
    h.page.switchTicket(2)

    // 同步阶段：先清旧码/旧矩阵，再让请求发出；等待期间不能复制。
    assert.equal(h.page.ordinal, 2, '切换应先更新票序')
    assertHidden(h.page, '切换请求未返回时')
    assert.equal(h.page.verifying, true, '切换后核对应处于进行中')
    assertCopyBlocked(h, h.page, '切换请求未返回时', ctx)
    await settle()
    const pending = h.net.pending('issuance')
    assert.ok(pending.length >= 1, '切换后应发起新的出票核对')
    assertHidden(h.page, '等待切换响应期间')
    assert.ok(h.net.count('issuance') > issuanceBefore, '切换后应重新请求，而不是复用旧票数据')

    holding = false
    for (const call of pending) call.reply(holder.issuance)
    await settle()
    assertDisplayed(h.page, '切换响应返回后')
    assert.equal(h.page.ordinal, 2, '响应后仍应为第 2 张')
    assert.equal(h.page.ticketCode, ticketCode(2), '应显示第 2 张票码')
    assert.equal(h.page.matrix.text, ticketCode(2), '矩阵应来自第 2 张票码')
    assert.equal(h.page.nextOrdinal, 1, '第 2 张的下一张未用应回绕到第 1 张')
    return 'switchTicket(2)：同步清空旧码/矩阵并禁复制；重新查询返回后才显示第 2 张；未复用旧票数据'
  })

  // -------------------------------------------------------------------------
  // 运行
  // -------------------------------------------------------------------------
  const selected = options.cases.length
    ? CASES.filter((item) => options.cases.includes(item.id))
    : CASES.filter((item) => item.kind === 'auto')
  const results = []

  for (const meta of selected) {
    const runner = runners.get(meta.id)
    if (!runner) {
      console.log('FAIL ' + meta.id + ' ' + meta.title + ' | 脚本未注册该自动用例')
      results.push({ id: meta.id, title: meta.title, status: 'FAIL', detail: '脚本未注册该自动用例', notes: [] })
      continue
    }
    const clock = createClock(T0)
    const realDateNow = Date.now
    Date.now = () => clock.now()
    const ctx = { mods, clock, notes: [] }
    ctx.note = (text) => { if (text) ctx.notes.push(String(text)) }
    try {
      const detail = await runner(ctx)
      const notes = ctx.notes.length ? ' | 备注: ' + ctx.notes.join('；') : ''
      console.log('PASS ' + meta.id + ' ' + meta.title + (detail ? ' | ' + detail : '') + notes)
      results.push({ id: meta.id, title: meta.title, status: 'PASS', detail: detail || '', notes: [...ctx.notes] })
    } catch (error) {
      if (error instanceof Skip) {
        console.log('SKIP ' + meta.id + ' ' + meta.title + ' | ' + error.message)
        results.push({ id: meta.id, title: meta.title, status: 'SKIP', detail: error.message, notes: [...ctx.notes] })
      } else {
        let message = String((error && error.message) || error).replace(/\s+/g, ' ').slice(0, 800)
        if (/is not defined/.test(message)) {
          message += '（页面可能新增了依赖标识符；请在 check-m55-ticket.cjs 的依赖注入处补充）'
        }
        const notes = ctx.notes.length ? ' | 备注: ' + ctx.notes.join('；') : ''
        console.log('FAIL ' + meta.id + ' ' + meta.title + ' | ' + message + notes)
        results.push({
          id: meta.id, title: meta.title, status: 'FAIL', detail: message,
          notes: [...ctx.notes], stack: error && error.stack ? String(error.stack).slice(0, 2000) : '',
        })
      }
    } finally {
      Date.now = realDateNow
      clock.clearAll()
    }
  }

  const passed = results.filter((item) => item.status === 'PASS').length
  const failed = results.filter((item) => item.status === 'FAIL')
  const skipped = results.filter((item) => item.status === 'SKIP')
  const manual = CASES.filter((item) => item.kind === 'manual').length
  console.log('# SUMMARY total=' + results.length + ' passed=' + passed + ' failed=' + failed.length +
    ' skipped=' + skipped.length + ' manual_pending=' + manual)
  if (failed.length) console.log('# FAILED_IDS ' + failed.map((item) => item.id).join(','))
  if (skipped.length) console.log('# SKIPPED_IDS ' + skipped.map((item) => item.id).join(','))

  let exitCode = failed.length ? 1 : 0
  if (options.strict && skipped.length) {
    console.log('# STRICT：存在 SKIP，按 --strict 返回非零')
    exitCode = 1
  }

  if (options.outPath) {
    const payload = {
      title: 'M5.5 微信电子票展示 Node VM 逻辑回归',
      generatedAt: new Date().toISOString(),
      node: process.version,
      repo: REPO,
      fixedClockStart: beijingIso(T0),
      command: process.argv.slice(2),
      capabilities,
      total: results.length,
      passed,
      failed: failed.length,
      skipped: skipped.length,
      manualPending: manual,
      results,
    }
    fs.mkdirSync(path.dirname(options.outPath), { recursive: true })
    fs.writeFileSync(options.outPath, JSON.stringify(payload, null, 2) + '\n', 'utf8')
    console.log('# OUT ' + options.outPath)
  }

  return exitCode
}

main().then((code) => {
  process.exitCode = code
}).catch((error) => {
  console.error('FATAL ' + (error && error.stack ? error.stack : String(error)))
  process.exitCode = 2
})
