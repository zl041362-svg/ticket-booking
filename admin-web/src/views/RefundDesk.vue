<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import AdminAccount from '../components/AdminAccount.vue'
import AdminError from '../components/AdminError.vue'
import { adminSession } from '../services/admin-session.js'
import {
  approveRefund, fetchRefundApplication, fetchRefundApplications, fetchRefundTasks, rejectRefund,
} from '../api/admin-api.js'
import { formatDateTime, formatMoney } from '../utils/admin-format.js'
import {
  beijingIsoFromLocal, isNonBlank, isRequestId, isTextWithin, newRequestId, parseCount,
} from '../utils/admin-validate.js'

const refundStatusLabels = {
  PENDING_REVIEW: '待审核',
  APPROVED: '已批准',
  SUCCEEDED: '已退款',
  FAILED: '退款失败',
  REJECTED: '已驳回',
}
const orderStatusLabels = {
  PENDING_PAYMENT: '待支付',
  PAID: '已支付',
  CLOSED: '已关闭',
  REFUND_REVIEWING: '退票审核中',
  REFUNDING: '退款中',
  REFUNDED: '已退款',
}
const useStateLabels = {
  NOT_PAID: '待支付',
  USABLE: '可正常用票',
  REFUND_FROZEN: '退票办理中（已冻结）',
  REFUNDED: '已退款',
  CLOSED: '已关闭',
}
const policyLabels = {
  FULL_REFUND_BEFORE_START: '整单全额退（开场前、全部票未核销）',
  NO_REFUND: '不可退',
  LEGACY_UNSPECIFIED: '无结构化策略（需人工处理）',
}
const policyShortLabels = {
  FULL_REFUND_BEFORE_START: '整单可退',
  NO_REFUND: '不可退',
  LEGACY_UNSPECIFIED: '旧单待人工',
}
const processingLabels = { PENDING: '待执行', SETTLED: '已完成', FAILED: '失败' }
const ticketStatusLabels = { UNUSED: '未使用', USED: '已核销', VOID: '已作废' }
const requestStatusClass = {
  PENDING_REVIEW: 'is-review',
  APPROVED: 'is-refunding',
  SUCCEEDED: 'is-refunded',
  FAILED: 'is-failed',
  REJECTED: 'is-rejected',
}

const filters = reactive({ status: 'PENDING_REVIEW', requestId: '', from: '', to: '', limit: '50' })
const offset = ref(0)
const pageLimit = ref(50)
const items = ref([])
const total = ref(0)
const listLoading = ref(false)
const listError = ref('')
const listLoaded = ref(false)

const selectedNo = ref('')
const detail = ref(null)
const detailLoading = ref(false)
const detailError = ref('')
let detailSeq = 0

const approveRequestId = ref(newRequestId('m22-approve'))
const rejectRequestId = ref(newRequestId('m22-reject'))
const decision = reactive({ mode: '', reason: '', confirm: false, submitting: false, error: null })
const pendingDecision = ref(null)
const retryReady = ref(false)
const result = ref(null)

const tasks = ref([])
const tasksTotal = ref(0)
const tasksState = ref('REFUNDING')
const tasksLoading = ref(false)
const tasksError = ref('')

const policySourceLabel = computed(() => {
  const source = detail.value?.refundPolicy?.source
  if (source === 'ORDER_SNAPSHOT') return '下单时成交快照'
  return source ? `来源 ${source}` : '来源未知'
})

const statusClass = computed(() => requestStatusClass[detail.value?.status] ?? 'is-unknown')

const canReview = computed(() => !!detail.value && detail.value.status === 'PENDING_REVIEW')

const refundBanner = computed(() => {
  const d = detail.value
  if (!d) return null
  if (d.useState === 'REFUND_FROZEN') {
    return {
      title: '整单退票办理中：核销已冻结',
      text: '审核中与退款中均不能核销；票状态与票额保持不变，退款成功后才作废票码并回补已售。',
      tone: 'warn',
    }
  }
  if (d.useState === 'REFUNDED') {
    return {
      title: '已退款：全部票码作废',
      text: '已售已回补一次，原支付记录保留；该订单不能再申请退票或核销。',
      tone: 'done',
    }
  }
  if (d.useState === 'USABLE') {
    return null
  }
  return { title: `订单当前状态：${orderStatusLabels[d.orderStatus] ?? d.orderStatus}`, text: '', tone: 'plain' }
})

const ticketSummary = computed(() => {
  const tickets = detail.value?.tickets ?? []
  const parts = []
  const unused = tickets.filter((ticket) => ticket.status === 'UNUSED').length
  const used = tickets.filter((ticket) => ticket.status === 'USED')
  const voided = tickets.filter((ticket) => ticket.status === 'VOID')
  if (unused) parts.push(`未使用 ${unused} 张`)
  if (used.length) parts.push(`已核销 ${used.length} 张（第 ${used.map((ticket) => ticket.ordinal).join('、')} 张）`)
  if (voided.length) parts.push(`已作废 ${voided.length} 张（第 ${voided.map((ticket) => ticket.ordinal).join('、')} 张）`)
  return `${tickets.length} 张票：${parts.join('，') || '无票'}`
})

