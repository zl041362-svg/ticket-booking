export const requestIdPattern = /^[A-Za-z0-9_-]{1,64}$/
export const codePattern = /^[A-Z0-9][A-Z0-9-]{0,31}$/
export const accountNamePattern = /^[A-Za-z0-9_]{4,24}$/

export function textLength(value) {
  return typeof value === 'string' ? [...value].length : 0
}

export function isRequestId(value) {
  return typeof value === 'string' && requestIdPattern.test(value)
}

export function isCode(value) {
  return typeof value === 'string' && codePattern.test(value)
}

export function isNonBlank(value, min = 1, max = Number.POSITIVE_INFINITY) {
  if (typeof value !== 'string') return false
  const length = textLength(value.trim())
  return length >= min && length <= max
}

export function isTextWithin(value, max) {
  return typeof value === 'string' && textLength(value.trim()) <= max
}

/** 接受数字或纯数字字符串，返回范围内的整数；不合法返回 null。 */
export function parseCount(value, min, max) {
  const text = typeof value === 'number' ? String(value) : String(value ?? '').trim()
  if (!/^\d{1,10}$/.test(text)) return null
  const number = Number(text)
  return Number.isSafeInteger(number) && number >= min && number <= max ? number : null
}

/** 元转整数分；只接受最多 9 位整数和 2 位小数，避免浮点误差。 */
export function parseYuanFen(value) {
  const text = String(value ?? '').trim()
  if (!/^\d{1,9}(?:\.\d{1,2})?$/.test(text)) return null
  const [whole, fraction = ''] = text.split('.')
  const fen = Number(whole) * 100 + Number(fraction.padEnd(2, '0'))
  return Number.isSafeInteger(fen) && fen <= 2_147_483_647 ? fen : null
}

export function fenToYuanInput(fen) {
  return Number.isSafeInteger(fen) && fen >= 0 ? (fen / 100).toFixed(2) : ''
}

/**
 * 把 datetime-local 的值（按北京时间理解）转成带 +08:00 偏移的 RFC 3339 字符串。
 * 无效或真实日期不存在时返回 null。
 */
export function beijingIsoFromLocal(value) {
  if (typeof value !== 'string') return null
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?$/.exec(value)
  if (!match) return null
  const [, year, month, day, hour, minute, second = '00'] = match
  if (Number(month) < 1 || Number(month) > 12 || Number(day) < 1 || Number(day) > 31
    || Number(hour) > 23 || Number(minute) > 59 || Number(second) > 59) return null
  const iso = `${year}-${month}-${day}T${hour}:${minute}:${second}+08:00`
  const parsed = Date.parse(iso)
  if (!Number.isFinite(parsed)) return null
  // Date.parse 会把 2031-02-30 之类归一化，用 UTC 日期回读确认原值存在。
  const check = new Date(parsed + 8 * 3_600_000)
  return check.getUTCFullYear() === Number(year) && check.getUTCMonth() + 1 === Number(month)
    && check.getUTCDate() === Number(day) ? iso : null
}

export function newRequestId(prefix = 'm21-web') {
  const random = globalThis.crypto?.randomUUID?.().replaceAll('-', '').slice(0, 12)
    ?? Math.random().toString(36).slice(2, 14)
  return `${prefix}-${random}`.slice(0, 64)
}
