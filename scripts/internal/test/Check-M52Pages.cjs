// Exercise the actual Options API handlers and URL builders. No IDE, server or database required.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')

function page(name, context) {
  const file = path.resolve(__dirname, '../../../weixing/src/', name === 'BookingPanel'
    ? 'components/BookingPanel.vue' : 'pages/' + name + '/' + name + '.vue')
  const script = fs.readFileSync(file, 'utf8').split('<script>')[1].split('</script>')[0]
    .replace(/^import [^}]*\} from .*$/gm, '').replace(/^import .*$/gm, '')
    .replace('export default', 'module.exports =')
  const module = {}
  vm.runInNewContext(script, { module, clearTimeout, NearbyPanel: {}, ...context }, { filename: file })
  const hooks = module.exports
  const state = Object.assign(hooks.data(), hooks.methods, hooks)
  for (const [key, getter] of Object.entries(hooks.computed)) {
    Object.defineProperty(state, key, { get: getter })
  }
  return state
}

async function main() {
  const origin = 'https://test.invalid'
  const requests = []
  const links = []
  global.uni = {
    getStorageSync: key => key === 'apiBase' ? origin + '/' : '',
    request: req => requests.push(req),
    navigateTo: target => links.push(target.url),
    redirectTo: target => links.push(target.url),
  }
  const api = await import('../../../weixing/src/api/attractions.js')
  const availability = await import('../../../weixing/src/services/availability.js')
  const booking = await import('../../../weixing/src/services/booking.js')
  const context = {
    ...api, ...booking, ...availability, ...await import('../../../weixing/src/services/contracts.js'),
    uni, StateCard: {}, TicketList: {}, LoginForm: {}, BookingPanel: {}, SESSION_CODE: 'AM',
    formatBeijing: booking.beijingDateTime,
  }
  const today = '2026-12-16'
  const date = '2026-12-17'
  const student = { code: 'STUDENT', name: '学生票', unitPriceFen: 5000, refundPolicyCode: 'NO_REFUND', refundRule: '不可退' }
  const adult = { ...student, code: 'ADULT', name: '普通票', unitPriceFen: 8000 }
  const morning = { sessionCode: 'AM', startsAt: '2026-12-17T01:00:00Z', status: 'AVAILABLE',
    available: 6, minPriceFen: 5000, ticketTypes: [adult, student] }
  const afternoon = { ...morning, startsAt: '2026-12-17T14:00:00+08:00', sessionCode: 'PM', available: 4,
    minPriceFen: 7000, ticketTypes: [{ ...student, unitPriceFen: 7000 }, { ...adult, unitPriceFen: 10000 }] }
  const day = { date, status: 'AVAILABLE', available: 10, minPriceFen: 5000, sessions: [morning, afternoon] }
  const coverUrl = '/api/v1/media/2/thumbnail'
  const site = { ...day, code: 'A', name: '青岚', region: '福建', coverUrl }
  const search = { today, date, items: [site] }
  const reply = data => ({ statusCode: 200, data })
  for (const tz of ['Asia/Shanghai', 'Pacific/Honolulu', 'Pacific/Kiritimati']) {
    process.env.TZ = tz
    assert.equal(booking.beijingDateTime('2026-12-16T16:00:00Z'), date + ' 00:00')
    assert.equal(availability.monthStep('2026-12', 1), '2027-01')
    assert.equal(availability.calendarDays({ days: [day] }, '2026-12')[0].sessions[0].time, '09:00')
    assert.equal(availability.boundaryDelay(Date.parse('2026-12-16T15:59:59Z'), [date + 'T00:00:00+08:00']), 1100)
  }
  assert.equal(availability.mediaUrl('C:/photos/image.jpg'), '')
  const home = page('attractions', context)
  home.keyword = ' 青岚 '
  home.today = today
  const stale = home.changeDate({detail:{value:date}})
  const ascending = home.changeSort({detail:{value:1}})
  const latest = home.toggleOpen()
  assert.equal(requests.length, 3)
  const url = new URL(requests[2].url)
  assert.equal(url.pathname, '/api/v1/attractions/availability')
  assert.deepEqual(Object.fromEntries(url.searchParams), {sort:'PRICE_ASC',availableOnly:'true',keyword:'青岚',date})
  requests[2].success(reply(search))
  await latest
  requests[1].success(reply({ ...search, items: [] }))
  requests[0].fail({})
  await Promise.all([stale, ascending])
  assert.equal(home.status, 'ready')
  assert.equal(home.attractions[0].price, '¥50 起')
  assert.equal(home.attractions[0].cover, origin + coverUrl)
  home.coverFailed('A', origin + coverUrl)
  assert.equal(home.attractions[0].cover, '')
  home.openDetail('A')
  assert.match(links.pop(), /code=A&date=2026-12-17$/)
  assert.equal(availability.offer({ ...day, minPriceFen:0, freeTicketName:'儿童票' }).price, '免费 · 儿童票')
  assert.equal(availability.offer({ status:'NO_SESSION', minPriceFen:null }).price, '无排期')
  console.log('PASS time zones, search URL, sort/filter, late responses, free ticket, cover fallback')

  const images = [2,1].map(id => ({ id, url:'/api/v1/media/' + id }))
  const detail = page('attraction', { ...context, fetchAttraction: async () => reply({
    ...site, images, sessions:[], description:'', notice:'', refundRule:'',
  }) })
  Object.assign(detail, { code:'A', today, date })
  const loading = detail.load()
  assert.equal(requests[3].url, origin + '/api/v1/attractions/A/calendar?month=2026-12')
  requests[3].success(reply({ today, days:[
    { date:today, status:'UNAVAILABLE', nextAvailableDate:date, sessions:[
      { ...morning, status:'SALES_PAUSED' }, { ...afternoon, status:'TEMPORARY_CLOSURE' },
    ] }, day,
  ] }))
  await loading
  assert.equal(detail.status, 'ready')
  assert.equal(detail.images[0].src, origin + images[0].url)
  detail.imageFailed(2, detail.images[0].src)
  assert.equal(detail.images[0].src, '')
  assert.equal(detail.selectedDay.available, 10)
  detail.pickDate('2026-12-15')
  assert.equal(detail.date, date)
  detail.pickDate(today)
  assert.equal(detail.selectedDay.price, '今日暂无可售场次')
  assert.equal(detail.selectedDay.sessions.map(s => s.stateText).join(), '暂停销售,临时闭园')
  detail.pickDate(detail.selectedDay.nextAvailableDate)
  assert.equal(detail.date, date)
  detail.openSession(detail.selectedDay.sessions[0])
  assert.match(links.pop(), /code=AM$/)
  const january = detail.shiftMonth(1)
  const february = detail.shiftMonth(1)
  const blankMonth = Array.from({length:28}, (_,i) => ({
    date:'2027-02-' + String(i+1).padStart(2,'0'), sessions:[], status:'NO_SESSION',
  }))
  requests[5].success(reply({today,days:blankMonth}))
  requests[4].fail({})
  await Promise.all([january, february])
  assert.equal(detail.calendarError, false)
  assert.equal(detail.days.length, 28)
  assert.equal(detail.selectedDay.price, '无排期')
  console.log('PASS gallery order, image fallback, day selection, mixed reasons, nearest date and empty month')

  const session = page('index', context)
  const options = session.loadSameDay({ ...morning, attractionCode:'A' })
  requests[6].success(reply({today, days:[day]}))
  await options
  assert.equal(session.scheduleState, 'ready')
  const panel = page('BookingPanel', { ...context,
    resolveBaseUrl: () => origin,
    fetchTicketTypes: async () => reply({sessionCode:'AM', ticketTypes:[adult, {...student, unitPriceFen:6000}]}),
  })
  Object.assign(panel, { sameDay:session.sameDay, available:6, sessionCode:'AM', sessionReady:true,
    ticketTypes:[student, adult], quantity:7, selectedCode:'STUDENT', recoveryLoaded:true,
    viewer:{origin, expiresAt:'2099-01-01T00:00:00Z'} })
  assert.equal(panel.canBook, false)
  assert.equal(panel.alternatives.length, 0)
  await panel.submitBooking()
  assert.equal(panel.pending, null)
  assert.equal(requests.length, 7)
  Object.assign(panel, {quantity:4, available:2})
  assert.equal(panel.alternatives.length, 1)
  assert.equal(panel.alternatives[0].ticket.unitPriceFen, 7000)
  panel.switchSession(panel.alternatives[0])
  assert.match(links.pop(), /code=PM&quantity=4&ticket=STUDENT$/)
  panel.sameDay[1].ticketTypes = [adult]
  assert.equal(panel.alternatives.length, 0)
  await panel.loadTicketTypes()
  assert.equal(panel.quantity, 4)
  assert.equal(panel.estimate, '¥240.00')
  panel.available = 6
  assert.equal(panel.canBook, true)
  panel.bookReason = 'SALES_CLOSED'
  assert.equal(panel.canBook, false)
  console.log('PASS 6+4 cannot book 7, same-ticket alternatives, quantity preservation and repricing')
}
main().catch(error => { console.error(error); process.exitCode = 1 })
