'use strict'

const { jsonClone, sleep, waitUntil } = require('./common.cjs')
const { summarize } = require('./fixtures.cjs')

function errorBody(status, code, detail) {
  return { status, code, detail }
}

function safeJson(request) {
  try { return request.postDataJSON() } catch { return null }
}

function createTouristWorld({ now, accounts, baseUrl }) {
  const world = {
    now,
    // 默认与 page.clock 同步；对照用例可把它设为明显不同的服务端时间，模拟 Date 头与本地时钟不同频。
    responseDateMs: null,
    baseUrl: String(baseUrl).replace(/\/+$/, ''),
    accounts: [...accounts],
    hooks: [],
    requests: [],
    seq: 0,
    flags: {},
  }

  world.account = (username) => world.accounts.find((item) => item.username === username)
  world.accountByToken = (token) => world.accounts.find((item) => item.token === token)
  world.advance = (ms) => { world.now += ms }
  world.use = (fn) => {
    world.hooks.push(fn)
    return () => {
      const index = world.hooks.indexOf(fn)
      if (index >= 0) world.hooks.splice(index, 1)
    }
  }
  world.count = (kind) => world.requests.filter((item) => item.kind === kind).length
  world.requestsOf = (kind) => world.requests.filter((item) => item.kind === kind)

  /**
   * 扣住接下来 times 个 kind 请求，直到测试 release()。release 可带覆盖响应
   * （例如旧快照、401、中止）用于“迟到响应 / 换号后旧响应”场景。
   */
  world.hold = (kind, { times = 1 } = {}) => {
    const gate = {
      kind, times, used: 0, count: 0, arrivals: [], pending: [], queued: [],
    }
    world.hooks.push(async (ctx) => {
      if (ctx.kind !== kind || gate.used >= gate.times) return undefined
      gate.used += 1
      gate.count += 1
      gate.arrivals.push(ctx)
      const next = gate.pending.length
        ? gate.pending.shift()
        : gate.queued.length
          ? gate.queued.shift()
          : await new Promise((resolve) => gate.pending.push(resolve))
      return next
    })
    gate.waitFor = (n = 1, timeoutMs = 15000) => waitUntil(
      () => gate.count >= n, timeoutMs, `等待第 ${n} 个 ${kind} 请求到达`, 25,
    ).then(() => gate.arrivals[n - 1])
    const releaseOne = (descriptor) => {
      if (gate.pending.length) gate.pending.shift()(descriptor)
      else gate.queued.push(descriptor)
    }
    gate.release = releaseOne
    gate.releaseAll = (descriptor) => {
      while (gate.pending.length) gate.pending.shift()(descriptor)
      if (descriptor !== undefined) gate.queued.push(descriptor)
    }
    return gate
  }

  world.handle = async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const method = request.method()
    const segments = url.pathname.split('/').filter(Boolean)
    const body = method === 'GET' ? null : safeJson(request)
    const authorization = request.headers().authorization || ''
    const token = authorization.startsWith('Bearer ') ? authorization.slice(7) : ''
    const entry = {
      seq: ++world.seq,
      kind: 'unknown',
      method,
      path: url.pathname + url.search,
      token: token || null,
      user: null,
      at: new Date(world.now).toISOString(),
      body,
      status: null,
      aborted: false,
    }
    world.requests.push(entry)

    const ctx = {
      world, request, route, method, path: url.pathname, query: url.searchParams, body, token,
      kind: 'unknown', account: null, defaultStatus: 200, defaultBody: null,
    }

    const unauthorized = () => {
      ctx.defaultStatus = 401
      ctx.defaultBody = errorBody(401, 'UNAUTHENTICATED', '登录已失效，请重新登录')
    }

    try {
      if (segments[0] !== 'api' || segments[1] !== 'v1') {
        throw new Error(`非预期路径 ${url.pathname}`)
      }
      const rest = segments.slice(2)
      if (rest[0] === 'auth' && rest[1] === 'login' && method === 'POST') {
        ctx.kind = 'login'
        const account = world.accounts.find((item) => item.username === body?.username && item.password === body?.password)
        if (!account) {
          ctx.defaultStatus = 401
          ctx.defaultBody = errorBody(401, 'INVALID_CREDENTIALS', '用户名或密码错误')
        } else {
          ctx.defaultBody = {
            id: account.id,
            username: account.username,
            role: 'TOURIST',
            token: account.token,
            expiresAt: new Date(account.expiresAt).toISOString(),
          }
        }
      } else if (rest[0] === 'auth' && rest[1] === 'logout' && method === 'POST') {
        ctx.kind = 'logout'
        ctx.defaultStatus = 204
        ctx.defaultBody = null
      } else if (rest[0] === 'orders') {
        const inner = rest.slice(1)
        const issuer = token ? world.accountByToken(token) : null
        if (!issuer) {
          unauthorized()
          ctx.kind = issuer ? 'order' : 'unauthorized'
        } else if (issuer.expiresAt && world.now >= issuer.expiresAt) {
          unauthorized()
          ctx.kind = 'order'
        } else {
          ctx.token = token
          ctx.account = issuer
          entry.user = issuer.username
          if (inner.length === 0 && method === 'GET') {
            ctx.kind = 'sessionCheck'
            const group = url.searchParams.get('statusGroup') || 'ALL'
            let items = Object.values(issuer.orders).map(summarize)
            if (group === 'PAID') items = items.filter((item) => item.status === 'PAID')
            else if (group === 'REFUND_PROCESSING') items = items.filter((item) => ['REFUND_REVIEWING', 'REFUNDING'].includes(item.status))
            else if (group === 'REFUNDED') items = items.filter((item) => item.status === 'REFUNDED')
            else if (group === 'CLOSED') items = items.filter((item) => item.status === 'CLOSED')
            else if (group === 'PENDING_PAYMENT') items = items.filter((item) => item.status === 'PENDING_PAYMENT')
            ctx.defaultBody = { items, nextCursor: null }
          } else if (inner.length === 1 && method === 'GET') {
            ctx.kind = 'order'
            const bundle = issuer.orders[decodeURIComponent(inner[0])]
            if (!bundle) {
              ctx.defaultStatus = 404
              ctx.defaultBody = errorBody(404, 'NOT_FOUND', '未找到该订单')
            } else {
              ctx.defaultBody = bundle.order
            }
          } else if (inner.length === 2 && inner[1] === 'issuance' && method === 'GET') {
            ctx.kind = 'issuance'
            const bundle = issuer.orders[decodeURIComponent(inner[0])]
            if (!bundle) {
              ctx.defaultStatus = 404
              ctx.defaultBody = errorBody(404, 'NOT_FOUND', '未找到该订单')
            } else {
              ctx.defaultBody = bundle.issuance
            }
          } else if (inner.length === 2 && inner[1] === 'refund' && method === 'GET') {
            ctx.kind = 'refund'
            const bundle = issuer.orders[decodeURIComponent(inner[0])]
            if (!bundle) {
              ctx.defaultStatus = 404
              ctx.defaultBody = errorBody(404, 'NOT_FOUND', '未找到该订单')
            } else {
              ctx.defaultBody = bundle.refund
            }
          } else {
            ctx.defaultStatus = 404
            ctx.defaultBody = errorBody(404, 'NOT_FOUND', '测试 mock 未覆盖该接口')
          }
        }
      } else {
        ctx.defaultStatus = 404
        ctx.defaultBody = errorBody(404, 'NOT_FOUND', '测试 mock 未覆盖该接口')
      }
      if (ctx.kind === 'unknown') ctx.kind = rest[0] === 'orders' ? 'order' : (rest[0] || 'unknown')
    } catch (error) {
      ctx.defaultStatus = 500
      ctx.defaultBody = errorBody(500, 'MOCK_ERROR', `测试 mock 异常：${error.message}`)
    }

    entry.kind = ctx.kind
    const responseDate = new Date(world.responseDateMs ?? world.now)
    entry.responseDate = responseDate.toISOString()
    ctx.defaultBody = jsonClone(ctx.defaultBody)

    let descriptor
    try {
      for (const hook of [...world.hooks]) {
        const result = await hook(ctx)
        if (result) {
          descriptor = result
          break
        }
      }
    } catch (error) {
      descriptor = {
        status: 500,
        body: errorBody(500, 'MOCK_HOOK_ERROR', `测试钩子异常：${error.message}`),
      }
    }
    if (!descriptor) descriptor = { status: ctx.defaultStatus, body: ctx.defaultBody }
    if (descriptor.delayMs) await sleep(descriptor.delayMs)

    try {
      if (descriptor.abort) {
        entry.status = 0
        entry.aborted = true
        await route.abort('failed')
        return
      }
      const status = descriptor.status ?? ctx.defaultStatus
      const headers = {
        'Content-Type': 'application/json; charset=utf-8',
        'Cache-Control': 'no-store',
        Date: responseDate.toUTCString(),
        ...(descriptor.headers || {}),
      }
      entry.status = status
      if (status === 204) {
        await route.fulfill({ status, headers })
      } else {
        await route.fulfill({ status, headers, body: JSON.stringify(descriptor.body) })
      }
    } catch (error) {
      entry.error = error.message
      entry.status = entry.status ?? 0
    }
  }

  return world
}

module.exports = { createTouristWorld }
