// T11: a separate empty database, the production tourist website, and a temporary
// LAN relay for the WeChat preview. Store only aggregated result metadata.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import { networkInterfaces } from 'node:os'
import { randomUUID } from 'node:crypto'
import { createRequire } from 'node:module'
import { validNearby } from '../../../shared/nearby.mjs'

const require = createRequire(import.meta.url)
const { resolvePlaywright, launchBrowser, sleep } = require('../m55/web/lib/common.cjs')
const options = Object.fromEntries(process.argv.slice(2).map(arg => {
  const match = /^--([^=]+)=(.*)$/.exec(arg)
  return match ? [match[1], match[2]] : [arg, true]
}))
const base = new URL(options['base-url'])
assert.equal(base.hostname, '127.0.0.1')
assert.equal(options.db, 'm55verify')
assert.equal(process.env.TICKET_NEARBY_MODE, 'amap')
assert.equal(process.env.TICKET_NEARBY_AUTHORIZED, 'true')
assert(process.env.TICKET_AMAP_KEY, 'Missing configured key')
assert.equal(process.env.TICKET_NEARBY_COPY_ALLOWED, 'false', 'Address copy remains disabled during unlicensed-copy test')
const dist = path.resolve(process.env.TICKET_M56_WEB_BUILD)
const evidence = options.evidence
const output = path.dirname(evidence)
const lan = process.env.TICKET_M56_LAN_ADDRESS || ''
const lanPort = Number(process.env.TICKET_M56_LAN_PORT || 18139)
if (lan) assert(Object.values(networkInterfaces()).flat().some(n => n?.family === 'IPv4' && n.address === lan && !n.internal),
  'LAN address must belong to this machine')
const desktop = [], phone = [], checks = []
const suffix = randomUUID().replaceAll('-', '').slice(0, 8).toUpperCase()
const code = 'M56-SANFANG', session = 'M56-SANFANG-AM'
const point = { enabled:true, version:0, longitude:119.296623, latitude:26.081958,
  coordinateSystem:'GCJ-02', source:'高德地点搜索 2.0：福州市鼓楼区三坊七巷（实际演示参考点）' }
const rid = tag => 'm56live-' + suffix + '-' + tag
const username = 'm56live' + suffix.toLowerCase(), password = 'M56Demo-' + suffix
const bj = ms => new Date(Date.now() + ms + 8 * 3600_000).toISOString().slice(0, 19) + '+08:00'
const startsAt = bj(24 * 3600_000)
const nearbyPath = '/api/v1/attractions/' + code + '/nearby'
let browser, failure, phoneConfirmed = false
const servers = []
const note = (name, detail) => { checks.push({ name, ...(detail ? { detail } : {}) }); console.log('PASS ' + name) }
async function api(method, url, status, token, body) {
  const response = await fetch(new URL('/api/v1' + url, base), {
    method, headers: { ...(token ? {Authorization:'Bearer ' + token} : {}), ...(body ? {'Content-Type':'application/json'} : {}) },
    body: body ? JSON.stringify(body) : undefined
  })
  assert.equal(response.status, status, method + ' ' + url)
  return response.json()
}

