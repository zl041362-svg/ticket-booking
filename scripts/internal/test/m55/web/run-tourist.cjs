'use strict'

const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')
const { resolvePlaywright, launchBrowser, sleep, waitUntil, describeError } = require('./lib/common.cjs')
const { runSuite } = require('./lib/report.cjs')
const { assertInside, startVite, buildVite, startStaticServer } = require('./lib/server.cjs')
const { createTouristWorld } = require('./lib/tourist-mock.cjs')
const {
  ATTRACTION, START, END, AT_IN_WINDOW, AT_NOT_STARTED, AT_EXPIRED, ORDER_A, ORDER_B,
  TICKET_A1, TICKET_A2, TICKET_A3, TICKET_B1, TICKET_B2,
  makeBundle, makeAccount,
} = require('./lib/fixtures.cjs')
const ui = require('./lib/tourist-session.cjs')

const webDir = __dirname
function findRepoRoot(start) {
  if (process.env.TICKET_REPO) return path.resolve(process.env.TICKET_REPO)
  let dir = path.resolve(start)
  for (let i = 0; i < 8; i += 1) {
    if (fs.existsSync(path.join(dir, 'server', 'pom.xml')) && fs.existsSync(path.join(dir, 'tourist-web', 'package.json'))) return dir
    const parent = path.dirname(dir)
    if (parent === dir) break
    dir = parent
  }
  throw new Error('无法定位项目根目录，请设置 TICKET_REPO')
}
const repoRoot = findRepoRoot(webDir)
const formalPackageDir = path.join(repoRoot, 'scripts', 'internal', 'test', 'm55', 'web')
const touristDir = process.env.TOURIST_WEB_DIR ? path.resolve(process.env.TOURIST_WEB_DIR) : path.join(repoRoot, 'tourist-web')

function parseArgs(argv) {
  const options = {
    mode: 'dev', only: null, out: null, headed: false, list: false, port: null, help: false,
  }
  const take = (index, name) => {
    const value = argv[index + 1]
    if (value === undefined || value.startsWith('--')) throw new Error(`${name} 缺少参数`)
    return value
  }
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    const [flag, inline] = arg.includes('=') ? [arg.slice(0, arg.indexOf('=')), arg.slice(arg.indexOf('=') + 1)] : [arg, undefined]
    const value = () => (inline !== undefined ? inline : take(i++, flag))
    if (flag === '--mode') options.mode = value()
    else if (flag === '--only') options.only = value().split(',').map((item) => item.trim()).filter(Boolean)
    else if (flag === '--out') options.out = value()
    else if (flag === '--port') options.port = Number(value())
    else if (flag === '--headed') options.headed = true
    else if (flag === '--list') options.list = true
    else if (flag === '--help' || flag === '-h') options.help = true
    else throw new Error(`未知参数：${arg}`)
  }
  if (!['dev', 'built'].includes(options.mode)) throw new Error('--mode 只能是 dev 或 built')
  if (options.port !== null && (!Number.isSafeInteger(options.port) || options.port < 1 || options.port > 65535)) {
    throw new Error('--port 无效')
  }
  return options
}

function gitMeta() {
  try {
    return {
      head: execFileSync('git', ['-C', repoRoot, 'rev-parse', '--short', 'HEAD'], { encoding: 'utf8' }).trim(),
      status: execFileSync('git', ['-C', repoRoot, 'status', '--short'], { encoding: 'utf8' }).slice(0, 4000),
    }
  } catch {
    return { head: null, status: null }
  }
}

function aliceWith(bundles, now, extraAccounts = []) {
  const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles })
  const world = createTouristWorld({ now, accounts: [alice, ...extraAccounts], baseUrl: null })
  return { alice, world }
}

function bobAccount(bobBundles) {
  return makeAccount({ username: 'bobby', token: 'tok-bobby', bundles: bobBundles })
}

const twoTickets = (overrides = {}) => [
  { ticketCode: TICKET_A1, ...overrides },
  { ticketCode: TICKET_A2, ...overrides },
]

