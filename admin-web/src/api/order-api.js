const errorMessages = {
  400: '输入格式有误，请核对后重试。',
  401: '管理员账号或密码有误，或登录已失效。',
  403: '当前账号没有订单查询权限。',
  404: '未找到该订单，请核对订单号。',
}

class OrderRequestError extends Error {
  constructor(message, status) {
    super(message)
    this.status = status
  }
}

async function request(path, { method = 'GET', body, token } = {}) {
  const headers = { Accept: 'application/json, application/problem+json' }
  if (body) headers['Content-Type'] = 'application/json'
  if (token) headers.Authorization = `Bearer ${token}`
  const signal = AbortSignal.timeout(8000)

  let response
  try {
    response = await fetch(`/api/v1${path}`, {
      method, headers, body: body ? JSON.stringify(body) : undefined,
      cache: 'no-store', credentials: 'omit', signal,
    })
  } catch {
    throw new Error(signal.aborted ? '请求超时，请重试。' : '无法连接票务服务，请重试。')
  }

  if (response.status === 204) return null
  const data = await response.json().catch(() => null)
  if (!response.ok) {
    const message = response.status === 400 && typeof data?.detail === 'string' && data.detail.trim()
      ? data.detail
      : errorMessages[response.status] ?? `票务服务暂不可用（HTTP ${response.status}），请重试。`
    throw new OrderRequestError(message, response.status)
  }
  return data
}

export async function loginAdmin(username, password) {
  const result = await request('/admin/auth/login', { method: 'POST', body: { username, password } })
  if (result?.role !== 'ADMIN' || typeof result.username !== 'string' || !result.username.trim()
    || typeof result.token !== 'string' || !result.token.trim()
    || typeof result.expiresAt !== 'string' || !(Date.parse(result.expiresAt) > Date.now())) {
    throw new Error('登录响应无效，请重试。')
  }
  return result
}

export function logoutAdmin(token) {
  return request('/auth/logout', { method: 'POST', token })
}

const orderTextFields = [
  'status', 'orderNo', 'sessionCode', 'attractionName', 'ticketTypeName', 'refundRule',
]
const orderDateFields = ['startsAt', 'endsAt', 'salesCutoffAt', 'createdAt', 'payDeadlineAt']
const refundPolicyCodes = ['FULL_REFUND_BEFORE_START', 'NO_REFUND', 'LEGACY_UNSPECIFIED']
const useStateValues = ['NOT_PAID', 'USABLE', 'REFUND_FROZEN', 'REFUNDED', 'CLOSED']
const ticketStatuses = ['UNUSED', 'USED', 'VOID']

export async function fetchAdminOrder(orderNo, token) {
  const order = await request(`/admin/orders/${encodeURIComponent(orderNo)}`, { token })
  if (order?.orderNo !== orderNo
    || !orderTextFields.every((key) => typeof order[key] === 'string' && order[key].trim())
    || !orderDateFields.every((key) => typeof order[key] === 'string' && Number.isFinite(Date.parse(order[key])))
    || !Number.isSafeInteger(order.quantity) || order.quantity <= 0
    || ![order.unitPriceFen, order.totalPriceFen].every((value) => Number.isSafeInteger(value) && value >= 0)
    || order.quantity * order.unitPriceFen !== order.totalPriceFen
    || !isOptionalText(order.closeReason) || !isOptionalTime(order.closedAt)
    || !isOptionalRefundPolicy(order.refundPolicy)
    || !isOptionalUseState(order.useState)
    || !isOptionalTime(order.refundedAt)) {
    throw new Error('订单数据格式异常，请重试。')
  }
  return order
}

const isText = (value) => typeof value === 'string' && value.trim() !== ''
const isTime = (value) => typeof value === 'string' && Number.isFinite(Date.parse(value))
const isCount = (value) => Number.isSafeInteger(value) && value >= 0
const isOptionalText = (value) => value === undefined || value === null || typeof value === 'string'
const isOptionalTime = (value) => value === undefined || value === null
  || (typeof value === 'string' && (value.trim() === '' || Number.isFinite(Date.parse(value))))

/** 订单响应新增 refundPolicy：成交快照对象（也容忍只返回 code 的旧实现）。 */
function isOptionalRefundPolicy(value) {
  if (value === undefined || value === null) return true
  if (typeof value === 'string') return refundPolicyCodes.includes(value)
  return typeof value === 'object' && !Array.isArray(value)
    && refundPolicyCodes.includes(value.code)
    && typeof value.source === 'string' && value.source.trim() !== ''
    && (value.reason === undefined || value.reason === null || typeof value.reason === 'string')
}

function isOptionalUseState(value) {
  return value === undefined || value === null || useStateValues.includes(value)
}

function isValidPayment(payment) {
  return !!payment && typeof payment === 'object' && !Array.isArray(payment)
    && isText(payment.paymentNo)
    && payment.status === 'SUCCEEDED'
    && isCount(payment.amountFen)
    && isTime(payment.paidAt)
}

function isValidTicket(ticket) {
  return !!ticket && typeof ticket === 'object' && !Array.isArray(ticket)
    && isText(ticket.ticketCode)
    && ticketStatuses.includes(ticket.status)
    && isText(ticket.attractionName)
    && isTime(ticket.startsAt) && isTime(ticket.endsAt)
    && Date.parse(ticket.endsAt) > Date.parse(ticket.startsAt)
    && Number.isSafeInteger(ticket.ordinal) && ticket.ordinal >= 1 && ticket.ordinal <= 1000
}

/**
 * 校验出票信息。payment 既有 null（待支付）也有对象（已支付）两种合法形状，
 * 任何缺字段或类型不符都按数据格式异常处理，避免把 undefined 渲染成 0。
 */
export function isValidIssuance(value, orderNo) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false
  if (value.orderNo !== orderNo) return false
  if (!isCount(value.issuedTicketCount) || !Array.isArray(value.tickets)) return false
  if (value.tickets.length !== value.issuedTicketCount) return false

  const ordinals = new Set()
  for (const ticket of value.tickets) {
    if (!isValidTicket(ticket) || ordinals.has(ticket.ordinal)) return false
    ordinals.add(ticket.ordinal)
  }

  const { payment } = value
  if (payment === null) {
    return value.issuedTicketCount === 0
  }
  return isValidPayment(payment)
}

export async function fetchAdminIssuance(orderNo, token) {
  let issuance
  try {
    issuance = await request(`/admin/orders/${encodeURIComponent(orderNo)}/issuance`, { token })
  } catch (error) {
    if (error.status === 404) {
      throw new OrderRequestError('出票信息接口返回 404，可能尚未上线，请稍后重试。', 404)
    }
    throw error
  }
  if (!isValidIssuance(issuance, orderNo)) {
    throw new Error('出票数据格式异常，请稍后重试。')
  }
  return issuance
}