const basis = computed(() => {
  const d = detail.value
  if (!d) return []
  const beforeStart = Date.parse(d.appliedAt) < Date.parse(d.session.startsAt)
  const allUnused = d.tickets.every((ticket) => ticket.status === 'UNUSED')
  const allVoid = d.tickets.length > 0 && d.tickets.every((ticket) => ticket.status === 'VOID')
  const settled = !!d.refund || d.status === 'SUCCEEDED'
  const ticketsEligible = allUnused || (settled && allVoid)
  const policy = d.refundPolicy.code
  return [
    {
      key: 'time',
      state: beforeStart ? 'ok' : 'bad',
      title: '① 申请时刻 vs 开场',
      text: `申请 ${formatDateTime(d.appliedAt)}，开场 ${formatDateTime(d.session.startsAt)}。`,
      note: beforeStart
        ? '申请早于开场，满足「开场前申请」的时间条件；开始当刻申请即拒绝。'
        : '申请时刻不早于开场，按规则应为 SESSION_STARTED；若仍在待审核，请核对后端判定。',
    },
    {
      key: 'tickets',
      state: ticketsEligible ? 'ok' : 'bad',
      title: '② 逐票状态',
      text: ticketSummary.value,
      note: allUnused
        ? '全部票未核销，满足整单退票条件。'
        : (settled && allVoid
          ? '退款已完成，全部票已作废；审核时的逐票快照为全部未使用，无已核销票。'
          : '存在已核销票或非「全部未使用」的票，不满足整单退票条件。'),
    },
    {
      key: 'policy',
      state: policy === 'FULL_REFUND_BEFORE_START' ? 'ok' : (policy === 'NO_REFUND' ? 'bad' : 'warn'),
      title: '③ 成交规则原文与实际执行策略',
      text: `成交原文：“${d.refundRuleText || '（空）'}”`,
      note: `${policySourceLabel.value}；实际执行策略：${policyLabels[policy] ?? policy}。`
        + (policy === 'LEGACY_UNSPECIFIED'
          ? '该单成交时无可识别的结构化策略，不能自动判定，需线下处理或另立回填需求。'
          : '资格按申请时刻与该快照判定，不受审核时刻、当前价格或当前票种配置影响。'),
    },
  ]
})

const timeline = computed(() => {
  const d = detail.value
  if (!d) return []
  const review = d.review
  const rows = [{
    key: 'apply',
    title: '游客提交整单退票申请',
    at: d.appliedAt,
    state: 'done',
    lines: [
      `申请人 ${d.applicant?.username ?? '—'}`,
      `第 ${d.attemptNo} 次申请`,
      d.applyReason ? `申请原因：${d.applyReason}` : '未填写申请原因',
    ],
  }]

  if (!review?.decision) {
    rows.push({ key: 'review', title: '管理员审核', at: null, state: 'current', lines: ['等待管理员批准或驳回'] })
  } else {
    const approved = review.decision === 'APPROVED'
    rows.push({
      key: 'review',
      title: approved ? '管理员批准退票' : '管理员驳回',
      at: review.reviewedAt,
      state: approved ? 'done' : 'rejected',
      lines: [
        `审核人 ${review.reviewedBy || '—'}`,
        review.reason ? `审核意见：${review.reason}` : '未填写审核意见',
      ],
    })
  }

  if (review?.decision === 'APPROVED') {
    const processing = d.processing
    rows.push({
      key: 'processing',
      title: '退款执行（后台扫描任务）',
      at: processing?.lastAttemptAt,
      state: processing?.state === 'SETTLED' ? 'done' : (processing?.state === 'FAILED' ? 'error' : 'current'),
      lines: [
        `处理状态：${processingLabels[processing?.state] ?? '待执行'}`,
        `已提交尝试 ${processing?.attemptCount ?? 0} 次`,
        processing?.lastErrorCode
          ? `失败码：${processing.lastErrorCode}`
          : (processing?.state === 'PENDING' ? '等待扫描器执行；本页不自动轮询，可手动刷新' : ''),
      ].filter(Boolean),
    })
  }

  if (d.refund) {
    rows.push({
      key: 'result',
      title: '退款成功',
      at: d.refund.refundedAt,
      state: 'done',
      lines: [
        `退款金额 ${formatMoney(d.refund.amountFen)} · ${d.refund.ticketCount} 张票已作废`,
        `退款流水 ${d.refund.refundNo}`,
        d.refund.operator?.username ? `操作人 ${d.refund.operator.username}` : '',
      ].filter(Boolean),
    })
  } else if (d.status === 'FAILED') {
    rows.push({
      key: 'result',
      title: '退款失败，订单恢复为已支付',
      at: d.processing?.lastAttemptAt,
      state: 'error',
      lines: [
        `失败码 ${d.processing?.lastErrorCode ?? 'REFUND_FAILED'}`,
        '票与票额未变动；游客可用新请求标识重新申请。',
      ],
    })
  } else if (d.status === 'REJECTED') {
    rows.push({
      key: 'result',
      title: '已驳回，订单恢复为已支付',
      at: review?.reviewedAt,
      state: 'rejected',
      lines: [review?.reason || '未填写驳回原因', '票与票额未变动；游客可再次申请，资格按新申请时刻重判。'],
    })
  } else if (d.status === 'APPROVED') {
    rows.push({
      key: 'result',
      title: '退款处理中',
      at: null,
      state: 'current',
      lines: ['批准已提交，退款由后台任务执行；最终结果以下方退款任务与刷新后的状态为准。'],
    })
  } else if (d.status === 'SUCCEEDED') {
    rows.push({ key: 'result', title: '已退款', at: null, state: 'done', lines: ['退款流水待查询。'] })
  } else {
    rows.push({ key: 'result', title: '待审核', at: null, state: 'pending', lines: ['审核完成前整单核销保持冻结。'] })
  }
  return rows
})

const resultTitle = computed(() => {
  if (!result.value) return ''
  if (result.value.recovered) return '提交结果已确认'
  if (result.value.data?.replayed) return '重放结果（首次快照）'
  return result.value.action === 'approve' ? '已批准退票' : '已驳回'
})

const resultNote = computed(() => {
  if (!result.value) return ''
  const { action, data } = result.value
  if (result.value.recovered) {
    return `已按原请求查回本次审核，当前状态为${refundStatusLabels[data.status] ?? data.status}。`
  }
  if (data?.replayed) {
    return '这是首次审核决定的结果，不反映之后的退款执行变化；当前状态以本页详情与退款任务为准。'
  }
  if (action === 'approve') {
    return '退款已开始办理，可刷新详情查看结果。'
  }
  return '订单已恢复为已支付，票与票额未变动；游客可用新请求标识再次申请。'
})

