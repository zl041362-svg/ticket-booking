import { isValidSession } from '../../../shared/session-contract.mjs'
import { expireAdminSession } from '../services/admin-session.js'

const fallbackMessages = {
  400: '输入内容不符合要求，请核对后重试。',
  401: '登录已失效，请重新登录。',
  403: '当前账号无权执行此操作。',
  404: '目标不存在，请核对后重试。',
  405: '该接口尚未上线。',
  409: '操作与当前数据状态冲突，请核对后重试。',
  500: '票务服务内部错误，请稍后重试。',
  501: '该接口尚未上线。',
  503: '服务时间与场次数据不同步，请稍后重试。',
}

const codeMessages = {
  QUOTA_BELOW_COMMITTED: '新上限低于当前预留与已售之和，请刷新票额后调整。',
  QUOTA_UNCHANGED: '票额上限没有变化，无需调整。',
  SESSION_CODE_TAKEN: '场次编号已被使用，请更换编号。',
  TICKET_TYPE_CODE_TAKEN: '该场次已存在此票种编号，请更换编号或改为修改该票种。',
  ACCOUNT_NOT_CHECKER: '该账号不是核销员，不能设置景点授权。',
  USERNAME_TAKEN: '用户名已被使用，请更换用户名。',
  REQUEST_CONFLICT: '请求标识已用于其他内容，请更换请求标识后重试。',
  ATTRACTION_CODE_TAKEN: '编号已存在，请更换景点编号。',
  ATTRACTION_NOT_AUTHORIZED: '未获该景点授权。',
  CLOCK_OUT_OF_SYNC: '服务时间与场次数据不同步，请稍后重试。',
  ORDER_NOT_PAID: '订单当前状态不可申请退票。',
  ORDER_NOT_PAYABLE: '订单当前状态不允许该操作。',
  SESSION_STARTED: '场次已开始，不能申请整单退票。',
  TICKET_ALREADY_USED: '订单中有已核销票，不能整单退票。',
  REFUND_POLICY_MISSING: '该订单成交时没有可识别的结构化退票策略，需人工处理。',
  REFUND_POLICY_DENIED: '该订单按成交退票规则不可退。',
  REFUND_ALREADY_PENDING: '该订单已有正在审核的退票申请。',
  REFUND_IN_PROGRESS: '该订单退款正在办理，不能重复申请。',
  REFUND_ALREADY_SETTLED: '该订单已退款完成。',
  REFUND_REQUEST_NOT_PENDING: '该退票申请已处理完毕，请刷新查看最新状态。',
  REFUND_FROZEN: '整单退款办理中，票码已冻结。',
  TICKET_VOIDED: '票码已作废。',
  REPORT_DAY_OPEN: '该日期尚未结束，收盘确认要等北京时间次日 00:00 之后。',
  REPORT_WRITERS_PENDING: '仍有相关业务写入尚未提交，请刷新后重试。',
}

/** 这两个码的文案由页面验收明确约定，优先于服务端 detail。 */
const preferredCodeMessages = {
  ATTRACTION_CODE_TAKEN: '编号已存在，请更换景点编号。',
  REQUEST_CONFLICT: '请求标识已用于其他内容，请更换请求标识后重试。',
}

const fieldNames = ['name', 'region', 'description', 'openingHours', 'notice', 'refundRule']
const quotaFields = ['capacity', 'available', 'reserved', 'sold']

export class AdminRequestError extends Error {
  constructor(message, { status = 0, code = '', detail = '', notImplemented = false } = {}) {
    super(message)
    this.name = 'AdminRequestError'
    this.status = status
    this.code = code
    this.detail = detail
    this.notImplemented = notImplemented
  }
}

const isRecord = (value) => !!value && typeof value === 'object' && !Array.isArray(value)
const isText = (value) => typeof value === 'string' && value.trim() !== ''
const isTextValue = (value) => typeof value === 'string'
const isCount = (value) => Number.isSafeInteger(value) && value >= 0
const isTime = (value) => typeof value === 'string' && Number.isFinite(Date.parse(value))
const isStringList = (value) => Array.isArray(value) && value.every((item) => isText(item))

function isQuota(value) {
  return isRecord(value)
    && quotaFields.every((key) => isCount(value[key]))
    && value.capacity === value.available + value.reserved + value.sold
}

