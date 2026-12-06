export const TICKET_CODE_PATTERN = /^ET-[0-9A-F]{32}$/

/** 票码去首尾空白（含内部空白）并转大写；QR 文本可能带换行。 */
export function normalizeTicketCode(raw) {
  return String(raw ?? '').replace(/\s+/g, '').toUpperCase()
}

export function isTicketCode(value) {
  return typeof value === 'string' && TICKET_CODE_PATTERN.test(value)
}
