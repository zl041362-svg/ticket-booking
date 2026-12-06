const dateTimeFormat = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium', hourCycle: 'h23',
})
const currencyFormat = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' })

export function formatDateTime(value) {
  const parsed = Date.parse(value)
  return Number.isFinite(parsed) ? dateTimeFormat.format(parsed) : '—'
}

export function formatMoney(fen) {
  return Number.isSafeInteger(fen) && fen >= 0 ? currencyFormat.format(fen / 100) : '—'
}

export function formatSigned(number) {
  if (!Number.isSafeInteger(number)) return '—'
  return number > 0 ? `+${number}` : String(number)
}

export function formatJson(value) {
  if (value === null || value === undefined) return '—'
  try {
    return JSON.stringify(value, null, 2)
  } catch {
    return '—'
  }
}