function fail(message) {
  throw new AdminRequestError(message)
}

function buildError(status, data) {
  const detail = typeof data?.detail === 'string' && data.detail.trim() ? data.detail.trim() : ''
  const code = typeof data?.code === 'string' && data.code.trim() ? data.code.trim() : ''
  const notImplemented = status === 501 || (status === 404 && !code)
  if (status === 401) expireAdminSession('登录已失效，请重新登录。')

  let message
  if (status === 404 && !code) {
    message = '该接口尚未上线（HTTP 404），当前页面暂不可用。'
  } else if (status === 401) {
    message = '登录已失效，请重新登录。'
  } else {
    message = preferredCodeMessages[code] || detail || codeMessages[code] || fallbackMessages[status]
      || `票务服务暂不可用（HTTP ${status}），请重试。`
  }
  const error = new AdminRequestError(message, { status, code, detail, notImplemented })
  if (data?.latestPreview) error.latestPreview = data.latestPreview
  return error
}

async function request(path, { method = 'GET', body, token, query, image = false, multipart = false } = {}) {
  const headers = { Accept: image ? 'image/*, application/problem+json' : 'application/json, application/problem+json' }
  if (body && !multipart) headers['Content-Type'] = 'application/json'
  if (token) headers.Authorization = `Bearer ${token}`

  const search = new URLSearchParams()
  if (query) {
    for (const [key, value] of Object.entries(query)) {
      if (value !== undefined && value !== null && value !== '') search.set(key, String(value))
    }
  }
  const queryString = search.toString()
  const suffix = queryString ? `?${queryString}` : ''
  const signal = AbortSignal.timeout(8000)

  let response
  try {
    response = await fetch(`/api/v1${path}${suffix}`, {
      method, headers, body: multipart ? body : JSON.stringify(body),
      cache: 'no-store', credentials: 'omit', signal,
    })
  } catch {
    throw new AdminRequestError(signal.aborted
      ? '请求超时（8 秒），请检查网络后重试。'
      : '无法连接票务服务，请确认后端已启动。')
  }

  if (response.status === 204) return null
  if (image && response.ok) return response.blob()
  const data = await response.json().catch(() => null)
  if (!response.ok) throw buildError(response.status, data)
  return data
}

export function sessionBatch(token, path, body) {
  return request('/admin/session-batches' + path, { token, body, method: body ? 'POST' : 'GET' })
}

export function closureRequest(token, path = '', options = {}) {
  return request('/admin/closures' + path, { ...options, token })
}

function galleryPath(code) {
  return `/admin/attractions/${encodeURIComponent(code)}`
}

function validateGallery(data) {
  if (!isRecord(data) || !isCount(data.version) || !Array.isArray(data.images)
    || !data.images.every(item => isRecord(item) && isText(item.id) && isText(item.alt)
      && ['DRAFT', 'PUBLISHED', 'WITHDRAWN'].includes(item.status)
      && ['DEMO', 'PUBLIC'].includes(item.usage))
    || new Set(data.images.map(item => item.id)).size !== data.images.length
    || (data.coverId != null && !data.images.some(item => item.id === data.coverId && item.status === 'PUBLISHED'))) {
    throw new AdminRequestError('相册数据不完整，请刷新后重试。')
  }
  return data
}

export function fetchReferencePoint(code, token) {
  return request(`/admin/attractions/${encodeURIComponent(code)}/reference-point`, { token })
}

export function updateReferencePoint(code, body, token) {
  return request(`/admin/attractions/${encodeURIComponent(code)}/reference-point`, { method: 'PUT', body, token })
}

export async function fetchGallery(code, token) {
  return validateGallery(await request(`${galleryPath(code)}/gallery`, { token }))
}

export function uploadGalleryImage(code, body, token) {
  return request(`${galleryPath(code)}/images`, { method: 'POST', body, token, multipart: true })
}

export async function updateGallery(code, body, token) {
  return validateGallery(await request(`${galleryPath(code)}/gallery`, { method: 'PUT', body, token }))
}

export function fetchGalleryThumbnail(id, token) {
  return request(`/media/${encodeURIComponent(id)}`, { token, query: { size: 'thumb' }, image: true })
}

