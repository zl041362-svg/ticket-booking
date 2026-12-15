import { beijingDateTime, beijingDateTimeFull, parseInstant } from '../utils/time.js'

export { beijingDateTime, beijingDateTimeFull, parseInstant }

function validPrice(value) {
  return Number.isSafeInteger(value) && value >= 0
}

export function validTicketTypes(data, sessionCode) {
  return data?.sessionCode === sessionCode && Array.isArray(data.ticketTypes) &&
    data.ticketTypes.every((ticket) => ticket && typeof ticket.code === 'string' &&
      typeof ticket.name === 'string' && validPrice(ticket.unitPriceFen) && typeof ticket.refundRule === 'string')
}

export function validOrder(order) {
  return order && [
    'orderNo', 'requestId', 'status', 'sessionCode', 'attractionName',
    'ticketTypeCode', 'ticketTypeName', 'startsAt', 'endsAt', 'salesCutoffAt',
    'createdAt', 'payDeadlineAt', 'refundRule',
  ].every((field) => typeof order[field] === 'string' && order[field].length > 0) &&
    Number.isSafeInteger(order.quantity) && order.quantity > 0 &&
    validPrice(order.unitPriceFen) && validPrice(order.totalPriceFen) &&
    order.unitPriceFen * order.quantity === order.totalPriceFen &&
    Number.isFinite(parseInstant(order.payDeadlineAt))
}

export function matchesRequest(order, pending) {
  return validOrder(order) && ['requestId', 'sessionCode', 'ticketTypeCode', 'quantity']
    .every((field) => order[field] === pending[field]) &&
    (pending.expectedUnitPriceFen == null || (pending.expectedUnitPriceFen === order.unitPriceFen &&
      pending.expectedPolicyCode === order.refundPolicy?.code))
}

export function orderStorageKeys(viewer) {
  const account = encodeURIComponent(viewer.origin + '|' + viewer.username)
  return {
    pending: 'ticket-booking:pending:' + account,
    latest: 'ticket-booking:latest:' + account,
  }
}

export function newRequestId() {
  // The server scopes this deduplication key to the authenticated account.
  const randomPart = () => Math.random().toString(36).slice(2)
  return 'mp-' + Date.now().toString(36) + '-' + randomPart() + randomPart()
}

export function money(fen) {
  return '¥' + (fen / 100).toFixed(2)
}
