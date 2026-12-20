// Run via Invoke-M55Http.ps1 with fixture mode and freshly built tourist/admin static assets.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import { randomUUID } from 'node:crypto'
import { createRequire } from 'node:module'
import { validNearby, nearbyMessages } from '../../../shared/nearby.mjs'

const require = createRequire(import.meta.url)
const { resolvePlaywright, launchBrowser } = require('../m55/web/lib/common.cjs')
const options = Object.fromEntries(process.argv.slice(2).map(arg => {
  const match = /^--([^=]+)=(.*)$/.exec(arg)
  return match ? [match[1], match[2]] : [arg, true]
}))
const base = new URL(options['base-url'])
assert.equal(base.hostname, '127.0.0.1')
assert.equal(options.db, 'm55verify')
assert.equal(process.env.TICKET_NEARBY_MODE, 'fixture')
const webBuild = path.resolve(process.env.TICKET_M56_WEB_BUILD)
const adminBuild = path.resolve(process.env.TICKET_M56_ADMIN_BUILD)
const evidence = options.evidence
const output = path.dirname(evidence)
const checks = []
const note = (name, detail) => { checks.push({ name, ...(detail ? { detail } : {}) }); console.log('PASS ' + name) }
const suffix = randomUUID().replaceAll('-', '').slice(0, 8).toUpperCase()
const code = 'M56A-' + suffix, other = 'M56B-' + suffix, session = 'M56S-' + suffix
const rid = name => 'm56-' + suffix + '-' + name
const bj = ms => new Date(Date.now() + ms + 8 * 3600_000).toISOString().slice(0, 19) + '+08:00'
const starts = bj(24 * 3600_000)
const name = 'M5.6 隔离景点 ' + suffix
const point = { enabled:true, version:0, longitude:110.123456, latitude:23.123456,
  coordinateSystem:'GCJ-02', source:'仅供隔离模拟测试，非真实景点' }
