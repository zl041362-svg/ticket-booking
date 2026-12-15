// M1.2 接口数据校验：字段以本轮契约为准，缺项/错项一律当作“数据异常”处理。
// 注意：所有金额都是整数分，时间都是带 +08:00 偏移的 ISO 字符串。

import { parseInstant } from '../utils/time.js'

export function isPlainObject(value) {
  return !!value && typeof value === 'object' && !Array.isArray(value)
}

function isText(value) {
  return typeof value === 'string' && value.length > 0
}

// M2.1 新增字段（如 openingHours）允许缺省或空串：旧后端不返回时不能把页面判成数据异常。
function isOptionalText(value) {
  return value === undefined || value === null || typeof value === 'string'
}

function isDateText(value) {
  return typeof value === 'string' && Number.isFinite(parseInstant(value))
}

function isNullableObject(value) {
  return value === undefined || value === null || isPlainObject(value)
}

function validQuota(quota) {
  return isPlainObject(quota) &&
    ['capacity', 'available', 'reserved', 'sold']
      .every((key) => Number.isSafeInteger(quota[key]) && quota[key] >= 0) &&
    quota.capacity - quota.reserved - quota.sold === quota.available
}

export function validSession(session) {
  return isPlainObject(session) && isText(session.sessionCode) &&
    isDateText(session.startsAt) && isDateText(session.endsAt) && isDateText(session.salesCutoffAt) &&
    validQuota(session.quota)
}

export function validAttractionSummary(item) {
  return isPlainObject(item) && isText(item.code) && isText(item.name) &&
    typeof item.region === 'string' && typeof item.description === 'string'
}

export function validAttractionList(data) {
  return Array.isArray(data) && data.every(validAttractionSummary)
}

export function validAttractionDetail(data, code) {
  return validAttractionSummary(data) && data.code === code &&
    isOptionalText(data.openingHours) &&
    typeof data.notice === 'string' && typeof data.refundRule === 'string' &&
    Array.isArray(data.sessions) && data.sessions.every(validSession)
}

// payment: null | {paymentNo, status:"SUCCEEDED", amountFen, paidAt}
// tickets: [{ticketCode, status:"UNUSED", attractionName, startsAt, endsAt, ordinal}]
export function validIssuance(data, orderNo) {
  if (!isPlainObject(data)) return false
  if (!isText(data.orderNo)) return false
  if (orderNo && data.orderNo.toUpperCase() !== String(orderNo).toUpperCase()) return false
  if (!Number.isSafeInteger(data.issuedTicketCount) || data.issuedTicketCount < 0) return false
  if (!Array.isArray(data.tickets)) return false

  if (data.payment !== null && data.payment !== undefined) {
    const payment = data.payment
    if (!isPlainObject(payment) || !isText(payment.paymentNo) || payment.status !== 'SUCCEEDED' ||
        !Number.isSafeInteger(payment.amountFen) || payment.amountFen < 0 ||
        !isDateText(payment.paidAt)) {
      return false
    }
  }

  return data.tickets.every((ticket) => isPlainObject(ticket) &&
    isText(ticket.ticketCode) && isText(ticket.status) && isText(ticket.attractionName) &&
    isDateText(ticket.startsAt) && isDateText(ticket.endsAt) &&
    Number.isSafeInteger(ticket.ordinal) && ticket.ordinal > 0)
}

// M2.2：订单状态之外的派生可用状态（不落库），用于冻结/退款展示与票码门禁。
const USE_STATES = ['NOT_PAID', 'USABLE', 'REFUND_FROZEN', 'REFUNDED', 'CLOSED']