const resultClass = computed(() => {
  if (!result.value) return ''
  if (result.value.recovered) return ''
  if (result.value.data?.replayed) return ''
  return result.value.action === 'approve' ? 'warn' : 'success'
})

const activeRequestId = computed(() => (
  decision.mode === 'approve' ? approveRequestId.value : rejectRequestId.value
))

function buildQuery() {
  const limit = parseCount(filters.limit, 1, 200)
  if (limit === null) return { error: '每页条数需为 1–200 的整数。' }
  const requestId = filters.requestId.trim()
  if (requestId && !isRequestId(requestId)) {
    return { error: '审核请求标识需为 1–64 位字母、数字、下划线或连字符。' }
  }
  let from
  let to
  if (!requestId) {
    if (filters.from) {
      from = beijingIsoFromLocal(filters.from)
      if (!from) return { error: '开始时间格式无效，请重新选择。' }
    }
    if (filters.to) {
      to = beijingIsoFromLocal(filters.to)
      if (!to) return { error: '结束时间格式无效，请重新选择。' }
    }
    if (from && to && Date.parse(from) >= Date.parse(to)) {
      return { error: '查询时间范围无效：开始时间必须早于结束时间。' }
    }
  }
  pageLimit.value = limit
  return {
    query: {
      status: requestId ? undefined : filters.status,
      requestId: requestId || undefined,
      from: requestId ? undefined : from,
      to: requestId ? undefined : to,
      limit: String(limit),
      offset: String(offset.value),
    },
  }
}

async function search(resetOffset = false) {
  if (!adminSession.token) return
  if (resetOffset) offset.value = 0
  if (listLoading.value) return
  listError.value = ''
  const { query, error: problem } = buildQuery()
  if (problem) {
    listError.value = problem
    return
  }
  listLoading.value = true
  try {
    const data = await fetchRefundApplications(query, adminSession.token)
    items.value = data.items
    total.value = data.total
    listLoaded.value = true
  } catch (error) {
    listError.value = error
  } finally {
    listLoading.value = false
  }
}

function changeOffset(delta) {
  const next = offset.value + delta
  if (next < 0) return
  offset.value = next
  search()
}

function resetFilters() {
  filters.status = 'PENDING_REVIEW'
  filters.requestId = ''
  filters.from = ''
  filters.to = ''
  filters.limit = '50'
  offset.value = 0
  search()
}

function selectItem(item) {
  if (pendingDecision.value) return
  if (selectedNo.value !== item.refundNo) {
    selectedNo.value = item.refundNo
    detail.value = null
    detailError.value = ''
    result.value = null
    decision.mode = ''
    decision.reason = ''
    decision.confirm = false
    decision.error = null
  }
  approveRequestId.value = newRequestId('m22-approve')
  rejectRequestId.value = newRequestId('m22-reject')
  loadDetail(item.refundNo)
}

async function loadDetail(refundNo, { quiet = false } = {}) {
  if (!adminSession.token || !refundNo) return
  const seq = ++detailSeq
  if (!quiet) {
    detailLoading.value = true
    detailError.value = ''
  }
  try {
    const data = await fetchRefundApplication(refundNo, adminSession.token)
    if (seq !== detailSeq || selectedNo.value !== refundNo) return
    const previousStatus = detail.value?.status
    detail.value = data
    detailError.value = ''
    // 退款任务区块常驻 REFUNDING 筛选：详情已结算时同步刷新，避免“已退款”与“可续跑”并存。
    if (previousStatus !== data.status && (data.status === 'SUCCEEDED' || data.status === 'FAILED')) {
      loadTasks()
    }
  } catch (error) {
    if (seq !== detailSeq) return
    if (error.status === 404) detail.value = null
    detailError.value = error
  } finally {
    if (seq === detailSeq) detailLoading.value = false
  }
}

function refreshDetail() {
  if (!selectedNo.value) return
  loadDetail(selectedNo.value)
  loadTasks()
}

function retryDetail() {
  if (selectedNo.value) refreshDetail()
}

function startDecision(mode) {
  if (!canReview.value || decision.submitting || pendingDecision.value) return
  decision.mode = mode
  decision.reason = ''
  decision.confirm = false
  decision.error = null
}

function cancelDecision() {
  if (decision.submitting) return
  decision.mode = ''
  decision.reason = ''
  decision.confirm = false
  decision.error = null
}

function pendingKey(username = adminSession.username) {
  return `ticket-booking.refund-review.${username}`
}

function rememberPending(value) {
  pendingDecision.value = value
  retryReady.value = false
  try {
    if (value) sessionStorage.setItem(pendingKey(value.username), JSON.stringify(value))
    else sessionStorage.removeItem(pendingKey())
  } catch {
    // The open page can still retain the request when browser storage is unavailable.
  }
}

async function recoverDecision() {
  const pending = pendingDecision.value
  if (!pending || pending.username !== adminSession.username || !adminSession.token) return
  retryReady.value = false
  try {
    const lookup = await fetchRefundApplications({ requestId: pending.requestId }, adminSession.token)
    const found = lookup.items.find(item => item.refundNo === pending.refundNo)
    await loadDetail(pending.refundNo, { quiet: true })
    if (pendingDecision.value !== pending) return
    if (found) {
      result.value = { action: pending.action, data: found, recovered: true }
      decision.mode = ''
      decision.error = null
      rememberPending(null)
      await Promise.all([search(), loadTasks()])
    } else if (detail.value?.status === 'PENDING_REVIEW' && !detailError.value) {
      retryReady.value = true
      decision.error = '尚未查到本次审核，可以用原请求重试。'
    } else if (detail.value && !detailError.value) {
      decision.mode = ''
      decision.error = '未查到本次请求记录。该申请已处理，请查看审核详情。'
      rememberPending(null)
    } else {
      decision.error = '暂时无法核对本次审核，请重试查询。'
    }
  } catch {
    if (pendingDecision.value === pending) decision.error = '暂时无法查询本次审核，请重试查询。'
  }
}

