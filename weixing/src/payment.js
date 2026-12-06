import { newRequestId } from './booking.js'

// 支付幂等键与金额必须持久化：重进页面后仍用同一 requestId + 原金额重试，
// 服务端据此判重放（200）或冲突（REQUEST_CONFLICT）。
const STORAGE_PREFIX = 'ticket-booking:payment:'

function accountScope(viewer) {
  return encodeURIComponent(viewer.origin + '|' + viewer.username)
}

export function paymentStorageKey(viewer, orderNo) {
  return STORAGE_PREFIX + accountScope(viewer) + ':' + encodeURIComponent(orderNo)
}

export function loadPaymentAttempt(viewer, orderNo) {
  let raw
  try {
    raw = uni.getStorageSync(paymentStorageKey(viewer, orderNo))
  } catch (e) {
    return null
  }
  if (!raw || typeof raw !== 'object') return null
  if (typeof raw.requestId !== 'string' || !raw.requestId) return null
  if (!Number.isSafeInteger(raw.amountFen) || raw.amountFen < 0) return null
  return {
    requestId: raw.requestId,
    amountFen: raw.amountFen,
    createdAt: typeof raw.createdAt === 'string' ? raw.createdAt : '',
  }
}

export function savePaymentAttempt(viewer, orderNo, attempt) {
  try {
    uni.setStorageSync(paymentStorageKey(viewer, orderNo), attempt)
    return true
  } catch (e) {
    return false
  }
}

export function clearPaymentAttempt(viewer, orderNo) {
  try {
    uni.removeStorageSync(paymentStorageKey(viewer, orderNo))
  } catch (e) {
    // 忽略：清不掉时下一次会命中服务端的重放判断。
  }
}

export function newPaymentRequestId() {
  return 'pay-' + newRequestId()
}

// M1.3：取消订单的幂等键。持久化后，超时重试与重进页面都复用同一 requestId。
const CANCEL_PREFIX = 'ticket-booking:cancel:'

export function cancelStorageKey(viewer, orderNo) {
  return CANCEL_PREFIX + accountScope(viewer) + ':' + encodeURIComponent(orderNo)
}

export function loadCancelRequest(viewer, orderNo) {
  let raw
  try {
    raw = uni.getStorageSync(cancelStorageKey(viewer, orderNo))
  } catch (e) {
    return ''
  }
  if (raw && typeof raw === 'object' && typeof raw.requestId === 'string') return raw.requestId
  return ''
}

export function saveCancelRequest(viewer, orderNo, requestId) {
  try {
    uni.setStorageSync(cancelStorageKey(viewer, orderNo), { requestId, createdAt: new Date().toISOString() })
    return true
  } catch (e) {
    return false
  }
}

export function newCancelRequestId() {
  return 'cancel-' + newRequestId()
}

// M2.2：退票申请的幂等键。与支付、取消各为独立命名空间；
// 同一键同时保存提交时的 reason，重试必须原样复用（服务端按规范化后的内容判冲突）。
const REFUND_PREFIX = 'ticket-booking:refund:'

export function refundStorageKey(viewer, orderNo) {
  return REFUND_PREFIX + accountScope(viewer) + ':' + encodeURIComponent(orderNo)
}

export function loadRefundAttempt(viewer, orderNo) {
  let raw
  try {
    raw = uni.getStorageSync(refundStorageKey(viewer, orderNo))
  } catch (e) {
    return null
  }
  if (!raw || typeof raw !== 'object') return null
  if (typeof raw.requestId !== 'string' || !raw.requestId) return null
  if (raw.reason !== undefined && raw.reason !== null && typeof raw.reason !== 'string') return null
  return {
    requestId: raw.requestId,
    reason: typeof raw.reason === 'string' ? raw.reason : '',
    createdAt: typeof raw.createdAt === 'string' ? raw.createdAt : '',
  }
}

export function saveRefundAttempt(viewer, orderNo, attempt) {
  try {
    uni.setStorageSync(refundStorageKey(viewer, orderNo), {
      requestId: attempt.requestId,
      reason: attempt.reason || '',
      createdAt: new Date().toISOString(),
    })
    return true
  } catch (e) {
    return false
  }
}

export function forgetRefundAttempt(viewer, orderNo) {
  try {
    uni.removeStorageSync(refundStorageKey(viewer, orderNo))
  } catch (e) {
    // 忽略：清不掉时下一次会用新标识重新申请，服务端仍按订单状态兜底。
  }
}

export function newRefundRequestId() {
  return 'refund-' + newRequestId()
}