export async function fetchAttractions() {
  const data = await request('/attractions')
  if (!Array.isArray(data) || data.some((item) => !isRecord(item) || !isText(item.code)
    || !isTextValue(item.name))) {
    fail('景点列表格式异常，请稍后重试。')
  }
  return data
}

export async function fetchAttraction(code) {
  const data = await request(`/attractions/${encodeURIComponent(code)}`)
  if (!isRecord(data) || data.code !== code) fail('景点数据格式异常，请稍后重试。')
  return data
}

function attractionEnvelope(data, code) {
  const attraction = isRecord(data?.attraction) ? data.attraction : data
  if (!isRecord(attraction) || attraction.code !== code
    || !fieldNames.every((key) => isTextValue(attraction[key]))) {
    fail('景点数据格式异常，请刷新后核对。')
  }
  const sessions = Array.isArray(attraction.sessions) ? attraction.sessions : []
  return {
    attraction: { ...attraction, sessions },
    replayed: data?.replayed === true || attraction.replayed === true,
  }
}

export async function updateAttraction(code, payload, token) {
  const data = await request(`/admin/attractions/${encodeURIComponent(code)}`, {
    method: 'PUT', body: payload, token,
  })
  return attractionEnvelope(data, code)
}

export async function createAttraction(payload, token) {
  const data = await request('/admin/attractions', { method: 'POST', body: payload, token })
  return attractionEnvelope(data, payload.code)
}

export async function createSession(payload, token) {
  const data = await request('/admin/sessions', { method: 'POST', body: payload, token })
  if (!isRecord(data) || data.sessionCode !== payload.sessionCode || !isQuota(data.quota)
    || !isTime(data.startsAt) || !isTime(data.endsAt) || !isTime(data.salesCutoffAt)) {
    fail('新建场次的结果格式异常，请刷新后核对。')
  }
  if (payload.ticketTypes && (!Array.isArray(data.ticketTypes)
    || data.ticketTypes.length !== payload.ticketTypes.length
    || !payload.ticketTypes.every(expected => data.ticketTypes.some(actual => isRecord(actual)
      && actual.code === expected.code && actual.name === expected.name
      && actual.unitPriceFen === expected.unitPriceFen && actual.refundPolicyCode === expected.refundPolicyCode)))) {
    fail('初始票种的结果格式异常，请刷新后核对。')
  }
  return data
}

export async function fetchSessionQuota(sessionCode) {
  const data = await request(`/sessions/${encodeURIComponent(sessionCode)}`)
  if (!isValidSession(data, sessionCode)) fail('场次数据格式异常，请稍后重试。')
  return data
}

export async function adjustQuota(sessionCode, payload, token) {
  const data = await request(`/admin/sessions/${encodeURIComponent(sessionCode)}/quota-adjustments`, {
    method: 'POST', body: payload, token,
  })
  if (!isRecord(data) || data.sessionCode !== sessionCode
    || !Number.isSafeInteger(data.capacityBefore) || data.capacityBefore < 0
    || !Number.isSafeInteger(data.capacityAfter) || data.capacityAfter < 0
    || !Number.isSafeInteger(data.delta)
    || data.delta !== data.capacityAfter - data.capacityBefore
    || !isTime(data.adjustedAt) || !isQuota(data.quotaAfter)
    || !isRecord(data.operator) || !isText(data.operator.username)) {
    fail('调额结果格式异常，请刷新票额后核对。')
  }
  return data
}

export async function fetchTicketTypes(sessionCode) {
  const data = await request(`/sessions/${encodeURIComponent(sessionCode)}/ticket-types`)
  if (!isRecord(data) || data.sessionCode !== sessionCode || !isQuota(data.quota)
    || !Array.isArray(data.ticketTypes)) {
    fail('票种数据格式异常，请稍后重试。')
  }
  const valid = data.ticketTypes.every((type) => isRecord(type) && isText(type.code)
    && isText(type.name) && isCount(type.unitPriceFen) && isTextValue(type.refundRule))
  if (!valid) fail('票种数据格式异常，请稍后重试。')
  return data
}

export async function createTicketType(sessionCode, payload, token) {
  const data = await request(`/admin/sessions/${encodeURIComponent(sessionCode)}/ticket-types`, {
    method: 'POST', body: payload, token,
  })
  if (!isRecord(data) || data.sessionCode !== sessionCode || data.code !== payload.code
    || !isText(data.name) || !isCount(data.unitPriceFen) || !isTextValue(data.refundRule)) {
    fail('新建票种的结果格式异常，请刷新后核对。')
  }
  return data
}

