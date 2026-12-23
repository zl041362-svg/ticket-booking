// Run the actual page handlers without WeChat rendering. Simulate transport and lifecycle only.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')

function page(name, dependencies) {
  const file = name === 'BookingPanel'
    ? path.resolve(__dirname, '../../../weixing/src/components/BookingPanel.vue')
    : path.resolve(__dirname, '../../../weixing/src/pages', name, name + '.vue')
  const script = fs.readFileSync(file, 'utf8').split('<script>')[1].split('</script>')[0]
    .replace(/^import [^}]*\} from .*$/gm, '').replace(/^import .*$/gm, '')
    .replace('export default', 'module.exports =')
  const module = {}
  vm.runInNewContext(script, { module, NearbyPanel: {}, ...dependencies }, {filename: file})
  const hooks = module.exports
  return Object.assign(hooks.data(), hooks.methods, hooks, { $nextTick() {} })
}

async function checkOrderRecovery() {
  const booking = await import('../../../weixing/src/services/booking.js')
  const viewer = { username: 'test', origin: 'demo', token: 'a', expiresAt: '2099-01-01T00:00:00+08:00' }
  const keys = booking.orderStorageKeys(viewer)
  const store = new Map()
  const submissions = []
  const ticket = { code: 'ADULT', unitPriceFen: 8000, refundPolicyCode: 'FULL_REFUND_BEFORE_START' }
  let lookup
  const panel = page('BookingPanel', {
    ...booking, resolveBaseUrl: () => viewer.origin,
    uni: { setStorageSync: store.set.bind(store), removeStorageSync: store.delete.bind(store),
      getStorageSync: store.get.bind(store), showToast() {} },
    placeOrder: async pending => {
      submissions.push({...pending})
      if (submissions.length === 1) return { statusCode: 409, data: {
        code: 'OFFER_CHANGED', latestOffer: {unitPriceFen: 9000, refundPolicyCode: 'NO_REFUND', refundRule: '不可退'},
      }}
      throw Error('response lost')
    },
    fetchOrderByRequest: async id => {
      assert.equal(id, submissions[1].requestId)
      if (!lookup) throw Error('offline')
      return lookup
    },
  })
  Object.assign(panel, { viewer, selectedCode: ticket.code, ticketTypes: [ticket], sessionCode: 'QA',
    available: 6, sessionReady: true, recoveryLoaded: true, quantity: 2, $emit() {} })
  for (const key of ['canBook', 'selectedTicket']) {
    Object.defineProperty(panel, key, { get: panel.computed[key] })
  }
  await panel.submitBooking()
  assert.equal(submissions.length, 1)
  assert.equal(submissions[0].expectedUnitPriceFen, 8000)
  assert.equal(panel.pending, null)
  assert.match(panel.bookingMessage, /不可退/)
  await panel.submitBooking()
  const request = submissions[1]
  assert.notEqual(request.requestId, submissions[0].requestId)
  assert.equal(request.quantity, 2)
  assert.equal(request.expectedUnitPriceFen, 9000)
  assert.equal(request.expectedPolicyCode, 'NO_REFUND')
  assert.equal(store.get(keys.pending).requestId, request.requestId)
  assert.notEqual(keys.pending, booking.orderStorageKeys({...viewer, origin: 'other'}).pending)
  assert.notEqual(keys.pending, booking.orderStorageKeys({...viewer, username: 'other'}).pending)
  await panel.restoreOrder()
  assert.equal(panel.canReplay, false)
  assert.equal(panel.canBook, false)
  lookup = {statusCode: 404, data: {code: 'NOT_FOUND'}}
  await panel.checkPending()
  assert.equal(panel.canReplay, true)
  await panel.sendPending()
  assert.deepEqual(submissions[2], request)
  lookup = {statusCode: 200, data: {...request, orderNo: 'resolved', status: 'PENDING_PAYMENT',
    attractionName: 'test', ticketTypeName: 'adult', startsAt: 'start', endsAt: 'end', salesCutoffAt: 'cutoff',
    createdAt: 'creation', payDeadlineAt: viewer.expiresAt, refundRule: '不可退', refundPolicy: {code: 'NO_REFUND'},
    unitPriceFen: 9000, totalPriceFen: 18000}}
  await panel.checkPending()
  assert.equal(panel.pending, null)
  assert.equal(store.has(keys.pending), false)
  assert.equal(store.get(keys.latest), 'resolved')
  console.log('PASS quote change, explicit resubmit, lost response, recovery and retry')
}

