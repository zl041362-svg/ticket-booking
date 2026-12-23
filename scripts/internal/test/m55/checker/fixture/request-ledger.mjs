// M5.5 核销台验收 · 预检/确认/回查请求账本与丢响应注入
// 只依赖接口路径，不依赖产品 UI selector。页面发出的请求照常走真实网络；
// 账本在 Playwright 侧旁路记录，只作 HTTP 计数证据，最终仍需服务端访问日志/隔离库复核。

const CHECKER_PREFIX = '/api/v1/checker/redemptions/'

function classify(pathname) {
  if (pathname.endsWith('/checker/redemptions/preview')) return 'preview'
  if (pathname.endsWith('/checker/redemptions/confirm')) return 'confirm'
  if (pathname.includes('/checker/redemptions/by-request/')) return 'lookup'
  return 'other'
}

function parseJson(text) {
  if (!text) return null
  try { return JSON.parse(text) } catch { return null }
}

function requestIdFromPath(pathname) {
  const index = pathname.indexOf('/by-request/')
  if (index < 0) return null
  try { return decodeURIComponent(pathname.slice(index + '/by-request/'.length)) } catch { return null }
}

function newEntry(sequence, request) {
  let url
  try { url = new URL(request.url()) } catch { url = new URL('http://invalid/') }
  const body = parseJson(request.postData())
  const kind = classify(url.pathname)
  return {
    seq: sequence,
    kind,
    method: request.method(),
    path: url.pathname,
    issuedAt: Date.now(),
    respondedAt: null,
    failedAt: null,
    requestId: body?.requestId ?? requestIdFromPath(url.pathname) ?? null,
    ticketCode: body?.ticketCode ?? null,
    status: null,
    ok: null,
    droppedResponse: false,
    responseDroppedAt: null,
    pageResponseSeen: false,
    error: null,
    responseBody: null,
    backendResponse: null,
  }
}

export function summarizeLedger(entries) {
  const summary = {
    total: entries.length,
    previewIssued: 0, previewPageResponses: 0, previewBackend2xx: 0,
    confirmIssued: 0, confirmPageResponses: 0, confirmBackend2xx: 0,
    lookupIssued: 0, lookupPageResponses: 0, lookupBackend2xx: 0,
    failed: 0, droppedResponses: 0,
    confirmRequestIds: [], lookupRequestIds: [],
  }
  for (const entry of entries) {
    if (entry.kind === 'preview') {
      summary.previewIssued += 1
      if (entry.pageResponseSeen) summary.previewPageResponses += 1
      if (entry.status >= 200 && entry.status < 300) summary.previewBackend2xx += 1
    } else if (entry.kind === 'confirm') {
      summary.confirmIssued += 1
      if (entry.pageResponseSeen) summary.confirmPageResponses += 1
      if (entry.status >= 200 && entry.status < 300) summary.confirmBackend2xx += 1
      if (entry.requestId && !summary.confirmRequestIds.includes(entry.requestId)) summary.confirmRequestIds.push(entry.requestId)
    } else if (entry.kind === 'lookup') {
      summary.lookupIssued += 1
      if (entry.pageResponseSeen) summary.lookupPageResponses += 1
      if (entry.status >= 200 && entry.status < 300) summary.lookupBackend2xx += 1
      if (entry.requestId && !summary.lookupRequestIds.includes(entry.requestId)) summary.lookupRequestIds.push(entry.requestId)
    }
    if (entry.error) summary.failed += 1
    if (entry.droppedResponse) summary.droppedResponses += 1
  }
  return summary
}

/**
 * 挂到 Playwright page 上，记录核销台三个接口的页面请求。
 * @param {import('playwright-core').Page} page
 */