export async function updateTicketType(sessionCode, ticketTypeCode, payload, token) {
  const data = await request(
    `/admin/sessions/${encodeURIComponent(sessionCode)}/ticket-types/${encodeURIComponent(ticketTypeCode)}`,
    { method: 'PUT', body: payload, token },
  )
  if (!isRecord(data) || data.sessionCode !== sessionCode || data.code !== ticketTypeCode
    || !isText(data.name) || !isCount(data.unitPriceFen) || !isTextValue(data.refundRule)
    || !isTime(data.updatedAt)) {
    fail('票种保存结果格式异常，请刷新后核对。')
  }
  return data
}

export async function fetchCheckers(token) {
  const data = await request('/admin/checkers', { token })
  if (!isRecord(data) || !Array.isArray(data.checkers)) fail('核销员列表格式异常，请稍后重试。')
  if (data.checkers.some((item) => !isRecord(item) || !isText(item.username)
    || !isStringList(item.attractionCodes))) {
    fail('核销员列表格式异常，请稍后重试。')
  }
  return data.checkers
}

export async function createChecker(payload, token) {
  const data = await request('/admin/checkers', { method: 'POST', body: payload, token })
  if (!isRecord(data) || data.username !== payload.username || data.role !== 'CHECKER'
    || !isStringList(data.attractionCodes)) {
    fail('创建核销员的结果格式异常，请刷新后核对。')
  }
  return data
}

export async function replaceCheckerGrants(username, payload, token) {
  const data = await request(`/admin/checkers/${encodeURIComponent(username)}/attractions`, {
    method: 'PUT', body: payload, token,
  })
  if (!isRecord(data) || data.username !== username || !isStringList(data.attractionCodes)
    || typeof data.changed !== 'boolean' || !isTime(data.updatedAt)) {
    fail('授权保存结果格式异常，请刷新后核对。')
  }
  return data
}

export async function fetchOperationLogs(query, token) {
  const data = await request('/admin/operation-logs', { token, query })
  if (!isRecord(data) || !Array.isArray(data.items) || !isCount(data.total)
    || !isCount(data.limit) || !isCount(data.offset)) {
    fail('操作日志格式异常，请稍后重试。')
  }
  return data
}

/* ── M2.2 整单退票审核（契约 docs/M2.2/接口契约.md §5.4–5.8） ── */

const refundStatusValues = ['PENDING_REVIEW', 'APPROVED', 'SUCCEEDED', 'FAILED', 'REJECTED']
const orderStatusValues = [
  'PENDING_PAYMENT', 'PAID', 'CLOSED', 'REFUND_REVIEWING', 'REFUNDING', 'REFUNDED',
]
const ticketStatusValues = ['UNUSED', 'USED', 'VOID']
const refundPolicyValues = ['FULL_REFUND_BEFORE_START', 'NO_REFUND', 'LEGACY_UNSPECIFIED']
const useStateValues = ['NOT_PAID', 'USABLE', 'REFUND_FROZEN', 'REFUNDED', 'CLOSED']
const processingStateValues = ['PENDING', 'SETTLED', 'FAILED']

const isEnum = (values, value) => typeof value === 'string' && values.includes(value)
const isOptionalText = (value) => value === undefined || value === null || typeof value === 'string'
const isOptionalTime = (value) => value === undefined || value === null || isTime(value)

function isRefundReview(value) {
  return isRecord(value)
    && isOptionalText(value.reviewedBy)
    && isOptionalTime(value.reviewedAt)
    && (value.decision === null || value.decision === 'APPROVED' || value.decision === 'REJECTED')
    && isOptionalText(value.reason)
}

function isRefundProcessing(value) {
  if (value === undefined || value === null) return true
  return isRecord(value)
    && isEnum(processingStateValues, value.state)
    && isCount(value.attemptCount)
    && isOptionalTime(value.lastAttemptAt)
    && isOptionalText(value.lastErrorCode)
    && (value.resumable === undefined || typeof value.resumable === 'boolean')
}