const tests = [
  {
    id: 'WT-01',
    title: '正常窗口：真实浏览器加载票面并暴露所需接口请求',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForPass(s.page)
      await ui.waitForQr(s.page)
      await ui.waitReason(s.page, '可入园')
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 2 张', '默认展示第 1 张（共 2 张）')
      t.includes(await ui.bodyText(s.page), ATTRACTION, '票面显示景点名')
      t.includes(await ui.bodyText(s.page), TICKET_A1, '允许出示时显示完整票码')
      t.includes(await ui.usedProgressText(s.page), '已核销 0 / 2 张', '显示核销进度 0/2')
      t.check(await ui.hasEnabledCopyButton(s.page), '正常出示时复制票码可用')
      for (const kind of ['sessionCheck', 'order', 'issuance', 'refund']) {
        t.equal(world.count(kind), 1, `加载时调用一次 ${kind}`)
      }
      t.check(world.requests.every((item) => item.method === 'GET'), '只加载数据，不自动提交任何写请求')
      await t.screenshot(s.page, '01-ticket')
    },
  },
  {
    id: 'WT-02',
    title: '仅停售：仍可出示与复制',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({
        orderNo: ORDER_A, tickets: twoTickets(), orderExtra: { salesPaused: true },
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      await ui.waitReason(s.page, '可入园')
      await s.page.evaluate(() => navigator.clipboard.writeText('sentinel'))
      await ui.passSection(s.page).getByRole('button', { name: /复制/ }).first().click()
      await waitUntil(async () => ui.passSection(s.page).getByText('已复制', { exact: true }).count(), 5000, '复制成功提示')
      const clipboard = await s.page.evaluate(() => navigator.clipboard.readText())
      t.equal(clipboard, TICKET_A1, '仅停售时复制到的是当前票码')
      await t.screenshot(s.page, '01-sales-paused')
    },
  },
  {
    id: 'WT-03',
    title: '当前闭园：隐藏二维码、票码与复制并给出具体原因',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const closed = {
        canDisplayCode: false, canRedeem: false, redeemReason: 'TEMPORARY_CLOSURE',
        closureStartsAt: '2026-12-16T10:00:00+08:00', closureEndsAt: '2026-12-16T11:00:00+08:00',
        nextBoundaryAt: '2026-12-16T11:00:00+08:00',
      }
      const bundle = makeBundle({
        orderNo: ORDER_A,
        tickets: [{ ticketCode: TICKET_A1, ...closed }, { ticketCode: TICKET_A2, ...closed }],
        orderNextBoundaryAt: '2026-12-16T11:00:00+08:00',
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForPass(s.page)
      await ui.waitReason(s.page, '临时闭园')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '当前闭园')
      t.includes(await ui.passSection(s.page).innerText(), '临时闭园 2026-12-16 10:00 至 2026-12-16 11:00', '显示已知闭园时段')
      await t.screenshot(s.page, '01-closure')
    },
  },
  {
    id: 'WT-04',
    title: '未到入园时段：允许预览但标明尚不可核销',
    async fn({ t, browser, options }) {
      const clockAt = AT_NOT_STARTED
      const ticket = {
        canDisplayCode: true, canRedeem: false, redeemReason: 'SESSION_NOT_STARTED', nextBoundaryAt: '2026-12-16T10:00:00+08:00',
      }
      const bundle = makeBundle({
        orderNo: ORDER_A, tickets: twoTickets(ticket), orderNextBoundaryAt: '2026-12-16T10:00:00+08:00',
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      await ui.waitReason(s.page, '未到入园时段')
      t.includes(await ui.bodyText(s.page), TICKET_A1, '未开场仍允许预览票码')
      t.check(await ui.hasEnabledCopyButton(s.page), '未开场仍允许复制')
      t.includes(await ui.bodyText(s.page), '2026-12-16 10:00', '标明开始时间')
      await t.screenshot(s.page, '01-not-started')
    },
  },
  {
    id: 'WT-05',
    title: '已过期：停止出示并显示已过期',
    async fn({ t, browser, options }) {
      const clockAt = AT_EXPIRED
      const expired = { canDisplayCode: false, canRedeem: false, nextBoundaryAt: null }
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets(expired) })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForPass(s.page)
      await ui.waitReason(s.page, '已过期')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '已过期')
      await t.screenshot(s.page, '01-expired')
    },
  },
  {
    id: 'WT-06',
    title: '退票冻结：隐藏票码并显示冻结原因',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({
        orderNo: ORDER_A, tickets: twoTickets(), status: 'REFUND_REVIEWING', useState: 'REFUND_FROZEN',
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForPass(s.page)
      await ui.waitReason(s.page, '退票冻结')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '退票冻结')
      t.includes(await ui.bodyText(s.page), '退票审核中', '订单状态仍为退票审核中')
      await t.screenshot(s.page, '01-refund-frozen')
    },
  },
  {
    id: 'WT-07',
    title: '已作废：保留票序、隐藏该票票码并显示已作废',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({
        orderNo: ORDER_A,
        tickets: [{ ticketCode: TICKET_A1, status: 'VOID' }, { ticketCode: TICKET_A2 }],
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      t.includes(await ui.currentTicketLabel(s.page), '第 2 / 2 张', '默认跳到第二张未用且可出示的票')
      t.check(await ui.passSection(s.page).getByRole('button', { name: /第\s*1\s*张/ }).count() > 0, '作废票仍保留票序标签')
      await ui.selectTab(s.page, 1)
      await ui.waitReason(s.page, '已作废')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '已作废')
      await t.screenshot(s.page, '01-void')
    },
  },
  {
    id: 'WT-08',
    title: '已用：展示核销进度，已用票不出示',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({
        orderNo: ORDER_A,
        tickets: [
          { ticketCode: TICKET_A1, status: 'USED', redeemReason: 'TICKET_ALREADY_USED' },
          { ticketCode: TICKET_A2 },
        ],
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      await ui.waitForUsedProgress(s.page, '已核销 1 / 2 张')
      t.includes(await ui.currentTicketLabel(s.page), '第 2 / 2 张', '已用第一张时默认展示第二张')
      await ui.selectTab(s.page, 1)
      await ui.waitReason(s.page, '已核销')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '已用')
      await t.screenshot(s.page, '01-used')
    },
  },
  {
    id: 'WT-09',
    title: '逐票切换：下一张跳过已用并回绕，标签可前后切换',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({
        orderNo: ORDER_A,
        tickets: [
          { ticketCode: TICKET_A1 },
          { ticketCode: TICKET_A2, status: 'USED', redeemReason: 'TICKET_ALREADY_USED' },
          { ticketCode: TICKET_A3 },
        ],
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 3 张', '初始为第 1 张')
      await ui.clickNextTicket(s.page)
      await waitUntil(async () => (await ui.currentTicketLabel(s.page)).includes('第 3 / 3 张'), 8000, '下一张跳到第 3 张')
      await ui.waitForQr(s.page)
      t.includes(await ui.bodyText(s.page), TICKET_A3, '跳过已用的第 2 张，展示第 3 张票码')
      await ui.clickNextTicket(s.page)
      await waitUntil(async () => (await ui.currentTicketLabel(s.page)).includes('第 1 / 3 张'), 8000, '下一张回绕到第 1 张')
      await ui.waitForQr(s.page)
      t.includes(await ui.bodyText(s.page), TICKET_A1, '回绕后展示第 1 张票码')
      await ui.selectTab(s.page, 2)
      await ui.waitReason(s.page, '已核销')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A2, '已用标签')
      await ui.selectTab(s.page, 3)
      await ui.waitForQr(s.page)
      t.includes(await ui.bodyText(s.page), TICKET_A3, '标签切回未用票后恢复票码')
      await ui.selectTab(s.page, 1)
      await ui.waitForQr(s.page)
      t.includes(await ui.bodyText(s.page), TICKET_A1, '标签向后切回第 1 张再恢复票码')
      await t.screenshot(s.page, '01-switch')
    },
  },
  {
    id: 'WT-10',
    title: '核销进度：1/2 后 2/2，刷新后按新状态收起票码',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      await ui.waitForUsedProgress(s.page, '已核销 0 / 2 张')
      const tickets = bundle.issuance.tickets
      Object.assign(tickets[0], { status: 'USED', canDisplayCode: false, canRedeem: false, redeemReason: 'TICKET_ALREADY_USED' })
      await ui.clickRefreshPass(s.page)
      await ui.waitForUsedProgress(s.page, '已核销 1 / 2 张')
      await ui.waitForQr(s.page)
      t.includes(await ui.bodyText(s.page), TICKET_A2, '第一张已用后展示第二张')
      Object.assign(tickets[1], { status: 'USED', canDisplayCode: false, canRedeem: false, redeemReason: 'TICKET_ALREADY_USED' })
      await ui.clickRefreshPass(s.page)
      await ui.waitForUsedProgress(s.page, '已核销 2 / 2 张')
      await ui.waitReason(s.page, '已核销')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A2, '两张均已用')
      await t.screenshot(s.page, '01-all-used')
    },
  },
  {
    id: 'WT-11',
    title: '切后台：先遮蔽旧票码；回前台先复核，再恢复出示',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      await s.page.evaluate(() => navigator.clipboard.writeText('sentinel'))
      const gate = world.hold('sessionCheck')
      const checksBefore = world.count('sessionCheck')
      await ui.setPageHidden(s.page, true)
      await waitUntil(async () => (await ui.waitingText(s.page).count()) > 0, 8000, '切后台后进入核对状态')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '切后台后')
      t.equal(await s.page.evaluate(() => navigator.clipboard.readText()), 'sentinel', '切后台后没有新的复制内容')
      await t.screenshot(s.page, '01-hidden')
      await ui.setPageHidden(s.page, false)
      await gate.waitFor(1)
      await sleep(200)
      t.check((await ui.waitingText(s.page).count()) > 0, '回前台复核请求未返回前仍显示核对状态')
      await ui.waitNoQr(s.page)
      t.check(!(await ui.hasEnabledCopyButton(s.page)), '回前台复核完成前复制仍不可用')
      await t.screenshot(s.page, '02-revalidating')
      gate.release()
      await ui.waitForQr(s.page)
      t.equal(world.count('sessionCheck'), checksBefore + 1, '回前台增加一次会话校验请求')
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 2 张', '复核通过后恢复同一票面')
    },
  },
  {
    id: 'WT-12',
    title: '回前台复核发现已闭园：不得恢复旧票码',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      const gate = world.hold('sessionCheck')
      await ui.setPageHidden(s.page, true)
      await waitUntil(async () => (await ui.waitingText(s.page).count()) > 0, 8000, '进入隐藏状态')
      for (const ticket of bundle.issuance.tickets) {
        Object.assign(ticket, {
          canDisplayCode: false, canRedeem: false, redeemReason: 'TEMPORARY_CLOSURE',
          closureStartsAt: '2026-12-16T10:20:00+08:00', closureEndsAt: '2026-12-16T11:00:00+08:00',
          nextBoundaryAt: '2026-12-16T11:00:00+08:00',
        })
      }
      bundle.order.nextBoundaryAt = '2026-12-16T11:00:00+08:00'
      await ui.setPageHidden(s.page, false)
      await gate.waitFor(1)
      gate.release()
      await ui.waitForPass(s.page)
      await ui.waitReason(s.page, '临时闭园')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '回前台复核发现闭园')
      await t.screenshot(s.page, '01-closure-after-resume')
    },
  },
  {
    id: 'WT-13',
    title: '30 秒轮询与 nextBoundaryAt：到边界先隐藏，再在不晚于边界/30 秒时重读',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      const initialPoll = world.count('issuance')
      // 约定是“每 30 秒内至少复核一次”，实现可以带安全提前量；不把更频繁的复核判成缺陷。
      await ui.tick(world, s.page, 31000)
      await waitUntil(() => world.count('issuance') >= initialPoll + 1, 8000, '31 秒内至少重读一次')
      await ui.waitForQr(s.page)
      const pollDelta = world.count('issuance') - initialPoll
      t.check(pollDelta >= 1, `31 秒内至少轮询重读一次（实际 ${pollDelta} 次）`)
      t.note('pollWindowsIn31s', pollDelta)

      const boundary = new Date(world.now + 5000).toISOString()
      bundle.order.nextBoundaryAt = boundary
      for (const ticket of bundle.issuance.tickets) ticket.nextBoundaryAt = boundary
      const beforeRefresh = world.count('issuance')
      await ui.clickRefreshPass(s.page)
      await waitUntil(() => world.count('issuance') >= beforeRefresh + 1, 8000, '刷新票面重读')
      await ui.waitForQr(s.page)
      const beforeBoundary = world.count('issuance')
      const gate = world.hold('issuance')
      // 下一次重读时服务端已推进到新边界；旧的 until 仍由刷新时的 +5s 边界触发。
      bundle.order.nextBoundaryAt = END
      // 不要求“边界前绝不重读”：实现可带本地安全提前量。关键是远早于 30 秒兜底就重读，
      // 且到边界（5.7s > 5s）时旧码已隐藏、重读未返回也不得显示。
      await ui.tick(world, s.page, 5700)
      await gate.waitFor(1)
      await ui.waitNoQr(s.page)
      t.check(!(await ui.hasEnabledCopyButton(s.page)), '到边界且重读未返回时复制不可用')
      await t.screenshot(s.page, '01-boundary-held')
      for (const ticket of bundle.issuance.tickets) ticket.nextBoundaryAt = END
      gate.release({ status: 200, body: bundle.issuance })
      await ui.waitForQr(s.page)
      t.equal(world.count('issuance'), beforeBoundary + 1, 'nextBoundaryAt 边界到达后重读一次')
      t.check(world.requests.every((item) => item.method === 'GET'), '轮询与边界重读都不得自动提交写请求')
      await t.screenshot(s.page, '02-boundary-recovered')
    },
  },
  {
    id: 'WT-14',
    title: '慢响应：刷新/轮询未返回期间先清除旧票码与复制',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      const gate = world.hold('order')
      await ui.clickRefreshPass(s.page)
      await gate.waitFor(1)
      await waitUntil(async () => (await ui.loadingOrderText(s.page).count()) > 0, 8000, '慢响应时显示核对订单')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '刷新慢响应期间')
      await t.screenshot(s.page, '01-slow-refresh')
      gate.release()
      await ui.waitForQr(s.page)
      await ui.waitReason(s.page, '可入园')
      t.check(world.requests.every((item) => item.method === 'GET'), '慢响应场景没有写请求')
      await t.screenshot(s.page, '02-recovered')
    },
  },
  {
    id: 'WT-15',
    title: '迟到旧响应：新加载已显示新状态后，旧响应不得回填旧票码',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      const gate = world.hold('order')
      await ui.clickRefreshPass(s.page)
      await gate.waitFor(1)
      const oldBody = gate.arrivals[0].defaultBody
      Object.assign(bundle.issuance.tickets[0], {
        status: 'USED', canDisplayCode: false, canRedeem: false, redeemReason: 'TICKET_ALREADY_USED',
      })
      await ui.openHash(s.page, '#/orders')
      await sleep(150)
      await ui.openHash(s.page, `#/ticket/${ORDER_A}`)
      await ui.waitForUsedProgress(s.page, '已核销 1 / 2 张')
      await ui.waitForQr(s.page)
      t.includes(await ui.bodyText(s.page), TICKET_A2, '新加载展示第二张票码')
      gate.release({ status: 200, body: oldBody })
      await sleep(400)
      t.includes(await ui.usedProgressText(s.page), '已核销 1 / 2 张', '迟到旧响应不得把进度改回 0/2')
      t.notIncludes(await ui.bodyText(s.page), TICKET_A1, '迟到旧响应不得回填第一张票码')
      t.includes(await ui.bodyText(s.page), TICKET_A2, '新状态保持显示')
      await t.screenshot(s.page, '01-late-response')
    },
  },
  {
    id: 'WT-16',
    title: '错误响应：清除票面、显示错误并可重试恢复',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      world.use((ctx) => {
        if (ctx.kind === 'issuance' && world.flags.failIssuance) {
          return { status: 503, body: { status: 503, code: 'SERVICE_UNAVAILABLE', detail: '票务服务暂不可用，请稍后重试' } }
        }
        return undefined
      })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      world.flags.failIssuance = true
      await ui.clickRefreshPass(s.page)
      await waitUntil(async () => (await ui.bodyText(s.page)).includes('票务服务暂不可用'), 8000, '错误提示出现')
      await ui.waitNoQr(s.page)
      t.check((await s.page.getByRole('button', { name: /刷新订单/ }).count()) > 0, '错误状态保留重试入口')
      t.notIncludes(await ui.bodyText(s.page), TICKET_A1, '错误状态不得残留票码')
      await t.screenshot(s.page, '01-error')
      world.flags.failIssuance = false
      await s.page.getByRole('button', { name: /刷新订单/ }).first().click()
      await ui.waitForQr(s.page)
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 2 张', '重试后恢复票面')
      await t.screenshot(s.page, '02-retry')
    },
  },
  {
    id: 'WT-17',
    title: '401：退出会话、清除票面并回到登录',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      world.use((ctx) => {
        if (ctx.kind === 'order' && world.flags.force401) {
          world.flags.force401 = false
          return { status: 401, body: { status: 401, code: 'UNAUTHENTICATED', detail: '登录状态已失效' } }
        }
        return undefined
      })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      world.flags.force401 = true
      await ui.clickRefreshPass(s.page)
      await waitUntil(async () => (await s.page.evaluate(() => location.hash)).startsWith('#/login'), 8000, '401 后跳转登录')
      await s.page.getByRole('heading', { name: '欢迎回来' }).waitFor({ timeout: 8000 })
      t.includes(await ui.bodyText(s.page), '登录已过期，请重新登录', '提示会话失效原因')
      t.equal(await s.page.evaluate(() => sessionStorage.getItem('tourist-v1')), null, '清除本地游客会话')
      t.equal(await ui.qr(s.page).count(), 0, '登录页不再显示票码')
      await t.screenshot(s.page, '01-401-login')
    },
  },
  {
    id: 'WT-18',
    title: '退出换号：旧账号迟到响应不得回填到新账号票面',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const aliceBundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const bobBundle = makeBundle({
        orderNo: ORDER_B, attractionName: '云水古镇', tickets: [{ ticketCode: TICKET_B1 }, { ticketCode: TICKET_B2 }],
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [aliceBundle] })
      const bob = bobAccount([bobBundle])
      const world = createTouristWorld({ now: clockAt, accounts: [alice, bob], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      const gate = world.hold('order')
      await ui.clickRefreshPass(s.page)
      await gate.waitFor(1)
      await s.page.getByRole('button', { name: '退出登录', exact: true }).click()
      await waitUntil(async () => (await s.page.getByRole('link', { name: /登录 \/ 注册/ }).count()) > 0, 8000, '退出后回到未登录页头')
      await ui.openHash(s.page, '#/login')
      await s.page.getByRole('heading', { name: '欢迎回来' }).waitFor({ timeout: 8000 })
      await s.page.getByLabel('用户名').fill('bobby')
      await s.page.getByLabel('密码').fill(bob.password)
      await s.page.getByRole('button', { name: '登录', exact: true }).click()
      await waitUntil(async () => (await s.page.locator('header').innerText()).includes('bobby'), 8000, '以 bob 登录')
      await ui.openHash(s.page, `#/ticket/${ORDER_B}`)
      await ui.waitForQr(s.page)
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 2 张', 'bob 的票面加载')
      t.includes(await ui.bodyText(s.page), TICKET_B1, 'bob 的票码显示')
      t.notIncludes(await ui.bodyText(s.page), TICKET_A1, 'bob 票面不出现 alice 票码')
      gate.release()
      await sleep(500)
      t.includes(await s.page.locator('header').innerText(), 'bobby', '旧响应到达后仍是 bob 登录')
      t.includes(await ui.bodyText(s.page), TICKET_B1, '旧响应到达后 bob 票码仍在')
      t.notIncludes(await ui.bodyText(s.page), TICKET_A1, '旧账号票码没有回填')
      await t.screenshot(s.page, '01-account-switch')
    },
  },
  {
    id: 'WT-19',
    title: '旧账号迟到 401：不得注销已切换的新账号会话',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const aliceBundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const bobBundle = makeBundle({
        orderNo: ORDER_B, attractionName: '云水古镇', tickets: [{ ticketCode: TICKET_B1 }, { ticketCode: TICKET_B2 }],
      })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [aliceBundle] })
      const bob = bobAccount([bobBundle])
      const world = createTouristWorld({ now: clockAt, accounts: [alice, bob], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      const gate = world.hold('order')
      await ui.clickRefreshPass(s.page)
      await gate.waitFor(1)
      await s.page.getByRole('button', { name: '退出登录', exact: true }).click()
      await waitUntil(async () => (await s.page.getByRole('link', { name: /登录 \/ 注册/ }).count()) > 0, 8000, '退出后回到未登录页头')
      await ui.openHash(s.page, '#/login')
      await s.page.getByRole('heading', { name: '欢迎回来' }).waitFor({ timeout: 8000 })
      await s.page.getByLabel('用户名').fill('bobby')
      await s.page.getByLabel('密码').fill(bob.password)
      await s.page.getByRole('button', { name: '登录', exact: true }).click()
      await waitUntil(async () => (await s.page.locator('header').innerText()).includes('bobby'), 8000, '以 bob 登录')
      await ui.openHash(s.page, `#/ticket/${ORDER_B}`)
      await ui.waitForQr(s.page)
      gate.release({
        status: 401,
        body: { status: 401, code: 'UNAUTHENTICATED', detail: '旧会话已失效' },
      })
      await sleep(500)
      t.includes(await s.page.locator('header').innerText(), 'bobby', '旧账号 401 不得注销 bob')
      t.includes(await ui.bodyText(s.page), TICKET_B1, 'bob 票码仍然显示')
      t.notIncludes(await ui.bodyText(s.page), '登录已过期', '不显示旧账号的会话过期提示')
      t.check((await s.page.evaluate(() => location.hash)).startsWith('#/ticket/'), '仍停留在 bob 的电子票页')
      await t.screenshot(s.page, '01-old-401')
    },
  },
  {
    id: 'WT-20',
    title: '重载：不沿用旧票码，重新核对后才显示',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      const gate = world.hold('sessionCheck')
      const checksBefore = world.count('sessionCheck')
      await s.page.reload({ waitUntil: 'domcontentloaded' })
      await gate.waitFor(1)
      await waitUntil(async () => (await ui.waitingText(s.page).count()) > 0, 8000, '重载后显示核对状态')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '重载后会话校验未返回')
      await t.screenshot(s.page, '01-reload-waiting')
      gate.release()
      await ui.waitForQr(s.page)
      t.equal(world.count('sessionCheck'), checksBefore + 1, '重载后重新做会话校验')
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 2 张', '核对通过后显示票面')
    },
  },
  {
    id: 'WT-21',
    title: '复制受控：允许时复制当前票码，禁止后不再提供可用复制且剪贴板不变',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      await s.page.evaluate(() => navigator.clipboard.writeText('sentinel'))
      await ui.passSection(s.page).getByRole('button', { name: /复制/ }).first().click()
      await waitUntil(async () => ui.passSection(s.page).getByText('已复制', { exact: true }).count(), 5000, '复制成功提示')
      t.equal(await s.page.evaluate(() => navigator.clipboard.readText()), TICKET_A1, '允许复制时剪贴板为当前票码')
      for (const ticket of bundle.issuance.tickets) {
        Object.assign(ticket, {
          status: 'USED', canDisplayCode: false, canRedeem: false, redeemReason: 'TICKET_ALREADY_USED',
        })
      }
      await ui.clickRefreshPass(s.page)
      await ui.waitForUsedProgress(s.page, '已核销 2 / 2 张')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A2, '两张均已用后')
      t.check(!(await ui.hasEnabledCopyButton(s.page)), '禁止状态下没有可点击的复制按钮')
      t.equal(await s.page.evaluate(() => navigator.clipboard.readText()), TICKET_A1, '禁止状态没有改写剪贴板')
      await t.screenshot(s.page, '01-copy-blocked')
    },
  },
  {
    id: 'WT-23',
    title: '单票遮码：已出示票转为 blocked/USED/VOID/当前闭园/订单关闭时，二维码、票码、可用复制同时消失',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: [{ ticketCode: TICKET_A1 }] })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      const ticket = bundle.issuance.tickets[0]
      const restore = () => Object.assign(ticket, {
        status: 'UNUSED', canDisplayCode: true, canRedeem: true, redeemReason: null,
        nextBoundaryAt: null, closureStartsAt: null, closureEndsAt: null,
        attractionName: ATTRACTION, startsAt: START, endsAt: END,
      })
      const refreshToQr = async () => {
        restore()
        bundle.order.nextBoundaryAt = null
        await ui.clickRefreshPass(s.page)
        await ui.waitForQr(s.page)
        t.includes(await ui.currentTicketLabel(s.page), '第 1 / 1 张', '恢复后仍为第 1 张（共 1 张）')
      }
      await ui.waitForQr(s.page)
      t.includes(await ui.bodyText(s.page), TICKET_A1, '初始已出示完整票码')

      Object.assign(ticket, { canDisplayCode: false, canRedeem: false, redeemReason: null })
      await ui.clickRefreshPass(s.page)
      await ui.waitReason(s.page, '请刷新核对入园状态')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '已出示票转为 blocked')
      t.check((await ui.passSection(s.page).count()) > 0, 'blocked 时 TicketPass 仍保留')
      t.includes(await ui.passSection(s.page).innerText(), '第 1 张 · 待使用', 'blocked 时只保留票序/状态')
      await t.screenshot(s.page, '01-blocked')

      await refreshToQr()
      Object.assign(ticket, {
        status: 'USED', canDisplayCode: false, canRedeem: false, redeemReason: 'TICKET_ALREADY_USED',
      })
      await ui.clickRefreshPass(s.page)
      await ui.waitReason(s.page, '已核销')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '已出示票转为 USED')
      t.includes(await ui.passSection(s.page).innerText(), '第 1 张 · 已核销', 'USED 时只保留票序/状态')
      await t.screenshot(s.page, '02-used')

      await refreshToQr()
      Object.assign(ticket, { status: 'VOID', canDisplayCode: false, canRedeem: false, redeemReason: 'TICKET_VOIDED' })
      await ui.clickRefreshPass(s.page)
      await ui.waitReason(s.page, '已作废')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '已出示票转为 VOID')
      t.includes(await ui.passSection(s.page).innerText(), '第 1 张 · 已作废', 'VOID 时只保留票序/状态')
      await t.screenshot(s.page, '03-void')

      await refreshToQr()
      Object.assign(ticket, {
        canDisplayCode: false, canRedeem: false, redeemReason: 'TEMPORARY_CLOSURE',
        closureStartsAt: '2026-12-16T10:00:00+08:00', closureEndsAt: '2026-12-16T11:00:00+08:00',
        nextBoundaryAt: '2026-12-16T11:00:00+08:00',
      })
      bundle.order.nextBoundaryAt = '2026-12-16T11:00:00+08:00'
      await ui.clickRefreshPass(s.page)
      await ui.waitReason(s.page, '临时闭园')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '已出示票转为当前闭园')
      t.includes(await ui.passSection(s.page).innerText(), '第 1 张 · 待使用', '当前闭园时只保留票序/状态')
      await t.screenshot(s.page, '04-closure')

      await refreshToQr()
      bundle.order.status = 'CLOSED'
      bundle.order.useState = 'CLOSED'
      bundle.refund.orderStatus = 'CLOSED'
      bundle.refund.useState = 'CLOSED'
      await ui.clickRefreshPass(s.page)
      await waitUntil(async () => (await ui.bodyText(s.page)).includes('已关闭'), 8000, '订单关闭状态显示')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '订单关闭后')
      t.equal(await ui.passSection(s.page).count(), 0, '订单关闭后不再渲染 TicketPass')
      await t.screenshot(s.page, '05-order-closed')
    },
  },
  {
    id: 'WT-24',
    title: '下一张/标签切换：先遮旧码并断复制，order 与 issuance 都被挂住时仍不显示旧码，回包后才显示新票',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 2 张', '初始第 1 张')

      const orderBefore = world.count('order')
      const issuanceBefore = world.count('issuance')
      const gateOrder = world.hold('order')
      await ui.clickNextTicket(s.page)
      await gateOrder.waitFor(1)
      t.equal(world.count('order'), orderBefore + 1, '点击“下一张”后确实重读 order')
      t.equal(world.count('issuance'), issuanceBefore, 'order 未回包时不发新的 issuance 请求')
      await waitUntil(async () => (await ui.loadingOrderText(s.page).count()) > 0, 8000, '等待中的核对状态')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '下一张的 order 未回包期间')
      t.check((await ui.waitingText(s.page).count()) === 0, '订单核对期间不渲染旧票面')
      await t.screenshot(s.page, '01-next-order-held')

      const gateIssuance = world.hold('issuance')
      gateOrder.release()
      await gateIssuance.waitFor(1)
      t.equal(world.count('issuance'), issuanceBefore + 1, 'order 回包后继续重读 issuance')
      await sleep(150)
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '下一张的 issuance 未回包期间')
      t.notIncludes(await ui.bodyText(s.page), TICKET_A2, '新票码在 issuance 回包前不显示')
      await t.screenshot(s.page, '02-next-issuance-held')
      gateIssuance.release()
      await ui.waitForQr(s.page)
      t.includes(await ui.currentTicketLabel(s.page), '第 2 / 2 张', '回包后显示第 2 张')
      t.includes(await ui.bodyText(s.page), TICKET_A2, '回包后显示第 2 张票码')
      t.notIncludes(await ui.bodyText(s.page), TICKET_A1, '旧票码不残留')

      const orderBeforeTab = world.count('order')
      const issuanceBeforeTab = world.count('issuance')
      const gateOrderTab = world.hold('order')
      await ui.selectTab(s.page, 1)
      await gateOrderTab.waitFor(1)
      t.equal(world.count('order'), orderBeforeTab + 1, '点击其他票序后确实重读 order')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A2, '票序切换的 order 未回包期间')
      const gateIssuanceTab = world.hold('issuance')
      gateOrderTab.release()
      await gateIssuanceTab.waitFor(1)
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A2, '票序切换的 issuance 未回包期间')
      t.equal(world.count('issuance'), issuanceBeforeTab + 1, '票序切换后确实重读 issuance')
      gateIssuanceTab.release()
      await ui.waitForQr(s.page)
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 2 张', '回包后显示第 1 张')
      t.includes(await ui.bodyText(s.page), TICKET_A1, '回包后显示第 1 张票码')
      t.notIncludes(await ui.bodyText(s.page), TICKET_A2, '切换后旧票码不残留')
      t.check(world.requests.every((item) => item.method === 'GET'), '切票与重读过程没有写请求')
      await t.screenshot(s.page, '03-tab-switch')
    },
  },
  {
    id: 'WT-25',
    title: '服务端 Date 与页面本地时钟明显不同频：按服务端时间判定出示/过期',
    async fn({ t, browser, options }) {
      const setup = async ({ pageLocal, serverDate, expectCode }) => {
        const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
        const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
        const world = createTouristWorld({ now: pageLocal, accounts: [alice], baseUrl: options.server.url })
        world.responseDateMs = serverDate
        const s = await ui.createTouristSession({
          browser, t, world, clockAt: pageLocal, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
        })
        await ui.waitForPass(s.page)
        if (expectCode) {
          await ui.waitForQr(s.page)
          await ui.waitReason(s.page, '可入园')
          t.includes(await ui.bodyText(s.page), TICKET_A1, '服务端时间在窗口内时显示票码')
          t.notIncludes(await ui.bodyText(s.page), '已过期', '服务端时间在窗口内时不得显示已过期')
        } else {
          await ui.waitReason(s.page, '已过期')
          await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '服务端时间已过结束时刻')
        }
        const pageNow = await s.page.evaluate(() => new Date().toISOString())
        t.note(`clock-${pageLocal}-${serverDate}`, {
          pageLocalAtLoad: new Date(pageLocal).toISOString(),
          pageDateAtAssertion: pageNow,
          serverDateHeader: new Date(serverDate).toISOString(),
          firstSessionCheckResponseDate: world.requests.find((item) => item.kind === 'sessionCheck')?.responseDate,
        })
        t.note(`requests-${new Date(pageLocal).toISOString()}-${new Date(serverDate).toISOString()}`, world.requests)
        return s
      }
      await setup({ pageLocal: AT_IN_WINDOW, serverDate: AT_EXPIRED, expectCode: false })
      await t.screenshot(t.page, '01-local-1030-server-1205')
      await setup({ pageLocal: AT_EXPIRED, serverDate: AT_IN_WINDOW, expectCode: true })
      await t.screenshot(t.page, '02-local-1205-server-1030')
    },
  },
  {
    id: 'WT-26',
    title: '断网立即遮码并禁用复制；恢复联网后重新核对并恢复票面',
    async fn({ t, browser, options }) {
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      const issuanceBefore = world.count('issuance')
      const orderBefore = world.count('order')
      await s.context.setOffline(true)
      await waitUntil(async () => (await s.page.evaluate(() => navigator.onLine)) === false, 8000, '浏览器进入离线')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, 'offline 后')
      t.check(!(await ui.hasEnabledCopyButton(s.page)), 'offline 后没有可用复制')
      t.note('offlineBody', (await ui.bodyText(s.page)).slice(0, 400))
      await t.screenshot(s.page, '01-offline')
      await s.context.setOffline(false)
      await waitUntil(async () => (await s.page.evaluate(() => navigator.onLine)) === true, 8000, '浏览器恢复在线')
      await waitUntil(() => world.count('issuance') > issuanceBefore || world.count('order') > orderBefore, 8000, '恢复在线后重新核对')
      await ui.waitForQr(s.page)
      await ui.waitReason(s.page, '可入园')
      t.includes(await ui.bodyText(s.page), TICKET_A1, '恢复在线重查后票码恢复')
      t.note('issuanceBeforeOffline', issuanceBefore)
      t.note('issuanceAfterOnline', world.count('issuance'))
      await t.screenshot(s.page, '02-online-recovered')
    },
  },
  {
    id: 'WT-22',
    title: '真实构建回归：生产构建下重复核心票面与隐藏复核',
    async fn({ t, browser, options }) {
      if (options.mode !== 'built') {
        t.skip('仅在 --mode built 时运行；dev 模式不把真实构建结果当作已验证')
        return
      }
      const clockAt = AT_IN_WINDOW
      const bundle = makeBundle({ orderNo: ORDER_A, tickets: twoTickets() })
      const alice = makeAccount({ username: 'alice', token: 'tok-alice', bundles: [bundle] })
      const world = createTouristWorld({ now: clockAt, accounts: [alice], baseUrl: options.server.url })
      const s = await ui.createTouristSession({
        browser, t, world, clockAt, hash: `/ticket/${ORDER_A}`, session: ui.seedSession(alice),
      })
      await ui.waitForQr(s.page)
      t.includes(await ui.bodyText(s.page), TICKET_A1, '构建产物显示票码')
      const gate = world.hold('sessionCheck')
      await ui.setPageHidden(s.page, true)
      await waitUntil(async () => (await ui.waitingText(s.page).count()) > 0, 8000, '构建产物切后台遮蔽')
      await ui.verifyNoCodeOrCopy(s.page, t, TICKET_A1, '构建产物切后台后')
      await ui.setPageHidden(s.page, false)
      await gate.waitFor(1)
      gate.release()
      await ui.waitForQr(s.page)
      t.includes(await ui.currentTicketLabel(s.page), '第 1 / 2 张', '构建产物复核后恢复票面')
      await t.screenshot(s.page, '01-built-ticket')
    },
  },
]

