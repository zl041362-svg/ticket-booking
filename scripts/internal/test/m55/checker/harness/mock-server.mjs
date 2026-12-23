// M5.5 核销台验收 · 本地 mock API + 静态站点
// 仅用于测试 2be69eb 的 admin-web 生产构建；不连接任何真实后端、数据库或用户服务。
// 所有账号、口令、票码都是本轮 mock 专用的虚构值，不代表真实系统凭据。

import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
export const DEFAULT_DIST = path.resolve(HERE, '..', 'dist-2be69eb')

export const MOCK_ACCOUNTS = {
  A: { key: 'A', username: 'chk-a', password: 'mock-pass-a', attractionCodes: ['M55A'] },
  B: { key: 'B', username: 'chk-b', password: 'mock-pass-b', attractionCodes: ['M55A'] },
}

export const MOCK_TICKETS = {
  A: 'ET-0A0B0C0D0E0F10111213141516171819',
  B: 'ET-1A1B1C1D1E1F20212223242526272829',
  C: 'ET-2A2B2C2D2E2F30313233343536373839',
  D: 'ET-3A3B3C3D3E3F40414243444546474849',
  E: 'ET-4A4B4C4D4E4F50515253545556575859',
  F: 'ET-5A5B5C5D5E5F60616263646566676869',
  G: 'ET-6A6B6C6D6E6F70717273747576777879',
  H: 'ET-7A7B7C7D7E7F80818283848586878889',
}

const ORDERS = {
  'TB-00000000000000000000000000000001': ['A', 'B'],
  'TB-00000000000000000000000000000002': ['C', 'D'],
  'TB-00000000000000000000000000000003': ['E', 'F'],
  'TB-00000000000000000000000000000004': ['G', 'H'],
}

function initialTickets() {
  const result = new Map()
  for (const [orderNo, aliases] of Object.entries(ORDERS)) {
    aliases.forEach((alias, index) => {
      const ticketCode = MOCK_TICKETS[alias]
      result.set(ticketCode, {
        ticketCode,
        alias,
        orderNo,
        ordinal: index + 1,
        ticketCount: aliases.length,
        status: 'UNUSED',
        attractionCode: 'M55A',
        attractionName: 'M5.5 模拟验收景区',
        redemptionNo: null,
        requestId: null,
      })
    })
  }
  return result
}

function ticketWindow() {
  const now = Date.now()
  return {
    startsAt: new Date(now - 30 * 60 * 1000).toISOString(),
    endsAt: new Date(now + 3 * 60 * 60 * 1000).toISOString(),
    salesCutoffAt: new Date(now - 35 * 60 * 1000).toISOString(),
  }
}

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.wasm': 'application/wasm',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.gif': 'image/gif',
  '.ico': 'image/x-icon',
  '.map': 'application/json; charset=utf-8',
  '.txt': 'text/plain; charset=utf-8',
}

const TICKET_PATTERN = /^ET-[A-F0-9]{32}$/
const REQUEST_PATTERN = /^[A-Za-z0-9_-]{1,64}$/

function json(response, status, data, extraHeaders = {}) {
  const body = JSON.stringify(data)
  response.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
    ...extraHeaders,
  })
  response.end(body)
}

async function readBody(request) {
  const chunks = []
  let size = 0
  for await (const chunk of request) {
    size += chunk.length
    if (size > 1024 * 1024) throw new Error('request body too large')
    chunks.push(chunk)
  }
  if (!chunks.length) return null
  try { return JSON.parse(Buffer.concat(chunks).toString('utf8')) } catch { return Symbol.for('invalid-json') }
}

function normalizeCode(value) {
  return typeof value === 'string' ? value.trim().toUpperCase() : ''
}

/**
 * @param {object} options
 * @param {string} [options.distDir] 生产构建目录（2be69eb 的 dist）
 * @param {number} options.port 固定端口（应为该支线独占且已确认空闲）
 * @param {string} [options.host]
 */