function isRefundTransaction(value) {
  return isRecord(value)
    && isText(value.refundNo)
    && isCount(value.amountFen)
    && isCount(value.ticketCount)
    && isTime(value.refundedAt)
    && isRecord(value.operator)
    && isCount(value.operator.accountId)
    && isText(value.operator.username)
    && isText(value.operator.role)
}

function isValidRefundListItem(item) {
  return isRecord(item)
    && isText(item.refundNo)
    && isText(item.orderNo)
    && isText(item.sessionCode)
    && isText(item.applicant)
    && isEnum(refundStatusValues, item.status)
    && isCount(item.attemptNo) && item.attemptNo >= 1
    && isTime(item.appliedAt)
    && isOptionalText(item.applyReason)
    && isCount(item.ticketCount) && item.ticketCount >= 1
    && isCount(item.amountFen)
    && isEnum(refundPolicyValues, item.policyCode)
    && isEnum(orderStatusValues, item.orderStatus)
}

function isValidRefundDetail(data, refundNo) {
  if (!isRecord(data) || data.refundNo !== refundNo) return false
  const { amount, session, tickets } = data
  if (!isRecord(amount) || !isRecord(session) || !Array.isArray(tickets)) return false
  if (!isText(data.orderNo) || !isText(session.sessionCode)) return false
  if (!isEnum(orderStatusValues, data.orderStatus) || !isEnum(useStateValues, data.useState)) return false
  if (!isEnum(refundStatusValues, data.status)) return false
  if (!isCount(data.attemptNo) || data.attemptNo < 1) return false
  if (!isRecord(data.applicant) || !isCount(data.applicant.accountId)
    || !isText(data.applicant.username)) return false
  if (!isTime(data.appliedAt) || !isOptionalText(data.applyReason)) return false
  if (!isRecord(data.refundPolicy) || !isEnum(refundPolicyValues, data.refundPolicy.code)
    || !isText(data.refundPolicy.source) || !isOptionalText(data.refundPolicy.reason)) return false
  if (typeof data.refundRuleText !== 'string') return false
  if (!isTime(session.startsAt) || !isTime(session.endsAt)
    || Date.parse(session.endsAt) <= Date.parse(session.startsAt)) return false
  if (!isQuota(session.quota)) return false
  if (!isCount(amount.unitPriceFen) || !isCount(amount.quantity) || amount.quantity < 1
    || !isCount(amount.totalPriceFen) || !isCount(amount.refundAmountFen)) return false
  if (amount.quantity * amount.unitPriceFen !== amount.totalPriceFen
    || amount.refundAmountFen !== amount.totalPriceFen) return false
  if (tickets.length !== amount.quantity) return false
  const ordinals = new Set()
  for (const ticket of tickets) {
    if (!isRecord(ticket) || !isText(ticket.ticketCode)
      || !isCount(ticket.ordinal) || ticket.ordinal < 1 || ticket.ordinal > 1000
      || ordinals.has(ticket.ordinal) || !isEnum(ticketStatusValues, ticket.status)) return false
    ordinals.add(ticket.ordinal)
  }
  if (!isRefundReview(data.review)) return false
  if (data.processing !== null && data.processing !== undefined
    && !isRefundProcessing(data.processing)) return false
  if (data.refund !== null && data.refund !== undefined && !isRefundTransaction(data.refund)) return false
  return true
}

function isValidApproval(data, refundNo) {
  return isRecord(data)
    && data.refundNo === refundNo
    && isText(data.orderNo)
    && data.orderStatus === 'REFUNDING'
    && data.status === 'APPROVED'
    && isRefundReview(data.review)
    && data.review?.decision === 'APPROVED'
    && isRefundProcessing(data.processing)
    && data.processing !== null
    && typeof data.replayed === 'boolean'
}

function isValidRejection(data, refundNo) {
  return isRecord(data)
    && data.refundNo === refundNo
    && isText(data.orderNo)
    && data.orderStatus === 'PAID'
    && data.status === 'REJECTED'
    && isRefundReview(data.review)
    && data.review?.decision === 'REJECTED'
    && isText(data.review.reason)
    && typeof data.replayed === 'boolean'
}

function isValidRefundTask(item) {
  return isRecord(item)
    && isText(item.refundNo)
    && isText(item.orderNo)
    && isEnum(orderStatusValues, item.orderStatus)
    && isEnum(refundStatusValues, item.status)
    && isRefundProcessing(item.processing)
    && item.processing !== null
    && typeof item.processing.resumable === 'boolean'
    && isTime(item.approvedAt)
}