async function main() {
  await checkOrderRecovery()
  let viewer = { username: 'A', token: 'a' }
  const loadSession = () => viewer
  const summary = { status: 'PAID', quantity: 2, usedCount: 1, totalPriceFen: 16000 }
  let finish
  let refreshed
  const stopped = new Promise(resolve => { refreshed = resolve })
  const list = page('orders', {
    LoginForm: {}, loadSession, money: String, beijingDateTime: String,
    uni: { stopPullDownRefresh: refreshed },
    fetchOrders: async (token, group, cursor) => {
      if (group === 'CLOSED') return new Promise(resolve => { finish = resolve })
      const items = token === 'a' ? [{...summary, orderNo: cursor ? 'older' : 'recent'}] : []
      return {statusCode: 200, data: {items, nextCursor: cursor ? null : 'page2'}}
    },
  })
  await list.login(viewer)
  await list.load(true)
  assert.equal(list.items.map(i => i.orderNo).join(','), 'recent,older')
  assert.equal(list.cursor, null)
  list.onPullDownRefresh()
  await stopped
  assert.equal(list.items.length, 1)
  list.filter = 5
  const stale = list.refresh()
  list.onHide()
  viewer = {username: 'B', token: 'b'}
  await list.login(viewer)
  finish({statusCode: 200, data: {items: [{...summary, orderNo: 'private'}]}})
  await stale
  assert.equal(list.items.length, 0)
  assert.equal(list.filter, 0)

  viewer.expiresAt = '2099-01-01T00:00:00+08:00'
  const ticket = {ordinal: 2, status: 'UNUSED', endsAt: new Date(Date.now()+60000).toISOString(),
    ticketCode: 'ET-' + 'A'.repeat(32), canDisplayCode: true, canRedeem: false}
  let copies = 0
  const view = page('ticket', {
    loadSession, StateCard: {}, ticketStatusText: String, beijingDateTime: String,
    orderUseState: o => o?.useState, validOrder: Boolean, validIssuance: Boolean,
    fetchOrder: async () => ({statusCode: 200, data: {orderNo: 'order', useState: 'USABLE', status:'PAID', quantity:2, totalPriceFen:16000}}),
    fetchIssuance: async () => ({statusCode: 200, data: {payment: {amountFen:16000}, tickets: [{ordinal:1},ticket]}}),
    encodeQr: value => ({value}), setTimeout: () => 1, clearTimeout() {}, setInterval: () => 1, clearInterval() {},
    parseInstant: Date.parse,
    uni: { setClipboardData() { copies++ } },
  })
  view.onLoad({orderNo:'order', ordinal:'2'})
  await view.verifyWithServer()
  assert.equal(view.matrix.value, ticket.ticketCode)
  view.copyCode()
  assert.equal(copies, 1)
  view.onHide()
  assert.equal(view.ticketCode, '')
  assert.equal(view.matrix, null)
  ticket.canDisplayCode = false
  ticket.redeemReason = 'TEMPORARY_CLOSURE'
  view.onShow()
  await view.verifyWithServer()
  assert.equal(view.blockedShort, '临时闭园')
  view.copyCode()
  assert.equal(copies, 1)
  assert.equal(view.ticketCode, '')
  ticket.canDisplayCode = true
  ticket.status = 'USED'
  await view.verifyWithServer()
  assert.equal(view.blockedShort, '已核销')
  assert.equal(view.matrix, null)
  console.log('PASS pagination, refresh, account isolation, ordinal lookup, hide, closure, redemption')
}

main().catch(error => { console.error(error); process.exitCode = 1 })