function usage() {
  console.log(`用法：node run-tourist.cjs [选项]
  --mode dev|built    dev 用 Vite 开发服务器；built 先构建到 web/.build/tourist 再以静态站运行
  --only WT-01,WT-03  仅运行指定用例
  --out <dir>         证据目录（必须位于 web 内；默认 evidence/tourist-<mode>-<时间>）
  --port <n>          端口（dev 默认 58401，built 默认 58411；也可用 TOURIST_TEST_PORT）
  --headed            显示浏览器窗口
  --list              只列用例
  --help              显示本说明
环境变量：WT_PLAYWRIGHT_MODULE / PLAYWRIGHT_MODULE、WT_CHROMIUM_EXECUTABLE、TOURIST_WEB_DIR

本目录是正式源码包；运行前必须复制到 草稿/M5.5/<批次>/web，在副本中生成构建和证据。`)
}

async function main() {
  const options = parseArgs(process.argv.slice(2))
  if (options.help) {
    usage()
    return
  }
  if (options.list) {
    for (const test of tests) console.log(`${test.id}  ${test.title}`)
    return
  }
  if (path.resolve(webDir).toLowerCase() === path.resolve(formalPackageDir).toLowerCase()) {
    console.error('这是 scripts/internal/test/m55/web 正式源码包，不能在原地生成构建或证据。'
      + '请先复制到 草稿/M5.5/<批次>/web，再从副本运行。')
    process.exitCode = 2
    return
  }
  const stamp = new Date().toISOString().replace(/[:.]/g, '-')
  const outDir = path.resolve(options.out || path.join(webDir, 'evidence', `tourist-${options.mode}-${stamp}`))
  assertInside(webDir, outDir, '证据目录')
  fs.mkdirSync(outDir, { recursive: true })

  const { module: playwright, path: playwrightPath } = resolvePlaywright()
  let server
  let browser
  try {
    const port = options.port || Number(process.env.TOURIST_TEST_PORT || (options.mode === 'built' ? 58411 : 58401))
    if (options.mode === 'dev') {
      server = await startVite({
        appDir: touristDir,
        configFile: path.join(webDir, 'vite.tourist.config.mjs'),
        port,
        env: { TOURIST_TEST_PORT: String(port) },
        logFile: path.join(outDir, 'vite-tourist.log'),
      })
    } else {
      const build = await buildVite({
        appDir: touristDir,
        configFile: path.join(webDir, 'vite.tourist.config.mjs'),
        port,
        env: { TOURIST_TEST_PORT: String(port) },
        logFile: path.join(outDir, 'vite-tourist-build.log'),
      })
      if (build.code !== 0) {
        throw new Error(`Vite 构建失败（exit ${build.code}），详见 ${path.join(outDir, 'vite-tourist-build.log')}`)
      }
      server = await startStaticServer({
        rootDir: path.join(webDir, '.build', 'tourist'), port, label: 'tourist-built',
      })
    }
    const launched = await launchBrowser(playwright.chromium, { headed: options.headed })
    browser = launched.browser
    const meta = {
      mode: options.mode,
      node: process.version,
      playwright: (() => { try { return require(path.join(path.dirname(playwrightPath), 'package.json')).version } catch { return null } })(),
      browserVersion: browser.version(),
      executablePath: launched.executablePath || 'playwright-default',
      webDir,
      touristDir,
      port,
      git: gitMeta(),
    }
    options.server = server
    const summary = await runSuite({ suite: `tourist-${options.mode}`, tests, browser, options, outDir, meta })
    console.log(`\n结果：通过 ${summary.counts.passed}，失败 ${summary.counts.failed}，跳过 ${summary.counts.skipped}，共 ${summary.counts.selected}`)
    console.log(`证据：${outDir}`)
    if (summary.counts.failed > 0) process.exitCode = 1
  } finally {
    if (browser) await browser.close().catch(() => {})
    if (server) await server.stop().catch(() => {})
  }
}

main().catch((error) => {
  console.error(describeError(error))
  process.exitCode = 1
})
