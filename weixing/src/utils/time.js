// 后端返回的时间带微秒（例如 2026-12-05T18:08:47.551464+08:00），
// 部分 JS 引擎（iOS JavaScriptCore）只接受 3 位小数，统一截断后再解析。
const FRACTION = /(\.\d{3})\d+/

export function parseInstant(value) {
  if (typeof value !== 'string' || !value) return NaN
  const normalized = value.replace(FRACTION, '$1')
  const instant = Date.parse(normalized)
  if (Number.isFinite(instant)) return instant
  return Date.parse(value)
}

function beijing(value, length) {
  const instant = parseInstant(value)
  if (!Number.isFinite(instant)) return '—'
  return new Date(instant + 8 * 60 * 60 * 1000).toISOString().slice(0, length).replace('T', ' ')
}

export function beijingDateTime(value) {
  return beijing(value, 16)
}

export function beijingDateTimeFull(value) {
  return beijing(value, 19)
}