export function attachCheckerRequestLedger(page) {
  const entries = []
  const byRequest = new Map()
  let sequence = 0

  function ingest(request) {
    let url
    try { url = new URL(request.url()) } catch { return null }
    if (!url.pathname.startsWith(CHECKER_PREFIX)) return null
    if (byRequest.has(request)) return byRequest.get(request)
    const entry = newEntry(++sequence, request)
    entries.push(entry)
    byRequest.set(request, entry)
    return entry
  }

  const onRequest = (request) => { ingest(request) }

  const onResponse = async (response) => {
    const request = response.request()
    const entry = byRequest.get(request)
    if (!entry) return
    entry.status = response.status()
    entry.ok = response.ok()
    entry.respondedAt = Date.now()
    entry.pageResponseSeen = true
    try { entry.responseBody = await response.json() } catch { entry.responseBody = null }
  }

  const onFailed = (request) => {
    const entry = byRequest.get(request)
    if (!entry) return
    entry.failedAt = Date.now()
    entry.error = request.failure()?.errorText || 'requestfailed'
  }

  page.on('request', onRequest)
  page.on('response', onResponse)
  page.on('requestfailed', onFailed)

  function clone(entry) {
    return {
      ...entry,
      responseBody: entry.responseBody ? JSON.parse(JSON.stringify(entry.responseBody)) : null,
      backendResponse: entry.backendResponse ? JSON.parse(JSON.stringify(entry.backendResponse)) : null,
    }
  }

  function mark(label = '') {
    return { label, index: entries.length, at: Date.now() }
  }

  function since(marker) {
    return entries.slice(marker?.index || 0)
  }

  return {
    entries,
    mark,
    since,
    snapshot: (marker) => (marker ? since(marker) : entries).map(clone),
    summary: (marker) => summarizeLedger(marker ? since(marker) : entries),
    /**
     * route.fetch() 已经拿到后端响应但随后 abort 时，页面不会收到 response 事件。
     * 这里把后端实际状态和响应体补记到同一请求条目，用于区分“未到后端”和“已落库但响应丢失”。
     */
    noteDroppedResponse(request, { status, body }) {
      const entry = byRequest.get(request) || ingest(request)
      if (!entry) return null
      entry.droppedResponse = true
      entry.responseDroppedAt = Date.now()
      if (Number.isInteger(status)) {
        entry.status = status
        entry.ok = status >= 200 && status < 300
      }
      entry.backendResponse = parseJson(body) ?? body ?? null
      return entry
    },
    dispose() {
      page.off('request', onRequest)
      page.off('response', onResponse)
      page.off('requestfailed', onFailed)
    },
  }
}

function timeoutPromise(ms, message) {
  return new Promise((_, reject) => {
    const timer = setTimeout(() => reject(new Error(message)), ms)
    timer.unref?.()
  })
}

/**
 * 让下一次确认请求到达后端后丢弃响应（不是让请求不到后端）。
 * 用法：const drop = await dropNextConfirmResponse(page, {ledger});
 *       点击/触发页面确认；const sent = await drop.hit(); // 后端已处理、页面侧失败
 * 该函数只拦截 confirm；页面随后发出的 GET by-request 回查会按正常路径通过。
 */
export async function dropNextConfirmResponse(page, { ledger, timeoutMs = 12000 } = {}) {
  const pattern = '**/api/v1/checker/redemptions/confirm'
  let resolveHit
  let rejectHit
  const hit = new Promise((resolve, reject) => { resolveHit = resolve; rejectHit = reject })
  let handled = false

  const handler = async (route) => {
    handled = true
    const request = route.request()
    try {
      const response = await route.fetch()
      const status = response.status()
      const body = await response.text()
      let parsed = null
      try { parsed = JSON.parse(body) } catch { /* non-JSON */ }
      ledger?.noteDroppedResponse?.(request, { status, body })
      await route.abort('failed')
      resolveHit({
        status,
        body: parsed ?? body,
        method: request.method(),
        url: request.url(),
        requestId: parseJson(request.postData())?.requestId ?? null,
        ticketCode: parseJson(request.postData())?.ticketCode ?? null,
        at: Date.now(),
      })
    } catch (error) {
      try { await route.abort('failed') } catch { /* route already closed */ }
      rejectHit(error)
    }
  }

  await page.route(pattern, handler, { times: 1 })

  return {
    hit: (waitMs = timeoutMs) => Promise.race([
      hit,
      timeoutPromise(waitMs, '等待丢失响应的确认请求超时；页面可能没有发出确认'),
    ]),
    wasHandled: () => handled,
    async dispose() {
      try { await page.unroute(pattern, handler) } catch { /* times:1 已移除 */ }
    },
  }
}
