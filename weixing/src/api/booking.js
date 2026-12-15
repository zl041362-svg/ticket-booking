import { sessionPath } from '../../../shared/session-contract.mjs'
import { request } from './request.js'

const orders = '/api/v1/orders'

export function fetchOrders(token, group, cursor) {
  const query = '?statusGroup=' + encodeURIComponent(group) + (cursor ? '&cursor=' + encodeURIComponent(cursor) : '')
  return request(orders + query, { token })
}

export function register(credentials) {
  return request('/api/v1/auth/register', { method: 'POST', data: credentials })
}

export function login(credentials) {
  return request('/api/v1/auth/login', { method: 'POST', data: credentials })
}

export function logout(token) {
  return request('/api/v1/auth/logout', { method: 'POST', token })
}

export function fetchTicketTypes(code) {
  return request(sessionPath(code) + '/ticket-types')
}

export function placeOrder(data, token) {
  return request(orders, { method: 'POST', data, token })
}

export function fetchOrder(orderNo, token) {
  return request(orders + '/' + encodeURIComponent(orderNo), { token })
}

export function fetchOrderByRequest(requestId, token) {
  return request(orders + '/by-request/' + encodeURIComponent(requestId), { token })
}

// M1.2 模拟支付：同一 requestId + 同金额 + 同订单重放返回此前结果。
export function payOrder(orderNo, body, token) {
  return request(orders + '/' + encodeURIComponent(orderNo) + '/mock-payment', {
    method: 'POST',
    data: body,
    token,
    timeout: 10000,
  })
}

// M1.2 出票结果（电子票列表）。
export function fetchIssuance(orderNo, token) {
  return request(orders + '/' + encodeURIComponent(orderNo) + '/issuance', { token })
}

// M1.3 主动取消：返回完整 TicketOrder（status=CLOSED）。同一 requestId 重试是安全的。
export function cancelOrder(orderNo, requestId, token) {
  return request(orders + '/' + encodeURIComponent(orderNo) + '/cancel', {
    method: 'POST',
    data: { requestId },
    token,
    timeout: 10000,
  })
}

// M2.2 整单退票申请：同 requestId + 同订单 + 规范化后同 reason 重放返回同一申请。
export function applyRefund(orderNo, body, token) {
  return request(orders + '/' + encodeURIComponent(orderNo) + '/refund-applications', {
    method: 'POST',
    data: body,
    token,
    timeout: 10000,
  })
}

// M2.2 退票进度与历史（无申请时 latest=null、history=[]）。
export function fetchRefund(orderNo, token) {
  return request(orders + '/' + encodeURIComponent(orderNo) + '/refund', { token })
}

// M2.2 按原请求标识找回申请，用于“提交超时、响应丢失”后先查结果。
export function fetchRefundByRequest(requestId, token) {
  return request('/api/v1/refund-applications/by-request/' + encodeURIComponent(requestId), { token })
}