async function restoreDecision() {
  if (!adminSession.token || pendingDecision.value) return
  try {
    const saved = JSON.parse(sessionStorage.getItem(pendingKey()) || 'null')
    if (!saved || saved.username !== adminSession.username || !isRequestId(saved.requestId)
      || !/^RA-[0-9A-F]{32}$/.test(saved.refundNo) || !['approve', 'reject'].includes(saved.action)) return
    rememberPending(saved)
    selectedNo.value = saved.refundNo
    await recoverDecision()
  } catch {
    // Missing or invalid storage must not start a review.
  }
}

async function handleDecisionError(error, action, requestIdRef) {
  if (!error.status || error.status >= 500 || error.status === 408) {
    decision.error = '审核结果待确认，正在核对原请求。'
    await recoverDecision()
    return
  }
  rememberPending(null)
  if (error.status === 401) {
    decision.error = '登录已失效，请重新登录后重试。'
    return
  }
  if (error.status === 403) {
    decision.error = '当前账号无权审核退票。'
    return
  }
  if (error.status === 404) {
    decision.error = '退票申请不存在，可能已被删除或编号有误。'
    detail.value = null
    search()
    return
  }
  if (error.status === 409) {
    if (error.code === 'REQUEST_CONFLICT') {
      requestIdRef.value = newRequestId(action === 'approve' ? 'm22-approve' : 'm22-reject')
      decision.error = '请求标识已用于其他内容，已生成新标识；请确认后重新提交。'
      return
    }
    decision.mode = ''
    decision.error = `该申请已被处理（${error.code || 'HTTP 409'}），页面已刷新为最新状态。`
    await Promise.all([loadDetail(selectedNo.value, { quiet: true }), search(), loadTasks()])
    return
  }
  decision.error = error.message || '审核提交失败，请重试。'
}

async function submitDecision() {
  if (!adminSession.token || decision.submitting || !detail.value || !decision.mode || pendingDecision.value) return
  const action = decision.mode
  const reason = decision.reason.trim()
  decision.error = null
  if (action === 'approve') {
    if (!decision.confirm) {
      decision.error = '请先勾选确认，再提交批准。'
      return
    }
    if (!isTextWithin(reason, 255)) {
      decision.error = '审核备注最多 255 个字符。'
      return
    }
  } else if (!isNonBlank(reason, 1, 255)) {
    decision.error = '驳回原因必填，1–255 个字符。'
    return
  }
  const requestIdRef = action === 'approve' ? approveRequestId : rejectRequestId
  const requestId = requestIdRef.value.trim()
  if (!isRequestId(requestId)) {
    decision.error = '请求标识格式无效，请刷新页面后重试。'
    return
  }
  const refundNo = detail.value.refundNo
  await sendDecision({ refundNo, action, requestId, reason, username: adminSession.username })
}

async function sendDecision(pending) {
  if (decision.submitting || pending.username !== adminSession.username || !adminSession.token) return
  const { refundNo, action, requestId, reason } = pending
  const requestIdRef = action === 'approve' ? approveRequestId : rejectRequestId
  rememberPending(pending)
  decision.submitting = true
  try {
    const payload = reason ? { requestId, reason } : { requestId }
    const data = action === 'approve'
      ? await approveRefund(refundNo, payload, adminSession.token)
      : await rejectRefund(refundNo, payload, adminSession.token)
    rememberPending(null)
    result.value = { action, data, recovered: false }
    requestIdRef.value = newRequestId(action === 'approve' ? 'm22-approve' : 'm22-reject')
    decision.mode = ''
    decision.reason = ''
    decision.confirm = false
    await Promise.all([loadDetail(refundNo, { quiet: true }), loadTasks()])
    search()
  } catch (error) {
    await handleDecisionError(error, action, requestIdRef)
  } finally {
    decision.submitting = false
  }
}

function retryDecision() {
  if (retryReady.value && pendingDecision.value) return sendDecision(pendingDecision.value)
}

async function loadTasks() {
  if (!adminSession.token || tasksLoading.value) return
  tasksLoading.value = true
  tasksError.value = ''
  try {
    const data = await fetchRefundTasks({ state: tasksState.value, limit: '50' }, adminSession.token)
    tasks.value = data.items
    tasksTotal.value = data.total
  } catch (error) {
    tasksError.value = error
  } finally {
    tasksLoading.value = false
  }
}

function refreshAll() {
  search()
  loadTasks()
  if (selectedNo.value) loadDetail(selectedNo.value, { quiet: true })
}

function resetAll() {
  items.value = []
  total.value = 0
  listLoaded.value = false
  listError.value = ''
  selectedNo.value = ''
  detail.value = null
  detailError.value = ''
  result.value = null
  decision.mode = ''
  decision.error = null
  pendingDecision.value = null
  retryReady.value = false
  tasks.value = []
  tasksTotal.value = 0
}

watch(() => adminSession.token, (token) => {
  if (token) {
    search(true)
    loadTasks()
    restoreDecision()
  } else {
    resetAll()
  }
})

watch(tasksState, () => {
  if (adminSession.token) loadTasks()
})

onMounted(() => {
  if (adminSession.token) {
    search(true)
    loadTasks()
    restoreDecision()
  }
})
</script>