let admin, tourist, browser, failure
const servers = []
async function api(method, url, expected, token, body) {
  const response = await fetch(new URL('/api/v1' + url, base), {
    method, headers: { ...(token ? { Authorization:'Bearer ' + token } : {}),
      ...(body ? { 'Content-Type':'application/json' } : {}) },
    body:body ? JSON.stringify(body) : undefined
  })
  assert.equal(response.status, expected, method + ' ' + url)
  return { body:await response.json(), cache:response.headers.get('cache-control') }
}
async function serve(dist) {
  assert(fs.existsSync(path.join(dist, 'index.html')), 'Missing production build')
  const server = http.createServer((req, res) => {
    if (req.url.startsWith('/api/')) {
      const upstream = http.request(new URL(req.url, base), { method:req.method, headers:{ ...req.headers, host:base.host } }, response => {
        res.writeHead(response.statusCode, response.headers)
        response.pipe(res)
      })
      upstream.on('error', () => { if (!res.headersSent) res.writeHead(502); res.end() })
      req.pipe(upstream)
      return
    }
    const pathname = new URL(req.url, 'http://localhost').pathname
    const file = path.resolve(dist, '.' + (pathname === '/' ? '/index.html' : pathname))
    if (!file.startsWith(dist + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) {
      res.writeHead(404); res.end(); return
    }
    const type = { '.html':'text/html; charset=utf-8', '.js':'text/javascript', '.css':'text/css',
      '.svg':'image/svg+xml', '.png':'image/png' }[path.extname(file)]
    res.writeHead(200, { 'Content-Type':type || 'application/octet-stream' })
    fs.createReadStream(file).pipe(res)
  })
  await new Promise((resolve, reject) => { server.once('error', reject); server.listen(0, '127.0.0.1', resolve) })
  servers.push(server)
  return 'http://127.0.0.1:' + server.address().port
}
const nearby = '/attractions/' + code + '/nearby'
const reference = '/admin/attractions/' + code + '/reference-point'
async function waitVisible(locator) { await locator.waitFor({ state:'visible', timeout:10000 }) }
const panel = page => page.locator('.nearby-panel')
async function openPanel(page) {
  await waitVisible(panel(page).getByRole('button', { name:'查看周边' }))
  await panel(page).getByRole('button', { name:'查看周边' }).click()
  await waitVisible(panel(page).getByText('固定模拟样例，非真实商户。', { exact:true }))
  await waitVisible(panel(page).getByText(/山间食堂/).first())
}
async function bothCategories(page, label) {
  await openPanel(page)
  note(label + '餐饮')
  await panel(page).getByRole('button', { name:'住宿', exact:true }).click()
  await waitVisible(panel(page).getByText(/湖畔客栈/).first())
  note(label + '住宿')
}

try {
  admin = (await api('POST', '/admin/auth/login', 200, null,
    { username:options['admin-user'], password:options['admin-password'] })).body
  for (const [site, label] of [[code, name], [other, 'M5.6 独立对照']])
    await api('POST', '/admin/attractions', 201, admin.token, { requestId:rid(site), code:site, name:label,
      region:'模拟测试地区', description:'隔离模拟数据', openingHours:'08:00-18:00', notice:'模拟测试',
      refundRule:'场次开始前且整单未核销，可申请整单退票。' })
  await api('POST', '/admin/sessions', 201, admin.token, { requestId:rid('session'), sessionCode:session,
    attractionCode:code, startsAt:starts, endsAt:bj(26*3600_000), salesCutoffAt:bj(23*3600_000),
    capacity:20, reason:'隔离模拟' })
  await api('POST', '/admin/sessions/' + session + '/ticket-types', 201, admin.token,
    { requestId:rid('type'), code:'ADULT', name:'普通票', unitPriceFen:8000, refundPolicyCode:'FULL_REFUND_BEFORE_START' })
  const username = 'm56t' + suffix.toLowerCase(), password = 'M56-Test-' + suffix
  await api('POST', '/auth/register', 201, null, { username, password })
  tourist = (await api('POST', '/auth/login', 200, null, { username, password })).body
  await api('GET', reference, 401)
  await api('PUT', reference, 403, tourist.token, point)
  assert.equal((await api('GET', nearby, 200)).body.status, 'NO_REFERENCE')
  note('HTTP 权限与未设置参考点')
  const webURL = await serve(webBuild), adminURL = await serve(adminBuild)
  browser = (await launchBrowser(resolvePlaywright().module.chromium)).browser
  const webContext = await browser.newContext({ viewport:{ width:1280, height:900 },
    permissions:['clipboard-read','clipboard-write'] })
  await webContext.addInitScript(value => sessionStorage.setItem('tourist-v1', JSON.stringify(value)), tourist)
  const adminPage = await browser.newPage({ viewport:{ width:1280,height:900 } })
  adminPage.setDefaultTimeout(10000)
  adminPage.on('pageerror', error => console.error('Admin page error:', error.message))
  adminPage.on('console', message => { if (message.type() === 'error') console.error('Admin browser error:', message.text()) })
  await adminPage.goto(adminURL)
  await adminPage.getByRole('button', { name:'景点维护', exact:true }).click()
  console.log('Admin headings:', await adminPage.locator('h1:visible').allTextContents())
  const maintenance = adminPage.locator('section[aria-labelledby="attractions-title"]')
  await maintenance.getByLabel('管理员账号').fill(options['admin-user'])
  await maintenance.getByLabel('密码', { exact:true }).fill(options['admin-password'])
  await maintenance.getByRole('button', { name:'登录', exact:true }).click()
  await maintenance.getByRole('button', { name:new RegExp(name) }).click()
  const form = maintenance.getByRole('region', { name:'周边查询参考点' })
  await form.getByLabel(/经度/).fill('110.123456')
  await form.getByLabel(/纬度/).fill('23.123456')
  await form.getByLabel('参考点来源').fill(point.source)
  await form.getByRole('button', { name:'保存并启用' }).click()
  await waitVisible(form.getByText('参考点已保存并启用', { exact:true }))
  assert.equal((await api('GET', reference, 200, admin.token)).body.version, 1)
  await form.screenshot({ path:path.join(output, 'admin-reference-fixture.png') })
  note('后台真实页面保存 V21 参考点')
  await api('PUT', reference, 409, admin.token, point)
  assert.equal((await api('GET', '/attractions/' + other + '/nearby', 200)).body.status, 'NO_REFERENCE')
  for (const category of ['DINING','LODGING']) for (const radius of [1000,3000,5000]) for (const sort of ['RECOMMENDED','DISTANCE']) {
    const query = { category, radius, sort, page:1 }
    const result = await api('GET', nearby + '?' + new URLSearchParams(query), 200)
    assert(validNearby(result.body, code, query))
    assert.equal(result.body.status, 'OK')
    assert(result.body.simulated)
    assert.equal(result.cache, 'no-store')
    note('HTTP ' + category + '/' + radius + '/' + sort)
  }
  const second = (await api('GET', nearby + '?radius=5000&page=2', 200)).body
  assert.equal(second.items.length, 2); assert.equal(second.hasMore, false)
  await api('GET', nearby + '?radius=2000', 400)
  note('HTTP 分页与参数拒绝')
  const page = await webContext.newPage()
  let queries = 0
  page.on('request', req => { if (req.url().includes('/nearby?')) queries++ })
  const detailURL = webURL + '/#/attraction/' + code + '?date=' + starts.slice(0,10)
  await page.goto(detailURL)
  await waitVisible(panel(page).getByRole('button', { name:'查看周边' }))
  assert.equal(queries, 0)
  await bothCategories(page, '电脑详情')
  await panel(page).getByLabel('查询范围').selectOption('5000')
  await panel(page).getByLabel('排序').selectOption('DISTANCE')
  await waitVisible(panel(page).getByText('第 1 页'))
  await panel(page).getByRole('button', { name:'下一页' }).click()
  await waitVisible(panel(page).getByText('第 2 页'))
  await waitVisible(panel(page).getByText(/模拟 11/))
  await panel(page).getByRole('button', { name:'复制地址' }).first().click()
  assert.match(await page.evaluate(() => navigator.clipboard.readText()), /虚构参考点/)
  note('电脑详情筛选、分页、地址复制')
  await panel(page).screenshot({ path:path.join(output, 'web-detail-fixture.png') })
  // Check late response suppression. The older query is intentionally slow.
  let releaseOld
  const old = new Promise(resolve => { releaseOld = resolve })
  const race = async route => {
    if (route.request().url().includes('category=DINING')) await old
    await route.continue().catch(() => {})
  }
  await page.route('**/nearby?*', race)
  await panel(page).getByRole('button', { name:'餐饮', exact:true }).click()
  await panel(page).getByRole('button', { name:'住宿', exact:true }).click()
  await waitVisible(panel(page).getByText(/山间旅舍/).first())
  releaseOld()
  await page.waitForTimeout(200)
  assert.equal(await panel(page).getByText(/山间食堂/).count(), 0)
  await page.unroute('**/nearby?*', race)
  note('电脑筛选竞态丢弃旧响应')
  // Inject each distinct response in the production client, retaining the real ticket APIs.
  for (const status of ['EMPTY','NO_REFERENCE','LIMITED','UNAVAILABLE']) {
    const handler = async route => {
      const actual = await route.fetch()
      const value = await actual.json()
      await route.fulfill({ response:actual, json:{ ...value, status, items:[], hasMore:false } })
    }
    await page.route('**/nearby?*', handler)
    await panel(page).getByRole('button', { name:'重新查询' }).click()
    await waitVisible(panel(page).getByText(nearbyMessages[status], { exact:true }))
    await page.unroute('**/nearby?*', handler)
    note('电脑详情注入 ' + status)
  }
  const missing = async route => {
    const actual = await route.fetch(), value = await actual.json()
    const item = { ...value.items[0], address:null, distanceMeters:null }
    await route.fulfill({ response:actual, json:{ ...value, items:[item], copyAllowed:false, hasMore:false } })
  }
  await page.route('**/nearby?*', missing)
  await panel(page).getByRole('button', { name:'重新查询' }).click()
  await waitVisible(panel(page).getByText('地址暂无', { exact:true }))
  await waitVisible(panel(page).getByText('距离暂无', { exact:true }))
  assert.equal(await panel(page).getByRole('button', { name:'复制地址' }).count(), 0)
  await page.unroute('**/nearby?*', missing)
  note('电脑缺字段与无复制许可')
  let endSlow
  const stalled = new Promise(resolve => { endSlow = resolve })
  const slow = async route => { await stalled; await route.abort().catch(() => {}) }
  await page.route('**/nearby?*', slow)
  const started = performance.now()
  await panel(page).getByRole('button', { name:'重新查询' }).click()
  await waitVisible(panel(page).getByText(nearbyMessages.TIMEOUT, { exact:true }))
  const elapsed = Math.round(performance.now()-started)
  assert(elapsed < 4100, 'UI timer exceeded 4s with 100ms observation tolerance')
  endSlow()
  await page.unroute('**/nearby?*', slow)
  note('电脑客户端超时', { observedMs:elapsed })
  await panel(page).getByRole('button', { name:'重新查询' }).click()
  await waitVisible(panel(page).getByText(/山间旅舍/).first())
  note('电脑超时后人工重试恢复')
  // Keep the POI service unavailable during the normal browser booking and payment journey.
  const unavailable = route => route.abort()
  await page.route('**/nearby?*', unavailable)
  await panel(page).getByRole('button', { name:'重新查询' }).click()
  await waitVisible(panel(page).getByText(nearbyMessages.UNAVAILABLE, { exact:true }))
  await page.getByRole('button', { name:'增加一张' }).click()
  await page.getByRole('button', { name:'立即预订' }).click()
  await page.getByRole('button', { name:'提交订单' }).click()
  await page.waitForURL(/#\/order\/TB-[0-9A-F]{32}$/)
  const orderNo = page.url().match(/TB-[0-9A-F]{32}$/)[0]
  const order = (await api('GET', '/orders/' + orderNo, 200, tourist.token)).body
  assert.equal(order.quantity, 2)
  await page.getByRole('button', { name:/模拟支付/ }).click()
  await waitVisible(page.getByText(/支付成功 ·/))
  note('周边不可用时网页下单及模拟支付')
  await page.unroute('**/nearby?*', unavailable)
  await bothCategories(page, '电脑支付成功')
  await panel(page).screenshot({ path:path.join(output, 'web-payment-fixture.png') })
  await page.goto(webURL + '/#/order/' + order.orderNo)
  await page.getByRole('link', { name:'查看电子票' }).click()
  await waitVisible(panel(page).getByRole('button', { name:'查看周边' }))
  await page.setViewportSize({ width:390, height:844 })
  await bothCategories(page, '390px 手机浏览器支付成功')
  await panel(page).getByRole('button', { name:'收起周边' }).click()
  const issue = (await api('GET', '/orders/' + order.orderNo + '/issuance', 200, tourist.token)).body
  assert.equal(issue.tickets.length, 2)
  await page.route('**/nearby?*', async route => route.abort())
  await panel(page).getByRole('button', { name:'查看周边' }).click()
  await waitVisible(panel(page).getByText(nearbyMessages.UNAVAILABLE, { exact:true }))
  await page.getByLabel('退票原因').fill('M5.6 隔离测试退票')
  await page.getByRole('button', { name:'申请整单退票' }).click()
  await waitVisible(page.getByRole('heading', { name:'退票审核中' }))
  assert.equal((await api('GET', '/orders/' + order.orderNo, 200, tourist.token)).body.status, 'REFUND_REVIEWING')
  note('周边不可用时取票及退票申请成功')
  await page.unroute('**/nearby?*')
  await page.goto(detailURL)
  await bothCategories(page, '390px 手机浏览器详情')
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  note('手机浏览器无水平溢出')
  await form.getByRole('button', { name:'停用查询' }).click()
  await waitVisible(form.getByText('周边查询参考点已停用', { exact:true }))
  assert.equal((await api('GET', nearby, 200)).body.status, 'NO_REFERENCE')
  note('后台停用后公共查询立即降级')
} catch (error) {
  failure = error.message
  console.error(error.message)
} finally {
  if (browser) await browser.close()
  for (const server of servers) await new Promise(resolve => server.close(resolve))
  fs.writeFileSync(evidence, JSON.stringify({ mode:'real HTTP and Chrome, fixture POI; controlled route injection',
    count:checks.length, checks, failure:failure || null }, null, 2), { flag:'wx' })
}
if (failure) process.exitCode = 1
