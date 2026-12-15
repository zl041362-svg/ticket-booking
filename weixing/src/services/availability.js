import { resolveBaseUrl } from '../config/index.js'
import { beijingDateTime } from '../utils/time.js'

const labels = {
  AVAILABLE: '可预订', NO_SESSION: '无排期', NO_TICKET_TYPE: '暂无可售票种',
  SOLD_OUT: '已售罄', SALES_CLOSED: '已停售', SALES_PAUSED: '暂停销售',
  TEMPORARY_CLOSURE: '临时闭园', UNAVAILABLE: '今日暂无可售场次',
}

export function mediaUrl(path) {
  return typeof path === 'string' && path.startsWith('/api/v1/media/') ? resolveBaseUrl() + path : ''
}

export function beijingToday() {
  return new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 10)
}

export function monthStep(month, step) {
  const [year, number] = month.split('-').map(Number)
  return new Date(Date.UTC(year, number - 1 + step, 1)).toISOString().slice(0, 7)
}

export function validDate(value) {
  return /^\d{4}-\d{2}-\d{2}$/.test(value) && Number.isFinite(Date.parse(value + 'T00:00:00Z')) &&
    new Date(value + 'T00:00:00Z').toISOString().slice(0, 10) === value
}

export function offer(row) {
  const open = row.status === 'AVAILABLE' && Number.isInteger(row.available) && row.available > 0 &&
    Number.isSafeInteger(row.minPriceFen) && row.minPriceFen >= 0
  const stateText = row.status === 'AVAILABLE' && !open ? '暂不可订' : labels[row.status] || '暂不可订'
  const brief = { NO_TICKET_TYPE: '无票种', TEMPORARY_CLOSURE: '闭园', SALES_PAUSED: '暂停', UNAVAILABLE: '不可订' }
  const compact = !open ? brief[row.status] || stateText : row.minPriceFen === 0 ? '免费' : '¥' + row.minPriceFen / 100
  const price = !open ? stateText : row.minPriceFen === 0
    ? '免费' + (row.freeTicketName ? ' · ' + row.freeTicketName : '') : compact + ' 起'
  return { ...row, open, stateText, compact, price }
}

// 设备的时区、时钟可能不同。刷新边界按服务端响应时间计算。
export function boundaryDelay(serverTime, boundaries) {
  const now = Number.isFinite(serverTime) ? serverTime : Date.now()
  const future = boundaries.map(value => Date.parse(value)).filter(time => time > now)
  if (!future.length) return 0
  const delay = Math.min(...future) - now + 100
  return delay < 2147483647 ? delay : 0
}

export function calendarDays(data, month) {
  if (!Array.isArray(data?.days)) throw new Error('invalid calendar')
  return data.days.map(day => {
    if (!validDate(day.date) || day.date.slice(0, 7) !== month || !Array.isArray(day.sessions)) {
      throw new Error('invalid day')
    }
    return {
      ...offer(day), number: Number(day.date.slice(-2)),
      sessions: day.sessions.map(session => ({
        ...offer(session), time: beijingDateTime(session.startsAt).slice(11),
      })),
    }
  })
}