<template>
  <section aria-labelledby="refunds-title">
    <header class="page-header">
      <div>
        <h1 id="refunds-title">退票审核</h1>
        <p>根据申请时刻、成交退票规则和逐票状态审核整单退票。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <AdminAccount hint="退票审核需要管理员登录；批准与驳回都会记录操作者、原因与请求标识。" />

    <template v-if="adminSession.token">
      <form class="panel" @submit.prevent="search(true)">
        <div class="panel-head">
          <div>
            <h2>待审与在办</h2>
            <p>默认只列待审核；按审核请求标识找回时不套用状态与时间条件，不受归属与默认筛选影响。</p>
          </div>
          <button class="secondary" type="button" :disabled="listLoading" @click="refreshAll">刷新列表</button>
        </div>

        <div class="form-grid refund-filters">
          <div class="field">
            <label for="refund-status">申请状态</label>
            <select id="refund-status" v-model="filters.status" :disabled="listLoading">
              <option value="PENDING_REVIEW">待审核</option>
              <option value="APPROVED">已批准（退款中）</option>
              <option value="SUCCEEDED">已退款</option>
              <option value="FAILED">退款失败</option>
              <option value="REJECTED">已驳回</option>
              <option value="ALL">全部</option>
            </select>
          </div>
          <div class="field">
            <label for="refund-from">申请开始（含）</label>
            <input id="refund-from" v-model="filters.from" type="datetime-local" :disabled="listLoading" />
          </div>
          <div class="field">
            <label for="refund-to">申请结束（不含）</label>
            <input id="refund-to" v-model="filters.to" type="datetime-local" :disabled="listLoading" />
          </div>
          <div class="field">
            <label for="refund-request-id">审核请求标识</label>
            <input id="refund-request-id" v-model="filters.requestId" maxlength="64" spellcheck="false"
              autocomplete="off" placeholder="如 m22-approve-001" :disabled="listLoading" />
            <span class="form-hint">按当前管理员的审核请求标识精确找回，至多 1 条。</span>
          </div>
          <div class="field">
            <label for="refund-limit">每页条数</label>
            <input id="refund-limit" v-model="filters.limit" inputmode="numeric" autocomplete="off"
              placeholder="1–200，默认 50" :disabled="listLoading" />
          </div>
        </div>

        <AdminError v-if="listError" title="退票申请读取失败" :error="listError">
          <button class="secondary" type="button" @click="search()">重试</button>
        </AdminError>

        <div class="form-actions">
          <button type="submit" :disabled="listLoading">{{ listLoading ? '查询中…' : '查询申请' }}</button>
          <button class="secondary" type="button" :disabled="listLoading" @click="resetFilters">重置条件</button>
        </div>
      </form>

      <section class="panel refund-list" aria-labelledby="refund-list-title">
        <div class="panel-head">
          <div>
            <h2 id="refund-list-title">申请列表</h2>
            <p v-if="listLoaded">
              共 {{ total }} 条，当前显示第 {{ offset + 1 }}–{{ offset + items.length }} 条。
            </p>
            <p v-else>尚未查询。</p>
          </div>
          <button class="secondary" type="button" :disabled="listLoading" @click="search()">刷新</button>
        </div>

        <p v-if="listLoading && !items.length" class="empty" role="status">正在读取退票申请…</p>
        <p v-else-if="listLoaded && !items.length" class="empty">没有符合条件的退票申请。</p>
        <div v-else-if="items.length" class="table-wrap">
          <table class="data-table refund-table">
            <thead>
              <tr>
                <th>申请时刻</th><th>申请号 / 订单号</th><th>场次 / 申请人</th>
                <th>张数 / 金额</th><th>策略</th><th>申请状态</th><th>订单状态</th><th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in items" :key="item.refundNo"
                :class="{ selected: selectedNo === item.refundNo }">
                <td class="nowrap">{{ formatDateTime(item.appliedAt) }}</td>
                <td>
                  <code>{{ item.refundNo }}</code>
                  <div><small class="muted">{{ item.orderNo }}</small></div>
                  <div><small class="muted">第 {{ item.attemptNo }} 次申请</small></div>
                </td>
                <td>
                  <div>{{ item.sessionCode }}</div>
                  <div><small class="muted">{{ item.applicant }}</small></div>
                </td>
                <td>
                  <div>{{ item.ticketCount }} 张</div>
                  <div><small class="muted">{{ formatMoney(item.amountFen) }}</small></div>
                </td>
                <td>{{ policyShortLabels[item.policyCode] ?? item.policyCode }}</td>
                <td>
                  <span class="badge" :class="requestStatusClass[item.status] ?? 'is-unknown'">
                    {{ refundStatusLabels[item.status] ?? item.status }}
                  </span>
                </td>
                <td>{{ orderStatusLabels[item.orderStatus] ?? item.orderStatus }}</td>
                <td>
                  <button class="secondary small" type="button" @click="selectItem(item)">查看</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="listLoaded" class="pager">
          <button class="secondary" type="button" :disabled="listLoading || offset === 0"
            @click="changeOffset(-pageLimit)">上一页</button>
          <span>每页 {{ pageLimit }} 条</span>
          <button class="secondary" type="button" :disabled="listLoading || offset + pageLimit >= total"
            @click="changeOffset(pageLimit)">下一页</button>
        </div>
      </section>

      <section v-if="selectedNo" class="panel refund-detail" aria-labelledby="refund-detail-title">
        <div class="panel-head">
          <div>
            <h2 id="refund-detail-title">申请详情</h2>
            <div class="detail-ids">
              <code>{{ selectedNo }}</code>
              <span class="muted">订单 {{ detail?.orderNo ?? '—' }}</span>
            </div>
          </div>
          <button class="secondary" type="button" :disabled="detailLoading"
            @click="refreshDetail">{{ detailLoading ? '刷新中…' : '刷新详情' }}</button>
        </div>

        <div v-if="pendingDecision" class="notice" role="status">
          <p>{{ decision.error || '正在核对本次审核' }}</p>
          <button type="button" :disabled="decision.submitting" @click="recoverDecision">核对原审核</button>
          <button v-if="retryReady" type="button" :disabled="decision.submitting" @click="retryDecision">重试原审核</button>
        </div>

        <AdminError v-if="detailError" title="退票申请详情读取失败" :error="detailError">
          <button class="secondary" type="button" :disabled="detailLoading" @click="retryDetail">重试</button>
        </AdminError>

        <p v-if="detailLoading && !detail" class="empty" role="status">正在读取退票申请详情…</p>

        <template v-if="detail">
          <div class="detail-head">
            <div>
              <span class="badge" :class="statusClass">{{ refundStatusLabels[detail.status] ?? detail.status }}</span>
              <span class="badge subtle">{{ orderStatusLabels[detail.orderStatus] ?? detail.orderStatus }}</span>
              <span class="badge subtle">用票 {{ useStateLabels[detail.useState] ?? detail.useState }}</span>
            </div>
            <div class="muted detail-meta">第 {{ detail.attemptNo }} 次申请 · 申请人 {{ detail.applicant.username }}</div>
          </div>

          <div v-if="refundBanner" class="notice refund-banner" :class="refundBanner.tone">
            <strong>{{ refundBanner.title }}</strong>
            <p v-if="refundBanner.text">{{ refundBanner.text }}</p>
          </div>

          <div v-if="result" class="notice result-note" :class="resultClass">
            <strong>{{ resultTitle }}</strong>
            <p>{{ resultNote }}</p>
            <p class="result-meta">
              申请 {{ result.data?.refundNo }} · 审核人 {{ result.data?.review?.reviewedBy ?? '—' }}
              · {{ result.data?.status ? (refundStatusLabels[result.data.status] ?? result.data.status) : '' }}
            </p>
          </div>

          <section class="eligibility" aria-labelledby="basis-title">
            <h3 id="basis-title">资格依据（按申请时刻判定）</h3>
            <p class="muted">审核不再按当前时钟或当前配置重判；以下三项为本次审核的可核对依据。</p>
            <ul class="basis-list">
              <li v-for="row in basis" :key="row.key" :class="`is-${row.state}`">
                <span class="basis-mark" aria-hidden="true"></span>
                <div>
                  <strong>{{ row.title }}</strong>
                  <p>{{ row.text }}</p>
                  <p class="basis-note">{{ row.note }}</p>
                </div>
              </li>
            </ul>
          </section>

          <section class="amount" aria-labelledby="amount-title">
            <h3 id="amount-title">金额与场次快照</h3>
            <dl class="refund-grid">
              <div><dt>成交单价</dt><dd>{{ formatMoney(detail.amount.unitPriceFen) }}</dd></div>
              <div><dt>购票数量</dt><dd>{{ detail.amount.quantity }} 张</dd></div>
              <div><dt>订单应付</dt><dd>{{ formatMoney(detail.amount.totalPriceFen) }}</dd></div>
              <div><dt>退款金额</dt><dd class="money">{{ formatMoney(detail.amount.refundAmountFen) }}</dd></div>
              <div><dt>场次编号</dt><dd>{{ detail.session.sessionCode }}</dd></div>
              <div><dt>入园时段</dt><dd>{{ formatDateTime(detail.session.startsAt) }} 至 {{ formatDateTime(detail.session.endsAt) }}</dd></div>
              <div class="wide"><dt>场次票额</dt>
                <dd>可用 {{ detail.session.quota.available }} · 预留 {{ detail.session.quota.reserved }}
                  · 已售 {{ detail.session.quota.sold }} · 上限 {{ detail.session.quota.capacity }}</dd>
              </div>
              <div class="wide" v-if="detail.applyReason"><dt>申请原因</dt><dd>{{ detail.applyReason }}</dd></div>
            </dl>
          </section>

          <section aria-labelledby="tickets-title">
            <h3 id="tickets-title">逐票明细</h3>
            <p class="muted">{{ ticketSummary }}</p>
            <div class="table-wrap">
              <table class="data-table">
                <thead><tr><th>序号</th><th>票码</th><th>状态</th></tr></thead>
                <tbody>
                  <tr v-for="ticket in detail.tickets" :key="ticket.ticketCode">
                    <td>第 {{ ticket.ordinal }} 张</td>
                    <td><code>{{ ticket.ticketCode }}</code></td>
                    <td>
                      <span class="badge" :class="ticket.status === 'UNUSED' ? 'is-refunded' : (ticket.status === 'USED' ? 'is-review' : 'is-neutral')">
                        {{ ticketStatusLabels[ticket.status] ?? ticket.status }}
                      </span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>

          <section class="timeline-section" aria-labelledby="timeline-title">
            <h3 id="timeline-title">处理时间线</h3>
            <ol class="timeline">
              <li v-for="step in timeline" :key="step.key" :class="`is-${step.state}`">
                <span class="timeline-dot" aria-hidden="true"></span>
                <div>
                  <div class="timeline-head">
                    <strong>{{ step.title }}</strong>
                    <time v-if="step.at" :datetime="step.at">{{ formatDateTime(step.at) }}</time>
                  </div>
                  <p v-for="(line, index) in step.lines" :key="index">{{ line }}</p>
                </div>
              </li>
            </ol>
          </section>

          <section class="review-box" aria-labelledby="review-title">
            <h3 id="review-title">审核操作</h3>

            <AdminError v-if="decision.error && !pendingDecision" title="无法提交审核" :error="decision.error" />

            <template v-if="canReview && !pendingDecision">
              <div v-if="!decision.mode" class="review-actions">
                <button type="button" :disabled="detailLoading" @click="startDecision('approve')">批准退票</button>
                <button class="secondary" type="button" :disabled="detailLoading" @click="startDecision('reject')">驳回申请</button>
                <p class="form-hint">
                  批准后开始办理退款。驳回后订单恢复为已支付，电子票解除冻结。
                </p>
              </div>

              <form v-else @submit.prevent="submitDecision">
                <p class="decision-summary" v-if="decision.mode === 'approve'">
                  退款金额为 {{ formatMoney(detail.amount.refundAmountFen) }}。
                  退款成功后，{{ detail.amount.quantity }} 张电子票作废并回补票额。
                </p>
                <p class="decision-summary" v-else>
                  驳回后订单恢复为已支付，游客可以重新申请。
                </p>

                <div class="field">
                  <label :for="`decision-reason-${decision.mode}`">
                    {{ decision.mode === 'approve' ? '审核备注（可选，最多 255 字）' : '驳回原因（必填，1–255 字）' }}
                  </label>
                  <textarea :id="`decision-reason-${decision.mode}`" v-model="decision.reason" rows="3"
                    maxlength="255" :disabled="decision.submitting"
                    :required="decision.mode === 'reject'"
                    :placeholder="decision.mode === 'approve' ? '如：已核对成交规则及票状态' : '请填写本次驳回原因'" />
                </div>

                <label v-if="decision.mode === 'approve'" class="checkbox-field">
                  <input v-model="decision.confirm" type="checkbox" :disabled="decision.submitting" />
                  我已核对资格依据与逐票状态，确认批准本次整单退票
                </label>

                <p class="request-line">
                  请求标识 <code>{{ activeRequestId }}</code>
                  <span class="muted">— 超时或响应丢失时保留此标识重试，不会重复处理。</span>
                </p>

                <div class="form-actions">
                  <button type="submit" :disabled="decision.submitting">
                    {{ decision.submitting
                      ? '提交中…'
                      : (decision.mode === 'approve' ? '确认批准' : '确认驳回') }}
                  </button>
                  <button class="secondary" type="button" :disabled="decision.submitting" @click="cancelDecision">取消</button>
                </div>
              </form>
            </template>

            <p v-else-if="!pendingDecision" class="settled-note">
              该申请已处理完毕（{{ refundStatusLabels[detail.status] ?? detail.status }}），不再提供批准或驳回操作。
              <template v-if="detail.status === 'APPROVED'">退款由后台任务执行，可刷新详情或在下方退款任务中查看续跑状态。</template>
            </p>
          </section>
        </template>
      </section>

      <section class="panel refund-tasks" aria-labelledby="refund-tasks-title">
        <div class="panel-head">
          <div>
            <h2 id="refund-tasks-title">退款任务</h2>
            <p>只读展示退款处理状态；退款由后台扫描器执行，本区不自动轮询，请手动刷新。</p>
          </div>
          <div class="task-actions">
            <select v-model="tasksState" :disabled="tasksLoading" aria-label="退款任务状态筛选">
              <option value="REFUNDING">可续跑</option>
              <option value="FAILED">失败</option>
              <option value="SETTLED">已完成</option>
              <option value="ALL">全部</option>
            </select>
            <button class="secondary" type="button" :disabled="tasksLoading" @click="loadTasks">
              {{ tasksLoading ? '刷新中…' : '刷新任务' }}
            </button>
          </div>
        </div>

        <AdminError v-if="tasksError" title="退款任务读取失败" :error="tasksError">
          <button class="secondary" type="button" @click="loadTasks">重试</button>
        </AdminError>

        <p v-if="tasksLoading && !tasks.length" class="empty" role="status">正在读取退款任务…</p>
        <p v-else-if="!tasks.length" class="empty">没有符合条件的退款任务。</p>
        <div v-else class="table-wrap">
          <table class="data-table task-table">
            <thead>
              <tr><th>退款申请号 / 订单号</th><th>订单状态</th><th>申请状态</th><th>处理状态</th>
                <th>尝试</th><th>最后尝试</th><th>失败码</th><th>可续跑</th></tr>
            </thead>
            <tbody>
              <tr v-for="task in tasks" :key="task.refundNo">
                <td>
                  <code>{{ task.refundNo }}</code>
                  <div><small class="muted">{{ task.orderNo }}</small></div>
                </td>
                <td>{{ orderStatusLabels[task.orderStatus] ?? task.orderStatus }}</td>
                <td>{{ refundStatusLabels[task.status] ?? task.status }}</td>
                <td>{{ processingLabels[task.processing.state] ?? task.processing.state }}</td>
                <td>{{ task.processing.attemptCount }} 次</td>
                <td class="nowrap">{{ task.processing.lastAttemptAt ? formatDateTime(task.processing.lastAttemptAt) : '—' }}</td>
                <td>{{ task.processing.lastErrorCode ?? '—' }}</td>
                <td>
                  <span class="badge" :class="task.processing.resumable ? 'is-review' : 'is-refunded'">
                    {{ task.processing.resumable ? '是' : '否' }}
                  </span>
                </td>
              </tr>
            </tbody>
          </table>
          <p class="muted task-total">共 {{ tasksTotal }} 条。</p>
        </div>
      </section>
    </template>
  </section>