export async function fetchRefundApplications(query, token) {
  const data = await request('/admin/refund-applications', { token, query })
  if (!isRecord(data) || !Array.isArray(data.items) || !isCount(data.total)
    || !isCount(data.limit) || !isCount(data.offset)) {
    fail('退票申请列表格式异常，请稍后重试。')
  }
  if (data.items.some((item) => !isValidRefundListItem(item))) {
    fail('退票申请数据格式异常，请稍后重试。')
  }
  return data
}

export async function fetchRefundApplication(refundNo, token) {
  const data = await request(`/admin/refund-applications/${encodeURIComponent(refundNo)}`, { token })
  if (!isValidRefundDetail(data, refundNo)) fail('退票申请详情格式异常，请稍后重试。')
  return data
}

export async function approveRefund(refundNo, payload, token) {
  const data = await request(
    `/admin/refund-applications/${encodeURIComponent(refundNo)}/approval`,
    { method: 'POST', body: payload, token },
  )
  if (!isValidApproval(data, refundNo)) fail('批准结果格式异常，请刷新详情后核对。')
  return data
}

export async function rejectRefund(refundNo, payload, token) {
  const data = await request(
    `/admin/refund-applications/${encodeURIComponent(refundNo)}/rejection`,
    { method: 'POST', body: payload, token },
  )
  if (!isValidRejection(data, refundNo)) fail('驳回结果格式异常，请刷新详情后核对。')
  return data
}

export async function fetchRefundTasks(query, token) {
  const data = await request('/admin/refund-tasks', { token, query })
  if (!isRecord(data) || !Array.isArray(data.items) || !isCount(data.total)
    || !isCount(data.limit) || !isCount(data.offset)) {
    fail('退款任务列表格式异常，请稍后重试。')
  }
  if (data.items.some((item) => !isValidRefundTask(item))) {
    fail('退款任务数据格式异常，请稍后重试。')
  }
  return data
}

/* ── M3.2 管理员报表（契约 docs/M3.2/报表接口.md） ── */

export const reportModes = ['TRADE', 'VISIT', 'AS_OF']
export const reportCloseStatuses = ['CONFIRMED', 'PROVISIONAL']
export const reportQuotaStatuses = ['KNOWN', 'UNKNOWN', 'NOT_CREATED']
export const reportHistorySources = ['TRANSITION_LOG', 'DERIVED', 'UNKNOWN']
/** 契约固定每页 25 行。 */
export const reportPageSize = 25

const reportCountFields = [
  'orderCount', 'paymentCount', 'paidFen', 'refundFen', 'netFen', 'issued', 'voided',
  'redeemed', 'unused', 'expiredUnused', 'capacity', 'available', 'reserved', 'sold',
]

const isOptionalCount = (value) => value === undefined || value === null || isCount(value)
const isOptionalSigned = (value) => value === undefined || value === null || Number.isSafeInteger(value)
const isOptionalTextValue = (value) => value === undefined || value === null || isTextValue(value)
/** 净额允许为负（退款可能大于收款），其余计数与金额不应小于 0。 */
const reportSignedFields = ['netFen']

/** orderStates / historySources 是按枚举值计数的对象，缺省时按「无数据」处理。 */
function isDistribution(value) {
  if (value === undefined || value === null) return true
  return isRecord(value) && Object.values(value).every((count) => isCount(count))
}

function isReportSummary(value) {
  if (!isRecord(value)) return false
  return reportCountFields.every((key) => (reportSignedFields.includes(key)
    ? isOptionalSigned(value[key])
    : isOptionalCount(value[key])))
    && isDistribution(value.orderStates)
    && isDistribution(value.historySources)
}

function isReportSession(value) {
  return isRecord(value)
    && isText(value.sessionCode)
    && (value.startsAt === undefined || value.startsAt === null || isTime(value.startsAt))
    && (value.endsAt === undefined || value.endsAt === null || isTime(value.endsAt))
    && (value.quotaStatus === undefined || value.quotaStatus === null
      || reportQuotaStatuses.includes(value.quotaStatus))
    && (value.summary === undefined || value.summary === null || isReportSummary(value.summary))
}

