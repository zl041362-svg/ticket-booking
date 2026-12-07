const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { setTimeout: delay } = require('node:timers/promises')

async function visibleOrder(mini, orderNo, credentials) {
  await mini.evaluate((url) => { wx.reLaunch({ url }) }, '/pages/index/index?code=DEMO-AM-001')
  const until = Date.now() + 30000
  const retry = async (inspect, ...args) => {
    while (Date.now() < until) {
      const result = await mini.evaluate(inspect, ...args)
      if (result) return result
      await delay(250)
    }
    throw new Error('微信模拟器页面等待超时')
  }
  await retry(() => {
    const page = getCurrentPages().slice(-1)[0]
    const booking = page && page.$vm && page.$vm.$refs.booking
    return Boolean(booking && booking.ticketTypes && booking.ticketTypes.length)
  })
  await mini.evaluate((user, password) => {
    const booking = getCurrentPages().slice(-1)[0].$vm.$refs.booking
    booking.username = user
    booking.password = password
    booking.authenticate(false)
  }, credentials.username, credentials.password)
  await retry((user) => {
    const booking = getCurrentPages().slice(-1)[0].$vm.$refs.booking
    return Boolean(booking && booking.viewer && booking.viewer.username === user)
  }, credentials.username)
  await mini.evaluate((url) => { wx.navigateTo({ url }) },
    '/pages/order/order?orderNo=' + encodeURIComponent(orderNo))
  const state = await retry((expected) => {
    const vm = getCurrentPages().slice(-1)[0].$vm
    if (!vm || vm.order?.orderNo !== expected || !vm.issuance) return false
    return { orderNo: vm.order.orderNo, status: vm.order.status,
      totalPriceFen: vm.order.totalPriceFen, issued: vm.issuance.tickets.length }
  }, orderNo)
  const page = await mini.currentPage()
  const label = await (await page.$('.order-no')).text()
  const statusLabel = await (await page.$('.pill')).text()
  const displayedAmount = await (await page.$('.price')).text()
  assert.equal(label, orderNo)
  assert.equal(statusLabel, '已支付')
  assert.match(displayedAmount, /160\.00/)
  assert.deepEqual(state, { orderNo, status: 'PAID', totalPriceFen: 16000, issued: 2 })
  return { ...state, displayedAmount, statusLabel, route: page.path }
}

async function main() {
  const run = JSON.parse(process.env.TICKET_M41_PAGES)
  const automator = require(run.automatorModule)
  const { chromium } = require(run.playwrightModule)
  const output = {}
  const mini = await automator.connect({ wsEndpoint: run.miniEndpoint })
  try {
    output.mini = await visibleOrder(mini, run.orderNo, run.visitor)
    await mini.screenshot({ path: path.join(run.outputDir, 'wechat-order.png') })
  } finally {
    await mini.disconnect()
  }
  const browser = await chromium.launch()
  try {
    const page = await browser.newPage({ viewport: { width: 1250, height: 980 } })
    await page.goto(run.webOrigin)
    await page.getByRole('button', { name: '订单查询', exact: true }).click()
    await page.locator('#admin-username').fill(run.admin.username)
    await page.locator('#admin-password').fill(run.admin.password)
    await page.getByRole('button', { name: '登录', exact: true }).click()
    await page.locator('#order-number').fill(run.orderNo)
    await page.getByRole('button', { name: '查订单', exact: true }).click()
    await page.locator('.order-details .order-status').getByText('已支付', { exact: true }).waitFor()
    await page.locator('#settlement-title').waitFor()
    const displayed = page.locator('.settlement').getByText('支付单号', { exact: true })
    await displayed.waitFor()
    assert.equal(await page.locator('#found-order').innerText(), run.orderNo)
    const amount = await page.locator('.order-total').innerText()
    assert.match(amount, /160\.00/)
    const settlement = await page.locator('.settlement').innerText()
    assert.match(settlement, /已出票\s*2 张/)
    await page.screenshot({ path: path.join(run.outputDir, 'admin-order.png'), fullPage: true })
    output.admin = { orderNo: run.orderNo, statusLabel: '已支付', displayedAmount: amount, issued: 2,
      browser: 'Chromium', browserVersion: browser.version() }
  } finally {
    await browser.close()
  }
  fs.writeFileSync(path.join(run.outputDir, 'pages.json'), JSON.stringify(output, null, 2) + '\n')
}

main().catch((error) => {
  console.error(error.message)
  process.exitCode = 1
})