</template>

<style scoped>
.refund-filters { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.refund-list { margin-top: 16px; }
.refund-table { min-width: 1020px; }
.refund-table th { white-space: nowrap; }
.refund-table tr.selected td { background: #f0f7ee; }
.nowrap { white-space: nowrap; }
.muted { color: #4e6558; }
.badge {
  display: inline-block; padding: 3px 9px; border-radius: 6px;
  font-size: 13px; font-weight: 650; white-space: nowrap;
  background: #eef1ee; color: #43564b;
}
.badge + .badge { margin-left: 6px; }
.badge.subtle { background: #f1f4f1; color: #56695c; }
.badge.is-neutral { background: #e4e9e5; color: #34473b; }
.badge.is-review { background: #f3ebd0; color: #624a16; }
.badge.is-refunding { background: #dde8f0; color: #1d3f5a; }
.badge.is-refunded { background: #dcecdd; color: #1d4936; }
.badge.is-failed { background: #fbe4dc; color: #8a2f18; }
.badge.is-rejected { background: #f6e3e0; color: #7a2f24; }
.badge.is-unknown { background: #fbe4dc; color: #8a2f18; }
.refund-detail { margin-top: 16px; }
.detail-ids { display: flex; flex-wrap: wrap; gap: 4px 12px; margin-top: 6px; font-size: 13px; }
.detail-ids code { overflow-wrap: anywhere; }
.detail-head {
  display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between;
  gap: 10px; padding: 12px 0 0;
}
.detail-meta { font-size: 13px; }
.refund-banner { margin-top: 14px; }
.refund-banner.warn { border-color: #ecd3b4; background: #fdf6ea; color: #7c4a12; }
.refund-banner.done { border-color: #cfe0c5; background: #f2f8ec; color: #2d4a24; }
.result-note { margin-top: 14px; }
.result-note.warn { border-color: #ecd3b4; background: #fdf6ea; color: #7c4a12; }
.result-note.success { border-color: #cfe0c5; background: #f2f8ec; color: #2d4a24; }
.result-note .result-meta { color: #43564b; font-size: 13px; }
.eligibility { margin-top: 18px; padding-top: 16px; border-top: 1px solid #e3ebe5; }
.eligibility h3, .amount h3, .review-box h3, .timeline-section h3 { margin: 0; font-size: 16px; }
.eligibility > p, .amount > p { margin-top: 5px; font-size: 13px; line-height: 1.6; }
.basis-list { list-style: none; margin: 12px 0 0; padding: 0; display: grid; gap: 10px; }
.basis-list li {
  display: flex; gap: 11px; padding: 12px 14px; border-radius: 10px;
  border: 1px solid #e2e9e3; border-left: 4px solid #b5cabc; background: #fbfcfb;
}
.basis-list li.is-ok { border-left-color: #4c8a5c; background: #f4f9f1; }
.basis-list li.is-bad { border-left-color: #b5533c; background: #fff7f3; }
.basis-list li.is-warn { border-left-color: #b98a34; background: #fdf9ee; }
.basis-mark {
  width: 10px; height: 10px; margin-top: 5px; border-radius: 50%; flex-shrink: 0;
  background: #b5cabc;
}
.basis-list li.is-ok .basis-mark { background: #4c8a5c; }
.basis-list li.is-bad .basis-mark { background: #b5533c; }
.basis-list li.is-warn .basis-mark { background: #b98a34; }
.basis-list strong { font-size: 14px; }
.basis-list p { margin-top: 4px; font-size: 14px; line-height: 1.6; overflow-wrap: anywhere; }
.basis-list .basis-note { color: #4e6558; font-size: 13px; }
.amount { margin-top: 18px; padding-top: 16px; border-top: 1px solid #e3ebe5; }
.refund-grid {
  display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px 20px;
  margin: 12px 0 0; padding: 14px 16px; background: #f2f6f2; border-radius: 10px;
}
.refund-grid dt { color: #4e6558; font-size: 13px; }
.refund-grid dd { margin-top: 3px; font-weight: 650; line-height: 1.5; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
.refund-grid .wide { grid-column: 1 / -1; }
.refund-grid .money { color: #1d4936; font-size: 18px; }
.timeline-section { margin-top: 18px; padding-top: 16px; border-top: 1px solid #e3ebe5; }
.timeline { list-style: none; margin: 12px 0 0; padding: 0; display: grid; gap: 12px; }
.timeline li { position: relative; padding-left: 24px; }
.timeline li::before {
  content: ''; position: absolute; left: 5px; top: 4px; bottom: -14px; width: 1px; background: #dce6df;
}
.timeline li:last-child::before { display: none; }
.timeline-dot {
  position: absolute; left: 0; top: 4px; width: 11px; height: 11px; border-radius: 50%;
  background: #c3d1c6; border: 2px solid #fcfdfc;
}
.timeline li.is-done .timeline-dot { background: #4c8a5c; }
.timeline li.is-current .timeline-dot { background: #b98a34; box-shadow: 0 0 0 3px #f6ecd4; }
.timeline li.is-error .timeline-dot { background: #b5533c; }
.timeline li.is-rejected .timeline-dot { background: #b5533c; }
.timeline li.is-pending .timeline-dot { background: #c3d1c6; }
.timeline-head { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 8px; }
.timeline-head strong { font-size: 14px; }
.timeline-head time { color: #4e6558; font-size: 13px; }
.timeline li p { margin-top: 3px; color: #3c5849; font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.review-box { margin-top: 18px; padding-top: 16px; border-top: 1px solid #e3ebe5; }
.review-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; margin-top: 12px; }
.review-actions .form-hint { flex: 1 1 260px; }
.decision-summary {
  margin: 12px 0 0; padding: 12px 14px; border: 1px solid #dde4df; border-radius: 10px;
  background: #f7faf7; font-size: 14px; line-height: 1.65;
}
.decision-summary code { overflow-wrap: anywhere; }
.review-box .field { margin-top: 14px; }
.checkbox-field {
  display: flex; gap: 9px; align-items: flex-start; margin-top: 14px;
  font-size: 14px; line-height: 1.55; color: #2c3f34;
}
.checkbox-field input { margin-top: 3px; }
.request-line { margin-top: 12px; color: #3c5849; font-size: 13px; line-height: 1.6; }
.request-line code { overflow-wrap: anywhere; }
.settled-note { margin-top: 10px; color: #4e6558; font-size: 14px; line-height: 1.65; }
.refund-tasks { margin-top: 16px; }
.task-actions { display: flex; flex-shrink: 0; gap: 8px; align-items: center; }
.task-actions .secondary { margin: 0; }
.task-table { min-width: 900px; }
.task-total { margin-top: 10px; font-size: 13px; }
.pager { display: flex; align-items: center; gap: 12px; margin-top: 14px; font-size: 14px; color: #4e6558; }
.pager .secondary { margin: 0; }
@media (max-width: 760px) {
  .refund-filters { grid-template-columns: minmax(0, 1fr); }
  .refund-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
