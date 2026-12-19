import { isTicketCode, normalizeTicketCode } from '../utils/ticket-code.js'

/**
 * 核销员接口。与管理员会话完全独立；401 不在此处清会话，由页面统一处理，
 * 避免 checker-api 与 checker-session 形成循环依赖。
 */

const fallbackMessages = {
  400: '输入内容不符合要求，请核对后重试。',
  401: '核销员登录已失效，请重新登录。',
  403: '当前账号无权执行该操作。',
  404: '未找到电子票或核销记录。',
  405: '该接口尚未上线。',
  409: '当前状态不允许该操作，请重新预览。',
  500: '票务服务内部错误，请重试。',
  501: '该接口尚未上线。',
  503: '服务暂时不可用，请稍后重试。',
}

const codeMessages = {
  REFUND_FROZEN: '退票办理中，暂不可核销。',
  TICKET_VOIDED: '电子票已作废。',
  TICKET_ALREADY_USED: '电子票已核销。',
  ORDER_NOT_PAID: '订单或电子票当前不可核销。',
  SESSION_NOT_STARTED: '尚未到入园时段。',
  SESSION_ENDED: '入园时段已结束。',
  REQUEST_CONFLICT: '该请求标识已用于另一张票。',
  ATTRACTION_NOT_AUTHORIZED: '未获该景点授权。',
  FORBIDDEN: '当前角色无权核销。',
}

export class CheckerRequestError extends Error {
  constructor(message, { status = 0, code = '', detail = '' } = {}) {
    super(message)
    this.name = 'CheckerRequestError'
    this.status = status
    this.code = code
    this.detail = detail
  }
}

const isRecord = (value) => !!value && typeof value === 'object' && !Array.isArray(value)
const isText = (value) => typeof value === 'string' && value.trim() !== ''
const isCount = (value) => Number.isSafeInteger(value) && value >= 0
const isTime = (value) => typeof value === 'string' && Number.isFinite(Date.parse(value))
const isOptionalText = (value) => value === undefined || value === null || typeof value === 'string'

function fail(message) {
  throw new CheckerRequestError(message)
}

function buildError(status, data) {
  const detail = typeof data?.detail === 'string' && data.detail.trim() ? data.detail.trim() : ''
  const code = typeof data?.code === 'string' && data.code.trim() ? data.code.trim() : ''
  const message = detail || codeMessages[code] || fallbackMessages[status]
    || `票务服务暂不可用（HTTP ${status}），请重试。`
  return new CheckerRequestError(message, { status, code, detail })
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
    throw new CheckerRequestError(signal.aborted
      ? '请求超时（8 秒），结果待确认。'
      : '无法连接票务服务，请确认后端已启动。')
  }

  if (response.status === 204) return { data: null, status: response.status }
  const data = await response.json().catch(() => null)
  if (!response.ok) throw buildError(response.status, data)
  return { data, status: response.status }
}

function isValidPreview(data, ticketCode) {
  return isRecord(data)
    && data.ticketCode === ticketCode
    && isText(data.orderNo)
    && isText(data.attractionCode)
    && isText(data.attractionName)
    && isTime(data.startsAt) && isTime(data.endsAt)
    && Date.parse(data.endsAt) > Date.parse(data.startsAt)
    && ['UNUSED', 'USED', 'VOID'].includes(data.ticketStatus)
    && typeof data.canConfirm === 'boolean'
    && isOptionalText(data.code)
    && isOptionalText(data.detail)
    && ((data.ordinal == null && data.ticketCount == null)
      || (isCount(data.ordinal) && data.ordinal >= 1 && isCount(data.ticketCount) && data.ticketCount >= data.ordinal))
    && (data.canConfirm ? data.code === null || data.code === undefined : isText(data.code))
}

function isValidReceipt(data, { ticketCode = '', requestId }) {
  return isRecord(data)
    && /^RD-[0-9A-F]{32}$/.test(String(data.redemptionNo ?? ''))
    && data.requestId === requestId
    && (!ticketCode || data.ticketCode === ticketCode)
    && isText(data.ticketCode)
    && isText(data.orderNo)
    && isText(data.attractionCode)
    && isText(data.checkerUsername)
    && isTime(data.redeemedAt)
    && isCount(data.usedCount) && data.usedCount >= 1
    && isCount(data.ticketCount) && data.ticketCount >= 1
    && data.usedCount <= data.ticketCount
    && typeof data.replayed === 'boolean'
}

export async function checkerLogin(username, password) {
  const { data } = await request('/checker/auth/login', {
    method: 'POST', body: { username, password },
  })
  if (!isRecord(data) || data.role !== 'CHECKER' || !isText(data.username)
    || !isText(data.token) || !isTime(data.expiresAt) || !(Date.parse(data.expiresAt) > Date.now())) {
    fail('核销员登录响应无效，请重试。')
  }
  const grants = Array.isArray(data.authorizedAttractionCodes)
    ? data.authorizedAttractionCodes.filter((code) => typeof code === 'string')
    : []
  return { ...data, authorizedAttractionCodes: grants }
}

export function checkerLogout(token) {
  return request('/auth/logout', { method: 'POST', token })
}

export async function previewRedemption(rawCode, token) {
  const ticketCode = normalizeTicketCode(rawCode)
  if (!isTicketCode(ticketCode)) {
    throw new CheckerRequestError('票码格式无效：应为 ET- 加 32 位十六进制。', { status: 400, code: 'INVALID_INPUT' })
  }
  const { data } = await request('/checker/redemptions/preview', {
    method: 'POST', token, body: { ticketCode },
  })
  if (!isValidPreview(data, ticketCode)) fail('核销预览数据格式异常，请重试。')
  return data
}

export async function confirmRedemption(rawCode, requestId, token) {
  const ticketCode = normalizeTicketCode(rawCode)
  if (!isTicketCode(ticketCode)) {
    throw new CheckerRequestError('票码格式无效：应为 ET- 加 32 位十六进制。', { status: 400, code: 'INVALID_INPUT' })
  }
  const { data } = await request('/checker/redemptions/confirm', {
    method: 'POST', token, body: { ticketCode, requestId },
  })
  if (!isValidReceipt(data, { ticketCode, requestId })) fail('核销结果格式异常，请按原请求标识查询。')
  return data
}

export async function fetchRedemptionByRequest(requestId, token) {
  const { data } = await request(`/checker/redemptions/by-request/${encodeURIComponent(requestId)}`, { token })
  if (!isValidReceipt(data, { requestId })) fail('核销结果格式异常，请重试。')
  return data
}