export function orderUseState(order) {
  if (!order) return ''
  if (typeof order.useState === 'string' && USE_STATES.includes(order.useState)) return order.useState
  // 兼容未返回 useState 的旧后端：按订单状态推导，未知一律留空（调用方失败关闭）。
  switch (order.status) {
    case 'PENDING_PAYMENT': return 'NOT_PAID'
    case 'PAID': return 'USABLE'
    case 'REFUND_REVIEWING':
    case 'REFUNDING': return 'REFUND_FROZEN'
    case 'REFUNDED': return 'REFUNDED'
    case 'CLOSED': return 'CLOSED'
    default: return ''
  }
}

export function useStateText(state) {
  switch (state) {
    case 'NOT_PAID': return '待支付'
    case 'USABLE': return '可使用'
    case 'REFUND_FROZEN': return '退票办理中'
    case 'REFUNDED': return '已退款'
    case 'CLOSED': return '已关闭'
    default: return state || '状态待确认'
  }
}

export function ticketStatusText(status) {
  switch (status) {
    case 'UNUSED': return '待使用'
    case 'USED': return '已核销'
    case 'VOID': return '已作废'
    case 'REFUNDED': return '已退款'
    default: return status || '未知状态'
  }
}

export function refundStatusText(status) {
  switch (status) {
    case 'PENDING_REVIEW': return '审核中'
    case 'APPROVED': return '已批准，待退款'
    case 'SUCCEEDED': return '退款成功'
    case 'FAILED': return '退款失败'
    case 'REJECTED': return '已驳回'
    default: return status || '未知状态'
  }
}

// refundPolicy 在契约里是 {code, source, reason}；同时容忍纯字符串，便于迁移期。
export function refundPolicyCode(order) {
  if (!order) return ''
  const policy = order.refundPolicy
  if (typeof policy === 'string') return policy
  if (policy && typeof policy.code === 'string') return policy.code
  return ''
}

function validRefundSummary(data) {
  return isPlainObject(data) && isText(data.refundNo) && isText(data.status) &&
    Number.isSafeInteger(data.attemptNo) && data.attemptNo > 0 && isDateText(data.appliedAt) &&
    isNullableObject(data.review) && isNullableObject(data.processing) && isNullableObject(data.refund)
}

function validRefundHistoryItem(data) {
  return isPlainObject(data) && isText(data.refundNo) && isText(data.status) &&
    Number.isSafeInteger(data.attemptNo) && data.attemptNo > 0 &&
    (data.applyReason == null || typeof data.applyReason === 'string')
}

// POST /orders/{no}/refund-applications 与 GET /refund-applications/by-request/{id} 的响应。
export function validRefundApplication(data, orderNo) {
  if (!isPlainObject(data)) return false
  if (!isText(data.refundNo) || !isText(data.orderNo) || !isText(data.orderStatus) || !isText(data.status)) return false
  if (orderNo && data.orderNo.toUpperCase() !== String(orderNo).toUpperCase()) return false
  if (!Number.isSafeInteger(data.attemptNo) || data.attemptNo < 1) return false
  if (!isDateText(data.appliedAt)) return false
  if (data.applyReason !== undefined && data.applyReason !== null && typeof data.applyReason !== 'string') return false
  if (!isNullableObject(data.review) || !isNullableObject(data.processing) || !isNullableObject(data.refund)) return false
  if (data.replayed !== undefined && typeof data.replayed !== 'boolean') return false
  return true
}

// GET /orders/{no}/refund 的响应：latest 可为 null，history 可为空数组。
export function validRefundProgress(data, orderNo) {
  if (!isPlainObject(data)) return false
  if (!isText(data.orderNo) || !isText(data.orderStatus)) return false
  if (orderNo && data.orderNo.toUpperCase() !== String(orderNo).toUpperCase()) return false
  if (data.useState !== undefined && data.useState !== null && typeof data.useState !== 'string') return false
  if (data.refundedAt !== undefined && data.refundedAt !== null && !isDateText(data.refundedAt)) return false
  if (data.latest !== undefined && data.latest !== null && !validRefundSummary(data.latest)) return false
  if (!Array.isArray(data.history) || !data.history.every(validRefundHistoryItem)) return false
  return true
}
