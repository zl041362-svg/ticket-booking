// Execute the actual WeChat component methods and shared contract with simulated platform I/O.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import vm from 'node:vm'
import { fileURLToPath } from 'node:url'
import * as contract from '../../../../shared/nearby.mjs'

const root = fileURLToPath(new URL('../../../../', import.meta.url))
const wx = path.join(root, 'weixing/src')
const read = file => fs.readFileSync(path.join(wx, file), 'utf8')
const componentSource = read('components/NearbyPanel.vue')
const script = componentSource.match(/<script>([\s\S]*?)<\/script>/)[1]
  .replace(/^import\s+[\s\S]*?\sfrom\s+['"][^'"]+['"]\s*$/gm, '')
  .replace('export default', 'component =')
const checks = []
const check = (name, fn) => { fn(); checks.push(name) }
const copy = []
const tick = () => new Promise(resolve => setImmediate(resolve))
const pending = []
let requestHandler, timerId = 0
const timers = new Map()
const context = vm.createContext({
  ...contract, component: null, Date, console,
  request: (url, options) => {
    assert(options.timeout > 0 && options.timeout <= contract.nearbyDeadline)
    pending.push(url)
    return Promise.resolve(requestHandler(url))
  },
  setTimeout: (fn, delay) => {
    assert.equal(delay, 3800)
    timers.set(++timerId, fn)
    return timerId
  },
  clearTimeout: id => timers.delete(id),
  uni: { setClipboardData: value => copy.push(value.data) },
})
vm.runInContext(script, context)
const component = context.component
const make = props => ({ ...props, ...component.data(), ...component.methods })
function response(url, status = 'OK', opts = {}) {
  const parsed = new URL(url, 'http://localhost')
  if (parsed.pathname.includes('/sessions/')) return {
    statusCode: 200, data: { code: 'M56S', attractionCode: 'M56A' }
  }
  const q = Object.fromEntries(parsed.searchParams)
  return { statusCode: 200, data: {
    attractionCode: 'M56A', category: q.category, radius: Number(q.radius), sort: q.sort, page: Number(q.page),
    source: '固定模拟样例', simulated: true, copyAllowed: true, hasMore: false, status,
    items: status === 'OK' ? [{ id: 'fixture', name: q.category + ' 模拟', category: q.category,
      address: '虚构地址', distanceMeters: 200 }] : [], ...opts
  } }
}
check('景点页面挂载实际组件和景点编号', () => assert.match(read('pages/attraction/attraction.vue'), /<NearbyPanel v-if="visible" :code="attraction.code"/))
check('支付成功订单、电子票挂载实际组件和场次编号', () => {
  assert.match(read('pages/order/order.vue'), /<NearbyPanel v-if="nearbyVisible && order.status === 'PAID' && issuance && issuance.payment" :session-code="order.sessionCode"/)
  assert.match(read('pages/tickets/tickets.vue'), /<NearbyPanel v-if="order && paid && useState === 'USABLE'" :session-code="order.sessionCode"/)
})
requestHandler = response
for (const [name, props] of [['详情', { code: 'M56A' }], ['支付成功', { sessionCode: 'M56S' }]]) {
  const page = make(props)
  const before = pending.length
  check(name + '懒加载', () => assert.equal(pending.length, before))
  page.toggle()
  await tick()
  check(name + '餐饮', () => {
    assert.equal(page.result.category, 'DINING')
    assert.match(page.result.items[0].name, /模拟/)
    assert.equal(pending.length - before, props.code ? 1 : 2)
  })
  page.select('category', 'LODGING')
  await tick()
  check(name + '住宿', () => assert.equal(page.result.category, 'LODGING'))
  for (const radius of contract.nearbyRadii) for (const sort of contract.nearbySorts.map(s => s.value)) {
    page.select('radius', radius)
    page.select('sort', sort)
    await tick()
    check(name + '参数 ' + radius + '/' + sort, () => {
      assert.equal(page.result.radius, radius)
      assert.equal(page.result.sort, sort)
    })
  }
  page.toggle()
  check(name + '收起清理', () => { assert(!page.open); assert.equal(page.result, null); assert(!page.busy) })
}
const page = make({ code: 'M56A' })
page.open = true
for (const status of ['EMPTY', 'NO_REFERENCE', 'LIMITED', 'TIMEOUT', 'UNAVAILABLE']) {
  requestHandler = url => response(url, status)
  await page.search()
  check(status + ' 提示且结束等待', () => {
    assert.equal(page.message, contract.nearbyMessages[status])
    assert.equal(page.busy, false)
  })
}
requestHandler = url => response(url, 'OK', { copyAllowed: false, items: [
  { id: 'fixture', name: '缺字段模拟', category: '餐饮', address: null, distanceMeters: null }
] })
await page.search()
check('缺少地址、距离和禁止复制', () => {
  assert.equal(page.result.items[0].address, null)
  assert.equal(page.distance(null), '距离暂无')
  page.copyAddress(page.result.items[0])
  assert.equal(copy.length, 0)
})
requestHandler = response
await page.search()
check('重试恢复并按许可复制', () => {
  page.copyAddress(page.result.items[0])
  assert.deepEqual(copy, ['虚构地址'])
})
let oldResolve
requestHandler = url => url.includes('category=DINING')
  ? new Promise(resolve => { oldResolve = () => resolve(response(url)) })
  : response(url)
page.select('category', 'DINING')
page.select('category', 'LODGING')
await tick()
oldResolve()
await tick()
check('筛选迟到响应被丢弃', () => assert.equal(page.result.category, 'LODGING'))
let lateResolve
requestHandler = url => new Promise(resolve => { lateResolve = () => resolve(response(url)) })
const slow = page.search()
const timer = [...timers.values()][0]
timer()
lateResolve()
await slow
check('3800ms 定时器截止后迟到成功不覆盖超时', () => {
  assert.equal(page.message, contract.nearbyMessages.TIMEOUT)
  assert.equal(page.result, null)
  assert.equal(page.busy, false)
})
requestHandler = response
await page.search()
check('超时后人工重试', () => assert.equal(page.result.status, 'OK'))
component.beforeUnmount.call(page)
check('卸载取消和无残留定时器', () => assert.equal(timers.size, 0))
console.log(JSON.stringify({ mode: 'WeChat component VM, simulated network and timer', count: checks.length, checks }, null, 2))