/** 明细行的 kind / status 枚举未在契约中穷举，只校验文本与类型，取值原样展示。 */
function isReportDetail(value) {
  if (!isRecord(value)) return false
  if (!isText(value.kind)) return false
  if (!isOptionalTextValue(value.orderNo)) return false
  if (!isOptionalTextValue(value.sessionCode) || !isOptionalTextValue(value.reference)) return false
  if (value.occurredAt !== undefined && value.occurredAt !== null && !isTime(value.occurredAt)) return false
  if (value.amountFen !== undefined && value.amountFen !== null && !Number.isSafeInteger(value.amountFen)) {
    return false
  }
  if (!isOptionalCount(value.ticketCount)) return false
  if (!isOptionalTextValue(value.status)) return false
  if (value.historySource !== undefined && value.historySource !== null
    && !reportHistorySources.includes(value.historySource)) return false
  return true
}

function isReportRecorded(value) {
  if (value === undefined || value === null) return true
  if (isRecord(value) && Object.keys(value).length === 0) return true
  return isRecord(value)
    && isReportSummary(value.summary)
    && Array.isArray(value.sessions)
    && value.sessions.every((item) => isReportSession(item))
}

function isReportEnvelope(data, expected) {
  if (!isRecord(data)) return false
  if (!reportModes.includes(data.mode) || data.mode !== expected.mode) return false
  if (typeof data.date !== 'string' || data.date !== expected.date) return false
  if (typeof data.attractionCode !== 'string'
    || data.attractionCode.toUpperCase() !== expected.attractionCode) return false
  if (typeof data.hasData !== 'boolean') return false
  const noData = data.hasData === false
  if (data.details !== undefined || !noData) {
    if (!Array.isArray(data.details) || data.details.some((item) => !isReportDetail(item))) return false
    if (!isCount(data.detailTotal) || data.detailTotal < data.details.length) return false
  }
  if (data.summary !== undefined || !noData) {
    if (!isReportSummary(data.summary)) return false
  }
  if (data.sessions !== undefined || !noData) {
    if (!Array.isArray(data.sessions) || data.sessions.some((item) => !isReportSession(item))) return false
  }
  if (!isOptionalTextValue(data.sessionCode)) return false
  if (data.closeStatus !== undefined && data.closeStatus !== null
    && !reportCloseStatuses.includes(data.closeStatus)) return false
  if (!isReportRecorded(data.recorded)) return false
  if (data.snapshot !== undefined && data.snapshot !== null) {
    if (!isRecord(data.snapshot)) return false
    if (data.snapshot.computedAt !== undefined && data.snapshot.computedAt !== null
      && !isTime(data.snapshot.computedAt)) return false
  }
  for (const key of ['fromInclusive', 'cutoffExclusive', 'asOf']) {
    if (data[key] !== undefined && data[key] !== null && !isTime(data[key])) return false
  }
  return true
}

function reportQuery(filter, page) {
  return {
    mode: filter.mode,
    date: filter.date,
    attractionCode: String(filter.attractionCode ?? '').trim().toUpperCase(),
    sessionCode: filter.sessionCode ? String(filter.sessionCode).trim().toUpperCase() : '',
    page: page ?? 1,
  }
}

/**
 * 查询报表。响应必须回显本次查询的口径、日期与景点，明细与汇总结构不符时按数据格式异常处理，
 * 避免把 undefined 渲染成 0 或把别的问题当成空结果。
 */
export async function fetchReport(filter, token) {
  const query = reportQuery(filter, filter.page)
  const data = await request('/admin/reports', { token, query })
  if (!isReportEnvelope(data, query)) fail('报表数据格式异常，请刷新后重试。')
  return data
}

/** 确认收盘；成功与重复确认都是 200，返回与 AS_OF 查询相同的结构。 */
export async function closeReportDay(filter, token) {
  const query = reportQuery(filter, 1)
  const body = { date: query.date, attractionCode: query.attractionCode, sessionCode: query.sessionCode || null }
  const data = await request('/admin/reports/close', { method: 'POST', body, token })
  if (!isReportEnvelope(data, { mode: 'AS_OF', date: query.date, attractionCode: query.attractionCode })) {
    fail('收盘确认结果格式异常，请刷新后核对。')
  }
  return data
}