function summary(url, status, data, elapsed, extra = {}) {
  const query = { category:url.searchParams.get('category'), radius:Number(url.searchParams.get('radius')),
    sort:url.searchParams.get('sort'), page:Number(url.searchParams.get('page')) }
  const items = Array.isArray(data?.items) ? data.items : []
  // No POI names, addresses, IDs, raw response, credentials, or device identifiers in the evidence.
  return { at:new Date().toISOString(), ...query, httpStatus:status, status:data?.status || null,
    elapsedMs:Math.round(elapsed), source:data?.source || null, simulated:data?.simulated,
    copyAllowed:data?.copyAllowed, itemCount:items.length,
    withName:items.filter(i => typeof i.name === 'string' && i.name.trim()).length,
    withAddress:items.filter(i => typeof i.address === 'string' && i.address.trim()).length,
    withDistance:items.filter(i => Number.isInteger(i.distanceMeters)).length,
    contractValid:validNearby(data, code, query), ...extra }
}
function passed(item) {
  return item?.httpStatus === 200 && item.status === 'OK' && item.itemCount > 0 &&
    item.source === '高德地图' && item.simulated === false && item.copyAllowed === false && item.contractValid
}
async function serve(host, port, phoneRelay = false) {
  let latestSession = 0
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, base)
    if (!req.url.startsWith('/') || url.origin !== base.origin) {
      res.writeHead(400); res.end(); return
    }
    if (url.pathname.startsWith('/api/v1/')) {
      if (phoneRelay && /^\/api\/v1\/(admin|checker)(\/|$)/.test(url.pathname)) {
        res.writeHead(403); res.end(); return
      }
      const started = performance.now()
      const upstream = http.request(url, { method:req.method, headers:{ ...req.headers, host:base.host, 'accept-encoding':'identity' } }, response => {
        res.writeHead(response.statusCode, response.headers)
        if (!phoneRelay || url.pathname !== nearbyPath) {
          if (phoneRelay && url.pathname === '/api/v1/sessions/' + session && response.statusCode === 200)
            latestSession = Date.now()
          response.pipe(res)
          return
        }
        // Inspect successful API response in memory, then immediately forward it.
        const chunks = []
        response.on('data', chunk => { chunks.push(chunk); res.write(chunk) })
        response.on('end', () => {
          res.end()
          try {
            const data = JSON.parse(Buffer.concat(chunks))
            const record = summary(url, response.statusCode, data, performance.now() - started, {
              entryHint: Date.now() - latestSession < 10000 ? 'session lookup then nearby' : 'detail or direct',
              wechatRequest: /MicroMessenger|miniProgram/i.test(req.headers['user-agent'] || '') ||
                /servicewechat\.com/i.test(req.headers.referer || '')
            })
            phone.push(record)
            console.log('PHONE_RESULT ' + JSON.stringify(record))
          } catch { console.log('PHONE_RESULT invalid response') }
        })
      })
      upstream.on('error', () => { if (!res.headersSent) res.writeHead(502); res.end() })
      req.pipe(upstream)
      return
    }
    if (phoneRelay && url.pathname === '/health') {
      res.writeHead(200, {'Content-Type':'text/plain'}); res.end('M5.6 isolated relay ready'); return
    }
    if (phoneRelay) { res.writeHead(404); res.end(); return }
    const pathname = url.pathname === '/' ? '/index.html' : url.pathname
    const file = path.resolve(dist, '.' + pathname)
    if (!file.startsWith(dist + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) {
      res.writeHead(404); res.end(); return
    }
    const type = {'.html':'text/html; charset=utf-8', '.js':'text/javascript', '.css':'text/css'}[path.extname(file)]
    res.writeHead(200, {'Content-Type':type || 'application/octet-stream'})
    fs.createReadStream(file).pipe(res)
  })
  await new Promise((resolve, reject) => { server.once('error', reject); server.listen(port, host, resolve) })
  servers.push(server)
  return 'http://' + host + ':' + server.address().port
}

async function search(page, action, label, category) {
  const match = response => {
    const url = new URL(response.url())
    return url.pathname === nearbyPath && url.searchParams.get('category') === category
  }
  const start = performance.now()
  const [response] = await Promise.all([page.waitForResponse(match, {timeout:10000}), action()])
  const data = await response.json()
  const item = summary(new URL(response.url()), response.status(), data, performance.now() - start, { entry:label })
  desktop.push(item)
  assert(passed(item), 'Live nearby response did not pass: ' + JSON.stringify(item))
  const panel = page.locator('.nearby-panel')
  await panel.locator('.nearby-item').first().waitFor({state:'visible', timeout:4000})
  assert((await panel.innerText()).includes('数据来源 · 高德地图'))
  assert.equal(await panel.getByText('固定模拟样例，非真实商户。', {exact:true}).count(), 0)
  assert.equal(await panel.getByRole('button', {name:'复制地址'}).count(), 0)
  item.displayedCount = await panel.locator('.nearby-item').count()
  assert.equal(item.displayedCount, item.itemCount)
  note(label, item)
}

