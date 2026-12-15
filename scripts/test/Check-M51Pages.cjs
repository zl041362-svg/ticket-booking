// Run the actual page handlers without WeChat rendering. Simulate transport and lifecycle only.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')

function page(name, dependencies) {
  const file = path.resolve(__dirname, '../../weixing/src/pages', name, name + '.vue')
  const script = fs.readFileSync(file, 'utf8').split('<script>')[1].split('</script>')[0]
    .replace(/^import .*$/gm, '').replace('export default', 'module.exports =')
  const module = {}
  vm.runInNewContext(script, { module, ...dependencies }, {filename: file})
  const hooks = module.exports
  return Object.assign(hooks.data(), hooks.methods, hooks, { $nextTick() {} })
}

async function main() {
  let viewer = { username: 'A', token: 'a' }
  const loadSession = () => viewer
  const summary = { status: 'PAID', quantity: 2, usedCount: 1, totalPriceFen: 16000 }
  let finish
  const list = page('orders', {
    LoginForm: {}, loadSession, money: String, beijingDateTime: String,
    uni: { stopPullDownRefresh() {} },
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
  await list.refresh()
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

  const ticket = {ordinal: 2, status: 'UNUSED', endsAt: new Date(Date.now()+60000).toISOString(),
    ticketCode: 'fixture', canDisplayCode: true, canRedeem: false}
  let copies = 0
  const view = page('ticket', {
    loadSession, StateCard: {}, ticketStatusText: String, beijingDateTime: String,
    orderUseState: o => o?.useState, validOrder: Boolean, validIssuance: Boolean,
    fetchOrder: async () => ({statusCode: 200, data: {orderNo: 'order', useState: 'USABLE'}}),
    fetchIssuance: async () => ({statusCode: 200, data: {payment: {}, tickets: [{ordinal:1},ticket]}}),
    encodeQr: value => ({value}), setTimeout: () => 1, clearTimeout() {},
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
