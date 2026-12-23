'use strict'

const { sleep, waitUntil } = require('./common.cjs')

const VERIFYING_TEXT = '正在核对最新信息…'
const LOADING_ORDER_TEXT = '正在核对订单…'

async function createTouristSession({
  browser, t, world, clockAt, hash, session = null, viewport = { width: 1180, height: 900 },
}) {
  const context = await browser.newContext({
    viewport,
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
  })
  await context.grantPermissions(['clipboard-read', 'clipboard-write']).catch(() => {})
  await context.addInitScript(() => {
    Object.defineProperty(document, 'hidden', {
      configurable: true,
      get: () => window.__wtHidden === true,
    })
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => (window.__wtHidden === true ? 'hidden' : 'visible'),
    })
  })
  if (session) {
    await context.addInitScript(({ key, value }) => {
      if (sessionStorage.getItem('__wt_seeded') === '1') return
      sessionStorage.setItem('__wt_seeded', '1')
      sessionStorage.setItem(key, JSON.stringify(value))
    }, { key: 'tourist-v1', value: session })
  }
  await context.route('**/api/v1/**', (route) => world.handle(route))
  const page = await context.newPage()
  const pageErrors = []
  page.on('pageerror', (error) => pageErrors.push(String(error)))
  await page.clock.install({ time: new Date(clockAt) })
  // pauseAt 不能向过去跳；页面加载本身会消耗毫秒，所以必须在 goto 前冻结在同一时刻。
  await page.clock.pauseAt(new Date(clockAt))
  await page.goto(`${world.baseUrl}/#${hash}`)
  t.track(page)
  t.note('requests', world.requests)
  t.note('pageErrors', pageErrors)
  const sessionRef = { context, page, pageErrors, world }
  t.onCleanup(async () => {
    await context.close().catch(() => {})
  })
  return sessionRef
}

function passSection(page) {
  return page.locator('section').filter({
    has: page.getByRole('heading', { name: '电子票', exact: true }),
  }).first()
}

function qr(page) {
  return page.getByRole('img', { name: '入园二维码', exact: true })
}

function waitingText(page) {
  return page.getByText(VERIFYING_TEXT, { exact: true })
}

function loadingOrderText(page) {
  return page.getByText(LOADING_ORDER_TEXT, { exact: true })
}

async function waitForPass(page, timeoutMs = 12000) {
  await waitUntil(async () => (await passSection(page).count()) > 0, timeoutMs, '电子票区域出现')
  return passSection(page)
}

async function waitForQr(page, timeoutMs = 12000) {
  await waitUntil(async () => (await qr(page).count()) > 0, timeoutMs, '入园二维码出现')
  return qr(page)
}

async function waitNoQr(page, timeoutMs = 8000) {
  await waitUntil(async () => (await qr(page).count()) === 0, timeoutMs, '入园二维码消失')
}

async function waitReason(page, text, timeoutMs = 10000) {
  await waitUntil(async () => {
    const item = passSection(page).getByText(text, { exact: true }).first()
    return (await item.count()) > 0 && await item.isVisible()
  }, timeoutMs, `票面出现「${text}」`)
}

async function bodyText(page) {
  return page.locator('body').innerText()
}

async function currentTicketLabel(page) {
  const item = passSection(page).getByText(/· 第 \d+ \/ \d+ 张/).first()
  return (await item.count()) ? item.innerText() : ''
}

async function usedProgressText(page) {
  const item = page.getByText(/已核销 \d+ \/ \d+ 张/).first()
  return (await item.count()) ? item.innerText() : ''
}

async function waitForUsedProgress(page, label, timeoutMs = 10000) {
  await waitUntil(async () => {
    const text = await usedProgressText(page)
    return text.includes(label)
  }, timeoutMs, `核销进度显示「${label}」`)
}

async function selectTab(page, ordinal, timeoutMs = 8000) {
  const button = passSection(page).getByRole('button', { name: new RegExp(`第\\s*${ordinal}\\s*张`) }).first()
  await waitUntil(async () => (await button.count()) > 0, timeoutMs, `第 ${ordinal} 张标签出现`)
  await button.click()
}

async function clickNextTicket(page) {
  const button = passSection(page).getByRole('button', { name: /下一张未用票/ }).first()
  await waitUntil(async () => (await button.count()) > 0, 8000, '「下一张未用票」按钮出现')
  await button.click()
}

async function clickRefreshPass(page) {
  const button = passSection(page).getByRole('button', { name: /刷新票面/ }).first()
  await button.click()
}

async function hasEnabledCopyButton(page) {
  const buttons = passSection(page).getByRole('button', { name: /复制/ })
  const count = await buttons.count()
  for (let i = 0; i < count; i += 1) {
    if (await buttons.nth(i).isVisible() && await buttons.nth(i).isEnabled()) return true
  }
  return false
}

async function verifyNoCodeOrCopy(page, t, code, reason) {
  await waitNoQr(page)
  t.check(!(await hasEnabledCopyButton(page)), `${reason}：不得有可用的复制操作`)
  const text = await bodyText(page)
  t.notIncludes(text, code, `${reason}：完整票码不得出现在页面文本中`)
}

async function openHash(page, hash) {
  await page.evaluate((value) => { location.hash = value }, hash)
}

async function setPageHidden(page, hidden) {
  await page.evaluate((value) => {
    window.__wtHidden = value
    document.dispatchEvent(new Event('visibilitychange'))
  }, hidden)
}

async function tick(world, page, ms) {
  world.advance(ms)
  await page.clock.fastForward(ms)
}

function seedSession(account) {
  return {
    id: account.id,
    username: account.username,
    role: 'TOURIST',
    token: account.token,
    expiresAt: new Date(account.expiresAt).toISOString(),
  }
}

module.exports = {
  VERIFYING_TEXT,
  LOADING_ORDER_TEXT,
  createTouristSession,
  passSection,
  qr,
  waitingText,
  loadingOrderText,
  waitForPass,
  waitForQr,
  waitNoQr,
  waitReason,
  bodyText,
  currentTicketLabel,
  usedProgressText,
  waitForUsedProgress,
  selectTab,
  clickNextTicket,
  clickRefreshPass,
  hasEnabledCopyButton,
  verifyNoCodeOrCopy,
  openHash,
  setPageHidden,
  tick,
  seedSession,
  sleep,
}