try {
  const admin = await api('POST', '/admin/auth/login', 200, null,
    { username:options['admin-user'], password:options['admin-password'] })
  await api('POST', '/admin/attractions', 201, admin.token, {
    requestId:rid('site'), code, name:'三坊七巷', region:'福建省福州市鼓楼区',
    description:'毕业设计演示景点，票务数据为模拟，仅周边商户来自实时高德服务。',
    openingHours:'以景区实际公告为准', notice:'毕业设计模拟票务，请勿用于实际入园。',
    refundRule:'场次开始前且整单未核销，可申请整单退票。'
  })
  await api('PUT', '/admin/attractions/' + code + '/reference-point', 200, admin.token, point)
  await api('POST', '/admin/sessions', 201, admin.token, { requestId:rid('session'), sessionCode:session,
    attractionCode:code, startsAt, endsAt:bj(25*3600_000), salesCutoffAt:bj(23*3600_000), capacity:20,
    reason:'毕业设计模拟场次' })
  await api('POST', '/admin/sessions/' + session + '/ticket-types', 201, admin.token,
    {requestId:rid('type'), code:'ADULT', name:'演示普通票', unitPriceFen:8000, refundPolicyCode:'FULL_REFUND_BEFORE_START'})
  await api('POST', '/auth/register', 201, null, { username, password })
  const tourist = await api('POST', '/auth/login', 200, null, { username, password })
  const web = await serve('127.0.0.1', 0)
  browser = (await launchBrowser(resolvePlaywright().module.chromium)).browser
  const context = await browser.newContext({ viewport:{width:1280,height:900} })
  await context.addInitScript(value => sessionStorage.setItem('tourist-v1', JSON.stringify(value)), tourist)
  const page = await context.newPage()
  page.setDefaultTimeout(10000)
  await page.goto(web + '/#/attraction/' + code + '?date=' + startsAt.slice(0,10))
  const panel = page.locator('.nearby-panel')
  await search(page, () => panel.getByRole('button', {name:'查看周边'}).click(), '电脑景点详情餐饮', 'DINING')
  // Switch filters once as requested and keep the number of charged requests small.
  await search(page, () => panel.getByLabel('查询范围').selectOption('1000'), '电脑景点详情餐饮（切换 1 公里）', 'DINING')
  await page.getByRole('button', {name:'增加一张'}).click()
  await page.getByRole('button', {name:'立即预订'}).click()
  await page.getByRole('button', {name:'提交订单'}).click()
  await page.waitForURL(/#\/order\/TB-[0-9A-F]{32}$/)
  const orderNo = page.url().match(/TB-[0-9A-F]{32}$/)[0]
  await page.getByRole('button', {name:/模拟支付/}).click()
  await page.getByText(/支付成功 ·/).waitFor({state:'visible'})
  const issuance = await api('GET', '/orders/' + orderNo + '/issuance', 200, tourist.token)
  assert.equal(issuance.tickets.length, 2)
  note('真实周边服务下网页模拟支付及两票出票')
  await search(page, () => panel.getByRole('button', {name:'查看周边'}).click(), '电脑支付成功餐饮（默认）', 'DINING')
  await search(page, () => panel.getByRole('button', {name:'住宿',exact:true}).click(), '电脑支付成功住宿', 'LODGING')
  await browser.close(); browser = null

  if (lan) {
    const origin = await serve(lan, lanPort, true)
    const phoneInfo = { origin, username, password, attractionCode:code, sessionCode:session, orderNo }
    // Test-only account for the user's phone, never copied to the formal evidence.
    fs.writeFileSync(path.join(output, 'phone-handoff.json'), JSON.stringify(phoneInfo, null, 2), {flag:'wx'})
    console.log('PHONE_READY ' + origin)
    // The user confirms each rendered page after the corresponding API observations.
    const confirmPath = path.join(output, 'phone-confirmed.json')
    const deadline = Date.now() + 20 * 60_000
    while (Date.now() < deadline && !fs.existsSync(confirmPath)) await sleep(1000)
    if (fs.existsSync(confirmPath)) {
      const confirmation = JSON.parse(fs.readFileSync(confirmPath, 'utf8'))
      const detail = phone.find(item => passed(item) && item.category === 'LODGING' && item.wechatRequest &&
        item.entryHint === 'detail or direct')
      const paid = phone.find(item => passed(item) && item.category === 'DINING' && item.wechatRequest &&
        item.entryHint === 'session lookup then nearby')
      assert(confirmation.detailLodging === true && confirmation.paymentDining === true,
        'User did not confirm both WeChat page displays')
      assert(detail && paid, 'Missing matching genuine WeChat server responses')
      note('微信真机景点详情住宿', detail)
      note('微信真机支付成功餐饮', paid)
      phoneConfirmed = true
    } else throw Error('WeChat phone confirmation not received before timeout')
  }
} catch (error) {
  // Avoid archiving stack traces or raw supplier response.
  failure = error.message
  console.error(failure)
} finally {
  if (browser) await browser.close()
  for (const server of servers) {
    server.closeAllConnections()
    await new Promise(resolve => server.close(resolve))
  }
  fs.writeFileSync(evidence, JSON.stringify({ mode:'live Amap POI; isolated simulated ticketing',
    attraction:'福州市鼓楼区三坊七巷', reference: {longitude:point.longitude, latitude:point.latitude, coordinateSystem:point.coordinateSystem},
    desktop, phone, checks, phoneConfirmed, failure:failure || null }, null, 2), {flag:'wx'})
}
if (failure) process.exitCode = 1