export async function startMockServer(options = {}) {
  const distDir = path.resolve(options.distDir || DEFAULT_DIST)
  const host = options.host || '127.0.0.1'
  const port = Number(options.port)
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('port 必须是显式有效端口')
  if (!fs.existsSync(path.join(distDir, 'index.html'))) throw new Error(`找不到构建入口：${path.join(distDir, 'index.html')}`)

  // 分页/静态文件根路径固定，保证路径穿越不会逃出构建目录。
  const root = fs.realpathSync(distDir)
  const accountsByUsername = new Map(Object.values(MOCK_ACCOUNTS).map((account) => [account.username, account]))

  const state = {
    tickets: initialTickets(),
    redemptions: new Map(), // `${accountKey}|${requestId}` -> { receipt, ticketCode, accountKey }
    tokens: new Map(), // token -> { accountKey, username, expiresAt }
    log: [],
    sequence: 0,
    nextToken: 0,
  }

  function resetState() {
    state.tickets = initialTickets()
    state.redemptions.clear()
    state.tokens.clear()
    state.log = []
    state.sequence = 0
    state.nextToken = 0
  }

  function logEntry(entry) {
    const seq = ++state.sequence
    const row = { seq, at: new Date().toISOString(), ...entry }
    state.log.push(row)
    return row
  }

  function auth(request) {
    const header = request.headers.authorization || ''
    const match = /^Bearer\s+(.+)$/i.exec(header)
    if (!match) return null
    const record = state.tokens.get(match[1])
    if (!record || record.expiresAt <= Date.now()) return null
    return record
  }

  function counts(entries = state.log) {
    const byKind = (kind) => entries.filter((entry) => entry.kind === kind)
    const confirms = byKind('confirm')
    const previews = byKind('preview')
    const lookups = byKind('lookup')
    return {
      previewCalls: previews.length,
      confirmCalls: confirms.length,
      confirmBackend2xx: confirms.filter((entry) => entry.status >= 200 && entry.status < 300).length,
      lookupCalls: lookups.length,
      lookupBackend2xx: lookups.filter((entry) => entry.status >= 200 && entry.status < 300).length,
      loginCalls: byKind('login').length,
      logoutCalls: byKind('logout').length,
      confirmRequestIds: [...new Set(confirms.map((entry) => entry.requestId).filter(Boolean))],
      lookupRequestIds: [...new Set(lookups.map((entry) => entry.requestId).filter(Boolean))],
      ticketCodesTouched: [...new Set([...previews, ...confirms].map((entry) => entry.ticketCode).filter(Boolean))],
    }
  }

  function snapshot() {
    const usedByOrder = new Map()
    for (const ticket of state.tickets.values()) {
      const current = usedByOrder.get(ticket.orderNo) || { used: 0, total: ticket.ticketCount }
      if (ticket.status === 'USED') current.used += 1
      usedByOrder.set(ticket.orderNo, current)
    }
    return {
      simulatedMock: true,
      tickets: [...state.tickets.values()].map((ticket) => ({
        alias: ticket.alias,
        ticketCodeMasked: `${ticket.ticketCode.slice(0, 7)}…${ticket.ticketCode.slice(-2)}`,
        ticketCode: ticket.ticketCode,
        orderNo: ticket.orderNo,
        ordinal: ticket.ordinal,
        ticketCount: ticket.ticketCount,
        status: ticket.status,
        redemptionNo: ticket.redemptionNo,
        requestId: ticket.requestId,
      })),
      orders: [...usedByOrder.entries()].map(([orderNo, value]) => ({ orderNo, usedCount: value.used, ticketCount: value.total })),
      redemptions: [...state.redemptions.entries()].map(([key, value]) => ({
        key,
        receipt: value.receipt,
      })),
      activeTokens: state.tokens.size,
      counts: counts(),
      log: state.log.map((entry) => ({ ...entry })),
    }
  }

  function staticFile(request, response, pathname) {
    let rel
    try { rel = decodeURIComponent(pathname) } catch { response.writeHead(400); response.end('bad path'); return }
    if (rel.includes('\0')) { response.writeHead(400); response.end('bad path'); return }
    let file = path.resolve(root, `.${rel === '/' ? '/index.html' : rel}`)
    if (!file.startsWith(root + path.sep) && file !== root) { response.writeHead(403); response.end('forbidden'); return }
    if (!fs.existsSync(file) || fs.statSync(file).isDirectory()) {
      const hasExtension = path.extname(rel) !== ''
      if (!hasExtension) file = path.join(root, 'index.html')
      else { response.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }); response.end('not found'); return }
    }
    const stat = fs.statSync(file)
    const type = MIME[path.extname(file).toLowerCase()] || 'application/octet-stream'
    response.writeHead(200, {
      'Content-Type': type,
      'Content-Length': stat.size,
      'Cache-Control': 'no-store',
    })
    if (request.method === 'HEAD') { response.end(); return }
    fs.createReadStream(file).pipe(response)
  }

  async function handleApi(request, response, url) {
    const pathname = url.pathname
    if (request.method === 'GET' && pathname.startsWith('/api/v1/sessions/')) {
      let code = ''
      try { code = decodeURIComponent(pathname.slice('/api/v1/sessions/'.length)) } catch { /* invalid */ }
      const window = ticketWindow()
      return json(response, 200, {
        code,
        attractionName: 'M5.5 模拟验收景区',
        quota: { capacity: 100, available: 90, reserved: 0, sold: 10 },
        startsAt: window.startsAt,
        endsAt: window.endsAt,
        salesCutoffAt: window.salesCutoffAt,
      })
    }

    if (request.method === 'POST' && pathname === '/api/v1/checker/auth/login') {
      const body = await readBody(request)
      const username = typeof body?.username === 'string' ? body.username.trim() : ''
      const account = accountsByUsername.get(username)
      const ok = Boolean(account && body?.password === account.password)
      logEntry({ kind: 'login', method: request.method, path: pathname, account: ok ? account.key : null, username, status: ok ? 200 : 401, code: ok ? null : 'INVALID_CREDENTIALS' })
      if (!ok) return json(response, 401, { code: 'INVALID_CREDENTIALS', detail: '账号或口令不正确' })
      const token = `mock-token-${account.key}-${++state.nextToken}-${crypto.randomBytes(6).toString('hex')}`
      const expiresAt = Date.now() + 2 * 60 * 60 * 1000
      state.tokens.set(token, { accountKey: account.key, username: account.username, expiresAt })
      return json(response, 200, {
        role: 'CHECKER',
        username: account.username,
        token,
        expiresAt: new Date(expiresAt).toISOString(),
        authorizedAttractionCodes: [...account.attractionCodes],
      })
    }

    if (request.method === 'POST' && pathname === '/api/v1/auth/logout') {
      const header = request.headers.authorization || ''
      const match = /^Bearer\s+(.+)$/i.exec(header)
      const record = match ? state.tokens.get(match[1]) : null
      if (record) state.tokens.delete(match[1])
      logEntry({ kind: 'logout', method: request.method, path: pathname, account: record?.accountKey || null, username: record?.username || null, status: record ? 204 : 401 })
      if (!record) return json(response, 401, { code: 'UNAUTHORIZED', detail: '核销员登录已失效，请重新登录。' })
      response.writeHead(204, { 'Cache-Control': 'no-store' })
      response.end()
      return
    }

    if (!pathname.startsWith('/api/v1/checker/redemptions/')) {
      return json(response, 404, { code: 'NOT_FOUND', detail: '接口不存在' })
    }

    const checker = auth(request)
    if (!checker) {
      logEntry({ kind: pathname.endsWith('/confirm') ? 'confirm' : pathname.endsWith('/preview') ? 'preview' : 'lookup', method: request.method, path: pathname, account: null, requestId: null, ticketCode: null, status: 401, code: 'UNAUTHORIZED' })
      return json(response, 401, { code: 'UNAUTHORIZED', detail: '核销员登录已失效，请重新登录。' })
    }

    if (request.method === 'POST' && pathname === '/api/v1/checker/redemptions/preview') {
      const body = await readBody(request)
      const ticketCode = normalizeCode(body?.ticketCode)
      if (!TICKET_PATTERN.test(ticketCode)) {
        logEntry({ kind: 'preview', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId: null, status: 400, code: 'INVALID_INPUT' })
        return json(response, 400, { code: 'INVALID_INPUT', detail: '电子票码格式无效' })
      }
      const ticket = state.tickets.get(ticketCode)
      if (!ticket) {
        logEntry({ kind: 'preview', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId: null, status: 404, code: 'TICKET_NOT_FOUND' })
        return json(response, 404, { code: 'TICKET_NOT_FOUND', detail: '未找到电子票' })
      }
      const window = ticketWindow()
      const usable = ticket.status === 'UNUSED'
      const code = usable ? null : ticket.status === 'USED' ? 'TICKET_ALREADY_USED' : 'TICKET_VOIDED'
      const detail = usable ? null : ticket.status === 'USED' ? '电子票已核销' : '电子票已作废'
      logEntry({ kind: 'preview', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId: null, status: 200, code, ticketStatus: ticket.status })
      return json(response, 200, {
        ticketCode,
        orderNo: ticket.orderNo,
        attractionCode: ticket.attractionCode,
        attractionName: ticket.attractionName,
        startsAt: window.startsAt,
        endsAt: window.endsAt,
        ticketStatus: ticket.status,
        canConfirm: usable,
        code,
        detail,
        canRedeem: usable,
        redeemReason: code,
        nextBoundaryAt: window.endsAt,
        ordinal: ticket.ordinal,
        ticketCount: ticket.ticketCount,
      })
    }

    if (request.method === 'POST' && pathname === '/api/v1/checker/redemptions/confirm') {
      const body = await readBody(request)
      const ticketCode = normalizeCode(body?.ticketCode)
      const requestId = typeof body?.requestId === 'string' ? body.requestId : ''
      if (!TICKET_PATTERN.test(ticketCode) || !REQUEST_PATTERN.test(requestId)) {
        logEntry({ kind: 'confirm', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId, status: 400, code: 'INVALID_INPUT' })
        return json(response, 400, { code: 'INVALID_INPUT', detail: '核销请求内容无效' })
      }
      const key = `${checker.accountKey}|${requestId}`
      const previous = state.redemptions.get(key)
      if (previous) {
        if (previous.ticketCode !== ticketCode) {
          logEntry({ kind: 'confirm', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId, status: 409, code: 'REQUEST_CONFLICT', replayed: false })
          return json(response, 409, { code: 'REQUEST_CONFLICT', detail: '请求标识已用于另一张票' })
        }
        logEntry({ kind: 'confirm', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId, status: 200, code: null, replayed: true })
        return json(response, 200, { ...previous.receipt, replayed: true })
      }
      const ticket = state.tickets.get(ticketCode)
      if (!ticket) {
        logEntry({ kind: 'confirm', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId, status: 404, code: 'TICKET_NOT_FOUND' })
        return json(response, 404, { code: 'TICKET_NOT_FOUND', detail: '未找到电子票' })
      }
      if (ticket.status !== 'UNUSED') {
        const code = ticket.status === 'USED' ? 'TICKET_ALREADY_USED' : 'TICKET_VOIDED'
        logEntry({ kind: 'confirm', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId, status: 409, code })
        return json(response, 409, { code, detail: ticket.status === 'USED' ? '电子票已核销' : '电子票已作废' })
      }
      const redemptionNo = `RD-${crypto.randomBytes(16).toString('hex').toUpperCase()}`
      const redeemedAt = new Date().toISOString()
      ticket.status = 'USED'
      ticket.redemptionNo = redemptionNo
      ticket.requestId = requestId
      const usedCount = [...state.tickets.values()].filter((item) => item.orderNo === ticket.orderNo && item.status === 'USED').length
      const receipt = {
        redemptionNo, requestId, ticketCode, orderNo: ticket.orderNo,
        attractionCode: ticket.attractionCode, checkerUsername: checker.username,
        redeemedAt, usedCount, ticketCount: ticket.ticketCount, replayed: false,
      }
      state.redemptions.set(key, { receipt: { ...receipt }, ticketCode, accountKey: checker.accountKey })
      logEntry({ kind: 'confirm', method: 'POST', path: pathname, account: checker.accountKey, username: checker.username, ticketCode, requestId, status: 201, code: null, replayed: false, redemptionNo })
      return json(response, 201, receipt)
    }

    const lookup = /^\/api\/v1\/checker\/redemptions\/by-request\/([^/]+)$/.exec(pathname)
    if (request.method === 'GET' && lookup) {
      let requestId = ''
      try { requestId = decodeURIComponent(lookup[1]) } catch { /* invalid */ }
      const key = `${checker.accountKey}|${requestId}`
      const record = state.redemptions.get(key)
      if (!record) {
        logEntry({ kind: 'lookup', method: 'GET', path: pathname, account: checker.accountKey, username: checker.username, requestId, ticketCode: null, status: 404, code: 'REDEMPTION_NOT_FOUND' })
        return json(response, 404, { code: 'REDEMPTION_NOT_FOUND', detail: '未查到该请求的成功核销记录' })
      }
      logEntry({ kind: 'lookup', method: 'GET', path: pathname, account: checker.accountKey, username: checker.username, requestId, ticketCode: record.ticketCode, status: 200, code: null, replayed: true, redemptionNo: record.receipt.redemptionNo })
      return json(response, 200, { ...record.receipt, replayed: true })
    }

    return json(response, 404, { code: 'NOT_FOUND', detail: '接口不存在' })
  }

  const server = http.createServer(async (request, response) => {
    try {
      const url = new URL(request.url, `http://${host}:${port}`)
      if (url.pathname.startsWith('/api/')) { await handleApi(request, response, url); return }
      if (request.method !== 'GET' && request.method !== 'HEAD') {
        response.writeHead(405, { Allow: 'GET, HEAD' }); response.end('method not allowed'); return
      }
      staticFile(request, response, url.pathname)
    } catch (error) {
      if (!response.headersSent) json(response, 500, { code: 'MOCK_SERVER_ERROR', detail: String(error?.message || error) })
      else response.destroy()
    }
  })

  await new Promise((resolve, reject) => {
    const onError = (error) => reject(error)
    server.once('error', onError)
    server.listen(port, host, () => {
      server.off('error', onError)
      resolve()
    })
  })

  return {
    url: `http://${host}:${port}`,
    port,
    host,
    distDir,
    state,
    accounts: MOCK_ACCOUNTS,
    tickets: MOCK_TICKETS,
    resetState,
    counts: (sinceSequence = 0) => counts(state.log.filter((entry) => entry.seq > sinceSequence)),
    logSince: (sinceSequence = 0) => state.log.filter((entry) => entry.seq > sinceSequence).map((entry) => ({ ...entry })),
    currentSequence: () => state.sequence,
    snapshot,
    invalidateTokens() { state.tokens.clear() },
    setTicketStatus(ticketCode, status) {
      const ticket = state.tickets.get(ticketCode)
      if (!ticket) throw new Error(`未知 mock 票：${ticketCode}`)
      ticket.status = status
    },
    async close() {
      server.closeAllConnections?.()
      await new Promise((resolve) => server.close(resolve))
    },
  }
}
