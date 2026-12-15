<script setup>
import { computed, onUnmounted, reactive, ref } from 'vue'
import AdminAccount from '../components/AdminAccount.vue'
import { adminSession, onAdminSessionExpired } from '../services/admin-session.js'
import { closeReportDay, fetchReport, reportPageSize } from '../api/admin-api.js'

/**
 * M3.2 管理员报表：三种日期口径接入真实统计接口，字段、单位与错误按 docs/M3.2/报表接口.md。
 * - 金额（*Fen）一律换算成「元」保留两位小数；票数用「张」、订单数用「单」。
 * - 数值只来自服务端；契约里「不适用」的 null 显示为「—」，不补 0、不放假值。
 * - AS_OF 已确认时优先展示 recorded 快照，并列出重算差异与未知历史。
 * - 每次查询带递增序号，旧响应一律丢弃，避免慢响应覆盖新条件的结果。
 */

const emit = defineEmits(['open-order'])

const attractionPattern = /^[A-Za-z0-9][A-Za-z0-9-]{0,31}$/
const sessionPattern = /^[A-Z0-9][A-Z0-9-]{0,31}$/i
const orderPattern = /^[A-Za-z0-9_-]{1,64}$/

const modeOptions = [
  { key: 'TRADE', label: '交易发生日', hint: '按事件发生时刻计当日收款、退款、核销' },
  { key: 'VISIT', label: '游玩日期', hint: '按场次开始日期看各场次累计量' },
  { key: 'AS_OF', label: '截至日末', hint: '按北京时间次日 00:00 截点回放，可确认收盘' },
]

const orderStatusLabels = {
  PENDING_PAYMENT: '待支付',
  PAID: '已支付',
  CLOSED: '已关闭',
  REFUND_REVIEWING: '退票审核中',
  REFUNDING: '退款中',
  REFUNDED: '已退款',
}
const closeReasonLabels = { CANCELLED_BY_TOURIST: '游客取消', PAYMENT_TIMEOUT: '支付超时' }
const quotaStatusLabels = { KNOWN: '票额已知', UNKNOWN: '票额未知', NOT_CREATED: '场次未创建' }
const historySourceLabels = { TRANSITION_LOG: '状态流水', DERIVED: '推导', UNKNOWN: '未知来源' }
/** 明细 kind 以服务端返回值为准；未识别的值原样显示，不猜。 */
const kindLabels = {
  ORDER: '下单', ORDER_CREATED: '下单', PAYMENT: '支付', ISSUE: '出票', ISSUED: '出票',
  TICKET_ISSUED: '出票', REFUND: '退款', REDEEM: '核销', REDEEMED: '核销', REDEMPTION: '核销',
  CLOSE: '关单', CLOSED: '关单', ORDER_CLOSED: '关单', VOID: '作废', TICKET_VOIDED: '作废',
  ORDER_STATE: '状态变更', TRANSITION: '状态变更', QUOTA: '票额调整',
}
/** 快照里的待提交写入检查结果按服务端代码展示；未知代码原样输出。 */
const pendingWriterLabels = { VERIFIED_NO_PENDING_WRITER: '已核对，无待提交写入' }

const metricGroups = [
  {
    title: '订单',
    items: [
      { key: 'orderCount', label: '下单订单', unit: '单' },
      { key: 'paymentCount', label: '支付订单', unit: '单' },
    ],
  },
  {
    title: '金额',
    items: [
      { key: 'paidFen', label: '收款', unit: '元' },
      { key: 'refundFen', label: '退款', unit: '元' },
      { key: 'netFen', label: '净额', unit: '元' },
    ],
  },
  {
    title: '票量',
    items: [
      { key: 'issued', label: '出票', unit: '张' },
      { key: 'voided', label: '作废', unit: '张' },
      { key: 'redeemed', label: '核销', unit: '张' },
      { key: 'unused', label: '未使用', unit: '张' },
      { key: 'expiredUnused', label: '到期未用', unit: '张' },
    ],
  },
  {
    title: '票额',
    items: [
      { key: 'capacity', label: '上限', unit: '张' },
      { key: 'available', label: '可用', unit: '张' },
      { key: 'reserved', label: '预留', unit: '张' },
      { key: 'sold', label: '已售', unit: '张' },
    ],
  },
]
const metricMeta = new Map(metricGroups.flatMap((group) => group.items.map((item) => [item.key, item])))

const integerFormat = new Intl.NumberFormat('zh-CN')
const moneyFormat = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
const chinaTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium', hourCycle: 'h23',
})

const pad = (value) => String(value).padStart(2, '0')

function beijingToday() {
  const now = new Date(Date.now() + 8 * 3_600_000)
  return `${now.getUTCFullYear()}-${pad(now.getUTCMonth() + 1)}-${pad(now.getUTCDate())}`
}

/** 校验 YYYY-MM-DD 并返回该北京日 00:00 对应的 UTC 毫秒值；非法返回 null。 */
function parseBeijingDate(value) {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(value)
  if (!match) return null
  const [year, month, day] = [Number(match[1]), Number(match[2]), Number(match[3])]
  if (year < 1900 || year > 2200 || month < 1 || month > 12 || day < 1 || day > 31) return null
  const utcMidnight = Date.UTC(year, month - 1, day)
  const check = new Date(utcMidnight)
  if (check.getUTCFullYear() !== year || check.getUTCMonth() !== month - 1 || check.getUTCDate() !== day) {
    return null
  }
  return utcMidnight
}

const form = reactive({ mode: 'TRADE', date: beijingToday(), attractionCode: '', sessionCode: '' })
const fieldErrors = reactive({ date: '', attractionCode: '', sessionCode: '' })
const report = ref(null)
const loadedConditions = ref(null)
const requestedPage = ref(1)
const page = ref(1)
const loading = ref(false)
const error = ref(null)
const closing = ref(false)
const closeError = ref(null)
const closeNotice = ref('')
const closePending = ref(false)
const orderNumber = ref('')
const orderError = ref('')
let requestSeq = 0
let closeSeq = 0

const isAsOf = computed(() => report.value?.mode === 'AS_OF')
const closeStatus = computed(() => report.value?.closeStatus ?? '')
const confirmed = computed(() => isAsOf.value && closeStatus.value === 'CONFIRMED'
  && !!report.value?.recorded?.summary)
const closeStatusLabel = computed(() => {
  if (closeStatus.value === 'CONFIRMED') return '已确认'
  if (closeStatus.value === 'PROVISIONAL') return '临时（未确认）'
  return '状态未提供'
})

const displaySummary = computed(() => (
  confirmed.value ? report.value.recorded.summary : report.value?.summary
) ?? null)
const displaySessions = computed(() => (
  confirmed.value ? (report.value?.recorded?.sessions ?? []) : (report.value?.sessions ?? [])
))
const visibleMetricGroups = computed(() => metricGroups
  .map((group) => ({
    ...group,
    items: group.items.filter((item) => displaySummary.value?.[item.key] !== null
      && displaySummary.value?.[item.key] !== undefined),
  }))
  .filter((group) => group.items.length > 0))

const orderStateEntries = computed(() => Object.entries(displaySummary.value?.orderStates ?? {})
  .map(([key, count]) => ({ key, label: orderStatusLabels[key] ?? key, count })))
const historyEntries = computed(() => Object.entries(displaySummary.value?.historySources ?? {})
  .map(([key, count]) => ({ key, label: historySourceLabels[key] ?? key, count })))
const unknownHistoryCount = computed(() => (displaySummary.value?.historySources?.UNKNOWN ?? 0))

/** 已确认读数与本次重算的数值差异，只比契约里的数值字段。 */
const driftRows = computed(() => {
  if (!confirmed.value) return []
  const recordedSummary = report.value?.recorded?.summary
  const computedSummary = report.value?.summary
  if (!recordedSummary || !computedSummary) return []
  const rows = []
  for (const [key, meta] of metricMeta) {
    const was = recordedSummary[key]
    const now = computedSummary[key]
    if (typeof was === 'number' && typeof now === 'number' && was !== now) {
      rows.push({ key, label: meta.label, unit: meta.unit, recorded: was, computed: now })
    }
  }
  return rows
})

const details = computed(() => report.value?.details ?? [])
const detailTotal = computed(() => report.value?.detailTotal ?? 0)
const totalPages = computed(() => Math.max(1, Math.ceil(detailTotal.value / reportPageSize)))

const windowText = computed(() => {
  const current = report.value
  if (!current) return ''
  const from = formatTime(current.fromInclusive)
  const to = formatTime(current.cutoffExclusive)
  if (current.mode === 'AS_OF') {
    return to
      ? `业务时刻早于 ${to}（北京时间次日 00:00，恰在截点的事件归次日）`
      : '未提供截点'
  }
  if (current.mode === 'VISIT') {
    return from ? `${from} 起当日开场的场次（按场次开始时刻归属）` : '按场次开始日期归属'
  }
  if (from && to) return `${from} 至 ${to}（左闭右开）`
  return from || to ? `${from || '不限'} 至 ${to || '不限'}` : '未提供统计区间'
})

const pendingWriterText = computed(() => {
  if (!report.value) return '未提供'
  if (!report.value.snapshot) return '确认收盘后记录'
  const value = report.value.snapshot.pendingWriterCheck
  if (typeof value === 'string') return pendingWriterLabels[value] ?? value
  return scalarText(value)
})

/** eventBounds 形如 { 表或事件类型: { minId, maxId, count } }；其它形状按原值展示。 */
const eventBoundsText = computed(() => {
  const bounds = report.value?.snapshot?.eventBounds
  if (bounds === null || bounds === undefined) return '确认收盘后记录'
  if (typeof bounds !== 'object' || Array.isArray(bounds)) return scalarText(bounds)
  const entries = Object.entries(bounds)
  if (!entries.length) return '无可比对事件'
  return entries.map(([key, value]) => {
    if (value && typeof value === 'object' && !Array.isArray(value)
      && Number.isSafeInteger(value.minId) && Number.isSafeInteger(value.maxId)
      && Number.isSafeInteger(value.count)) {
      return `${key} #${value.minId}–#${value.maxId}（${value.count} 条）`
    }
    return `${key}：${scalarText(value)}`
  }).join('；')
})

const historyDriftFlag = computed(() => report.value?.historyDrift ?? null)
const historyDriftText = computed(() => {
  if (historyDriftFlag.value === true) {
    return '服务端比对到历史差异：已确认快照与当前重算的事件范围或读数不同。'
  }
  return scalarText(historyDriftFlag.value)
})

const closeErrorHint = computed(() => {
  const problem = closeError.value
  if (!problem) return ''
  if (problem.code === 'REPORT_DAY_OPEN') {
    return '该日尚未结束：确认收盘要等北京时间次日 00:00 之后，当前可先查看「临时」读数。'
  }
  if (problem.code === 'REPORT_WRITERS_PENDING') {
    return '仍有相关业务写入尚未提交。等写入提交后点「刷新」重新取数，再确认收盘。'
  }
  return ''
})

const conditionsDirty = computed(() => {
  const loaded = loadedConditions.value
  if (!loaded) return false
  return form.mode !== loaded.mode
    || form.date !== loaded.date
    || form.attractionCode.trim().toUpperCase() !== loaded.attractionCode
    || form.sessionCode.trim().toUpperCase() !== (loaded.sessionCode || '')
})

function formatTime(value) {
  if (typeof value !== 'string') return ''
  const parsed = Date.parse(value)
  return Number.isFinite(parsed) ? chinaTime.format(parsed) : ''
}

function formatMetric(value, unit) {
  if (value === null || value === undefined) return '—'
  return unit === '元' ? `${moneyFormat.format(value / 100)} 元` : `${integerFormat.format(value)} ${unit}`
}

function metricText(item, summary) {
  const value = summary?.[item.key]
  if (value === null || value === undefined) return '—'
  return item.unit === '元' ? moneyFormat.format(value / 100) : integerFormat.format(value)
}

function moneyText(fen) {
  return typeof fen === 'number' && Number.isSafeInteger(fen) ? moneyFormat.format(fen / 100) : '—'
}

function kindLabel(kind) {
  return kindLabels[kind] ?? kind
}

/** status 字段随 kind 变化：关单原因、订单状态或票额事件类型，未知值原样展示。 */
function orderStatusLabel(status) {
  if (!status) return '—'
  return orderStatusLabels[status] ?? closeReasonLabels[status] ?? status
}

function historySourceLabel(source) {
  return source ? (historySourceLabels[source] ?? source) : '—'
}

function scalarText(value) {
  if (value === null || value === undefined) return '未提供'
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (typeof value === 'object') {
    if (Array.isArray(value)) return value.map((item) => scalarText(item)).join('；')
    const entries = Object.entries(value)
    if (!entries.length) return '无'
    return entries.map(([key, item]) => `${key}：${scalarText(item)}`).join('；')
  }
  return String(value)
}

function modeLabel(key) {
  return modeOptions.find((item) => item.key === key)?.label ?? key
}

async function load(target, pageArg = 1) {
  if (!adminSession.token) return
  const token = adminSession.token
  const seq = ++requestSeq
  const requested = { ...target }
  loading.value = true
  error.value = null
  closeError.value = null
  closeNotice.value = ''
  closePending.value = false
  report.value = null
  loadedConditions.value = requested
  requestedPage.value = pageArg
  try {
    const data = await fetchReport({ ...requested, page: pageArg }, token)
    if (seq !== requestSeq || adminSession.token !== token) return
    report.value = data
    page.value = pageArg
  } catch (problem) {
    if (seq !== requestSeq || adminSession.token !== token) return
    error.value = problem
  } finally {
    if (seq === requestSeq) loading.value = false
  }
}

function clearError(key) {
  fieldErrors[key] = ''
}

function validate() {
  fieldErrors.date = ''
  fieldErrors.attractionCode = ''
  fieldErrors.sessionCode = ''
  let ok = true

  if (!form.date) {
    fieldErrors.date = '请选择北京日期。'
    ok = false
  } else if (parseBeijingDate(form.date) === null) {
    fieldErrors.date = '日期无效，请选择真实存在的日期（格式 YYYY-MM-DD）。'
    ok = false
  }

  const attraction = form.attractionCode.trim().toUpperCase()
  if (!attraction) {
    fieldErrors.attractionCode = '请输入景点编号，例如 M31A。'
    ok = false
  } else if (!attractionPattern.test(attraction)) {
    fieldErrors.attractionCode = '景点编号为 1–32 位字母、数字或连字符，且以字母或数字开头。'
    ok = false
  }

  const session = form.sessionCode.trim().toUpperCase()
  if (session && !sessionPattern.test(session)) {
    fieldErrors.sessionCode = '场次编号为 1–32 位字母、数字或连字符，且以字母或数字开头，例如 M31-AM-001。'
    ok = false
  }

  if (!ok) return null
  form.attractionCode = attraction
  form.sessionCode = session
  return { mode: form.mode, date: form.date, attractionCode: attraction, sessionCode: session }
}

function submitQuery() {
  const conditions = validate()
  if (!conditions) return
  load(conditions, 1)
}

function retryQuery() {
  const loaded = loadedConditions.value
  if (!loaded) return
  load(loaded, requestedPage.value)
}

function goPage(target) {
  if (!loadedConditions.value || loading.value) return
  const next = Math.min(Math.max(1, target), totalPages.value)
  if (next === page.value) return
  load(loadedConditions.value, next)
}

function selectMode(key) {
  form.mode = key
  closeError.value = null
  closeNotice.value = ''
}

async function confirmClose() {
  const loaded = loadedConditions.value
  if (!loaded || closing.value || loading.value) return
  const token = adminSession.token
  const seq = ++closeSeq
  closing.value = true
  closeError.value = null
  closeNotice.value = ''
  closePending.value = true
  try {
    const data = await closeReportDay({
      date: loaded.date,
      attractionCode: loaded.attractionCode,
      sessionCode: loaded.sessionCode,
    }, token)
    if (seq !== closeSeq || adminSession.token !== token) return
    report.value = data
    page.value = 1
    requestedPage.value = 1
    closeNotice.value = data.closeStatus === 'CONFIRMED'
      ? `已确认 ${data.date} 的收盘快照，页面优先展示已确认读数。`
      : '收盘确认已返回，但状态仍不是「已确认」，请刷新后核对。'
  } catch (problem) {
    if (seq !== closeSeq || adminSession.token !== token) return
    closeError.value = problem
  } finally {
    if (seq === closeSeq) {
      closing.value = false
      closePending.value = false
    }
  }
}

function openOrder(orderNo) {
  if (typeof orderNo !== 'string' || !orderPattern.test(orderNo)) return
  emit('open-order', orderNo)
}

function jumpToOrder() {
  const requested = orderNumber.value.trim()
  if (!requested) {
    orderError.value = '请输入要转查的订单号。'
    return
  }
  if (!orderPattern.test(requested)) {
    orderError.value = '订单号为 1–64 位字母、数字、下划线或连字符。'
    return
  }
  orderError.value = ''
  emit('open-order', requested)
}

const stopExpiryListener = onAdminSessionExpired(() => {
  requestSeq += 1
  closeSeq += 1
  report.value = null
  loadedConditions.value = null
  error.value = null
  closeError.value = null
  closeNotice.value = ''
  closePending.value = false
  loading.value = false
  closing.value = false
})

onUnmounted(stopExpiryListener)
</script>

<template>
  <section aria-labelledby="reports-title">
    <header class="page-header">
      <div>
        <h1 id="reports-title">报表核对</h1>
        <p>按交易发生日、游玩日期、截至日末三种口径查看真实统计，并从明细行转查订单。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <AdminAccount hint="报表需要管理员登录；统计值全部来自服务端，页面不生成占位数字。" />

    <template v-if="adminSession.token">
      <div class="report-tabs" role="tablist" aria-label="日期口径">
        <button v-for="option in modeOptions" :id="`report-tab-${option.key}`" :key="option.key"
          class="report-tab" :class="{ 'is-active': form.mode === option.key }" type="button" role="tab"
          :aria-selected="form.mode === option.key" aria-controls="report-panel"
          @click="selectMode(option.key)">
          <span class="tab-label">{{ option.label }}</span>
          <span class="tab-hint">{{ option.hint }}</span>
        </button>
      </div>

      <form id="report-panel" class="search report-search" role="tabpanel"
        :aria-labelledby="`report-tab-${form.mode}`" novalidate @submit.prevent="submitQuery">
        <div class="field">
          <label for="report-date">北京日期</label>
          <input id="report-date" v-model="form.date" type="date"
            :aria-invalid="!!fieldErrors.date"
            :aria-describedby="fieldErrors.date ? 'report-date-error' : undefined"
            @input="clearError('date')" />
          <p v-if="fieldErrors.date" id="report-date-error" class="field-error" role="alert">{{ fieldErrors.date }}</p>
        </div>
        <div class="field">
          <label for="report-attraction">景点编号</label>
          <input id="report-attraction" v-model="form.attractionCode" maxlength="32" spellcheck="false"
            autocomplete="off" placeholder="如 M31A"
            :aria-invalid="!!fieldErrors.attractionCode"
            :aria-describedby="fieldErrors.attractionCode ? 'report-attraction-error' : undefined"
            @input="clearError('attractionCode')" />
          <p v-if="fieldErrors.attractionCode" id="report-attraction-error" class="field-error" role="alert">
            {{ fieldErrors.attractionCode }}
          </p>
        </div>
        <div class="field">
          <label for="report-session">场次编号（可选）</label>
          <input id="report-session" v-model="form.sessionCode" maxlength="32" spellcheck="false"
            autocomplete="off" placeholder="如 M31-AM-001，留空为全部场次"
            :aria-invalid="!!fieldErrors.sessionCode"
            :aria-describedby="fieldErrors.sessionCode ? 'report-session-error' : undefined"
            @input="clearError('sessionCode')" />
          <p v-if="fieldErrors.sessionCode" id="report-session-error" class="field-error" role="alert">
            {{ fieldErrors.sessionCode }}
          </p>
        </div>
        <button type="submit">{{ loading ? '查询中…' : '查询报表' }}</button>
      </form>

      <div class="report-body" :aria-busy="loading">
        <p v-if="loading" class="message" role="status">正在读取报表…</p>

        <div v-else-if="error" class="message error" role="alert">
          <strong>未能读取报表</strong>
          <p>{{ error.message }}</p>
          <p v-if="error.status" class="error-meta">
            HTTP {{ error.status }}<template v-if="error.code"> · {{ error.code }}</template>
          </p>
          <button class="secondary" type="button" @click="retryQuery">重试</button>
        </div>

        <template v-else-if="report">
          <p class="report-echo">
            已查询：{{ modeLabel(report.mode) }} · 北京日期 {{ report.date }} · 景点 {{ report.attractionCode }}
            · 场次 {{ report.sessionCode || '全部场次' }}
          </p>
          <p v-if="conditionsDirty" class="notice warn dirty-hint" role="status">
            条件已修改，下面是上一次查询的结果；点「查询报表」更新。
          </p>

          <section v-if="isAsOf" class="panel close-panel" aria-labelledby="close-title">
            <div class="panel-head">
              <div>
                <h2 id="close-title">收盘确认</h2>
                <p>确认后保存为已确认快照；重复确认返回 200 并保留原读数。</p>
              </div>
              <span class="close-status" :class="confirmed ? 'is-confirmed' : 'is-provisional'">
                {{ closeStatusLabel }}
              </span>
            </div>
            <dl class="close-facts">
              <div><dt>统计区间</dt><dd>{{ windowText }}</dd></div>
              <div><dt>截点 asOf</dt><dd>{{ formatTime(report.asOf) || '—' }}</dd></div>
              <div><dt>快照计算时间</dt><dd>{{ formatTime(report.snapshot?.computedAt) || '—' }}</dd></div>
              <div><dt>待提交写入</dt><dd>{{ pendingWriterText }}</dd></div>
              <div class="close-wide"><dt>事件边界</dt><dd>{{ eventBoundsText }}</dd></div>
            </dl>
            <div class="close-actions">
              <button type="button" :disabled="closing || loading" @click="confirmClose">
                {{ closing ? '确认中…' : (closeStatus === 'CONFIRMED' ? '重新确认（保留原读数）' : '确认收盘') }}
              </button>
              <button class="secondary" type="button" :disabled="loading || closing" @click="retryQuery">刷新读数</button>
            </div>
            <p v-if="closeNotice" class="notice success close-notice" role="status">{{ closeNotice }}</p>
            <div v-if="closeError" class="notice error close-notice" role="alert">
              <strong>收盘确认未完成</strong>
              <p>{{ closeError.message }}</p>
              <p v-if="closeErrorHint">{{ closeErrorHint }}</p>
              <p class="error-meta">
                HTTP {{ closeError.status }}<template v-if="closeError.code"> · {{ closeError.code }}</template>
              </p>
              <button class="secondary" type="button" :disabled="closing" @click="confirmClose">重试确认</button>
            </div>
            <p v-if="closePending" class="close-hint">确认请求尚未返回，请稍候。</p>
          </section>

          <div v-if="!report.hasData" class="notice empty-reason" role="status">
            <strong>该筛选条件下没有业务数据</strong>
            <p>
              服务端按 {{ modeLabel(report.mode) }} 口径没有找到 {{ report.date }} · {{ report.attractionCode }}
              <template v-if="report.sessionCode"> · {{ report.sessionCode }}</template>
              的下单、支付、出票、退款或核销记录，也没有适用的场次。这里不显示 0 值汇总，请核对日期与景点编号。
            </p>
          </div>

          <template v-else>
            <section class="panel summary-panel" aria-labelledby="summary-title">
              <div class="panel-head">
                <div>
                  <h2 id="summary-title">{{ confirmed ? '汇总（已确认收盘快照）' : '汇总（本次计算）' }}</h2>
                  <p v-if="confirmed">优先展示已确认读数；「重算差异」列出本次重算与已确认快照不同的指标。</p>
                  <p v-else>同一筛选范围的合计；契约中不适用的指标显示为「—」。</p>
                </div>
              </div>

              <div v-for="group in visibleMetricGroups" :key="group.title" class="metric-group">
                <h3>{{ group.title }}</h3>
                <ul class="metric-cards">
                  <li v-for="item in group.items" :key="item.key" class="metric-card">
                    <span class="metric-label">{{ item.label }}</span>
                    <span class="metric-value">{{ metricText(item, displaySummary) }}<small>{{ item.unit }}</small></span>
                  </li>
                </ul>
              </div>

              <div v-if="orderStateEntries.length || historyEntries.length" class="distribution-grid">
                <section v-if="orderStateEntries.length" class="distribution">
                  <h3>订单状态分布</h3>
                  <ul>
                    <li v-for="entry in orderStateEntries" :key="entry.key">
                      <span>{{ entry.label }}</span><strong>{{ entry.count }} 单</strong>
                    </li>
                  </ul>
                </section>
                <section v-if="historyEntries.length" class="distribution">
                  <h3>历史来源</h3>
                  <ul>
                    <li v-for="entry in historyEntries" :key="entry.key"
                      :class="{ 'is-unknown': entry.key === 'UNKNOWN' }">
                      <span>{{ entry.label }}</span><strong>{{ entry.count }} 条</strong>
                    </li>
                  </ul>
                  <p v-if="unknownHistoryCount" class="history-warning">
                    有 {{ unknownHistoryCount }} 条历史来源未知（UNKNOWN）的记录，是从现有数据推导而非状态流水，
                    相关数量仅供参考，建议对照订单查询核实。
                  </p>
                </section>
              </div>

              <div v-if="confirmed" class="drift-block">
                <h3>重算差异（已确认读数 vs 本次重算）</h3>
                <ul v-if="driftRows.length">
                  <li v-for="row in driftRows" :key="row.key">
                    {{ row.label }}：已确认 <strong>{{ formatMetric(row.recorded, row.unit) }}</strong>，
                    本次重算 <strong class="is-diff">{{ formatMetric(row.computed, row.unit) }}</strong>
                  </li>
                </ul>
                <p v-else class="drift-note">可比的数值指标与已确认读数一致。</p>
              </div>

              <p v-if="historyDriftFlag !== null && historyDriftFlag !== false" class="drift-note">
                {{ historyDriftText }}
              </p>
            </section>

            <section v-if="displaySessions.length" class="panel sessions-panel" aria-labelledby="sessions-title">
              <div class="panel-head">
                <div>
                  <h2 id="sessions-title">场次</h2>
                  <p>票额状态取契约字段 quotaStatus；未知或未创建的场次不显示 0 票额。</p>
                </div>
              </div>
              <div class="table-wrap" role="region" tabindex="0" aria-label="场次汇总（表格可横向滚动）">
                <table class="data-table sessions-table">
                  <caption>按场次拆分的汇总（{{ displaySessions.length }} 个场次）</caption>
                  <thead>
                    <tr>
                      <th scope="col">场次编号</th>
                      <th scope="col">时段</th>
                      <th scope="col">票额状态</th>
                      <th scope="col">订单</th>
                      <th scope="col">收款（元）</th>
                      <th scope="col">退款（元）</th>
                      <th scope="col">净额（元）</th>
                      <th scope="col">出票</th>
                      <th scope="col">作废</th>
                      <th scope="col">核销</th>
                      <th scope="col">上限</th>
                      <th scope="col">可用</th>
                      <th scope="col">预留</th>
                      <th scope="col">已售</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="session in displaySessions" :key="session.sessionCode">
                      <th scope="row"><code>{{ session.sessionCode }}</code></th>
                      <td class="nowrap">{{ formatTime(session.startsAt) || '—' }} 至 {{ formatTime(session.endsAt) || '—' }}</td>
                      <td>
                        <span class="quota-tag" :class="`is-${String(session.quotaStatus || 'unknown').toLowerCase()}`">
                          {{ quotaStatusLabels[session.quotaStatus] ?? (session.quotaStatus || '未提供') }}
                        </span>
                      </td>
                      <td>{{ metricText({ key: 'orderCount', unit: '单' }, session.summary) }}</td>
                      <td>{{ moneyText(session.summary?.paidFen) }}</td>
                      <td>{{ moneyText(session.summary?.refundFen) }}</td>
                      <td>{{ moneyText(session.summary?.netFen) }}</td>
                      <td>{{ metricText({ key: 'issued', unit: '张' }, session.summary) }}</td>
                      <td>{{ metricText({ key: 'voided', unit: '张' }, session.summary) }}</td>
                      <td>{{ metricText({ key: 'redeemed', unit: '张' }, session.summary) }}</td>
                      <td>{{ metricText({ key: 'capacity', unit: '张' }, session.summary) }}</td>
                      <td>{{ metricText({ key: 'available', unit: '张' }, session.summary) }}</td>
                      <td>{{ metricText({ key: 'reserved', unit: '张' }, session.summary) }}</td>
                      <td>{{ metricText({ key: 'sold', unit: '张' }, session.summary) }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </section>

            <section class="panel details-panel" aria-labelledby="details-title">
              <div class="panel-head">
                <div>
                  <h2 id="details-title">明细</h2>
                  <p>点订单号转到「订单查询」核对具体订单、支付、出票与票状态。</p>
                </div>
                <span class="pending-badge">共 {{ detailTotal }} 行</span>
              </div>

              <p v-if="!details.length" class="empty">
                当前筛选在本页没有明细行<template v-if="detailTotal">（共 {{ detailTotal }} 行，请翻页）</template>。
              </p>
              <div v-else class="table-wrap" role="region" tabindex="0" aria-label="报表明细（表格可横向滚动）">
                <table class="data-table details-table">
                  <caption>第 {{ page }} / {{ totalPages }} 页，每页 {{ reportPageSize }} 行</caption>
                  <thead>
                    <tr>
                      <th scope="col">类型</th>
                      <th scope="col">发生时间</th>
                      <th scope="col">订单号</th>
                      <th scope="col">场次</th>
                      <th scope="col">凭据 / 参考编号</th>
                      <th scope="col">金额（元）</th>
                      <th scope="col">张数</th>
                      <th scope="col">状态</th>
                      <th scope="col">历史来源</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(detail, index) in details"
                      :key="`${detail.kind}-${detail.orderNo}-${detail.reference || ''}-${index}`"
                      :class="{ 'is-unknown-history': detail.historySource === 'UNKNOWN' }">
                      <td><span class="kind-tag" :title="detail.kind">{{ kindLabel(detail.kind) }}</span></td>
                      <td class="nowrap">{{ formatTime(detail.occurredAt) || '—' }}</td>
                      <td>
                        <button v-if="typeof detail.orderNo === 'string' && orderPattern.test(detail.orderNo)"
                          type="button" class="link-button" @click="openOrder(detail.orderNo)">{{ detail.orderNo }}</button>
                        <span v-else-if="detail.orderNo">{{ detail.orderNo }}</span>
                        <span v-else>—</span>
                      </td>
                      <td><code v-if="detail.sessionCode">{{ detail.sessionCode }}</code><span v-else>—</span></td>
                      <td><code v-if="detail.reference">{{ detail.reference }}</code><span v-else>—</span></td>
                      <td>{{ moneyText(detail.amountFen) }}</td>
                      <td>{{ typeof detail.ticketCount === 'number' ? `${detail.ticketCount} 张` : '—' }}</td>
                      <td>{{ orderStatusLabel(detail.status) }}</td>
                      <td>
                        <span v-if="detail.historySource" class="history-tag"
                          :class="`is-${String(detail.historySource).toLowerCase()}`">
                          {{ historySourceLabel(detail.historySource) }}
                        </span>
                        <span v-else>—</span>
                        <span v-if="detail.historyConflict" class="conflict-tag"
                          :title="detail.derivedStatus ? `按数据推导的状态：${orderStatusLabel(detail.derivedStatus)}` : '流水状态与推导状态不一致'">
                          流水与推导不一致
                        </span>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>

              <div class="pager">
                <button class="secondary" type="button" :disabled="loading || page <= 1" @click="goPage(page - 1)">
                  上一页
                </button>
                <span class="pager-info">第 {{ page }} / {{ totalPages }} 页 · 共 {{ detailTotal }} 行</span>
                <button class="secondary" type="button" :disabled="loading || page >= totalPages" @click="goPage(page + 1)">
                  下一页
                </button>
              </div>
            </section>
          </template>

          <p class="contract-hint">字段、单位与错误码以 docs/M3.2/报表接口.md 为准；本页只负责展示与操作。</p>
        </template>

        <p v-else class="message">选择日期口径、填好条件后点「查询报表」读取服务端统计。</p>
      </div>

      <section class="panel order-jump" aria-labelledby="report-order-title">
        <div class="panel-head">
          <div>
            <h2 id="report-order-title">按订单号转查</h2>
            <p>没有明细入口时可直接输入订单号，转到「订单查询」核对。</p>
          </div>
        </div>
        <form class="search report-order-search" novalidate @submit.prevent="jumpToOrder">
          <div class="field">
            <label for="report-order-number">订单号</label>
            <input id="report-order-number" v-model="orderNumber" maxlength="64" spellcheck="false"
              autocomplete="off" placeholder="输入订单号，转查订单与出票明细"
              :aria-invalid="!!orderError" :aria-describedby="orderError ? 'report-order-error' : undefined"
              @input="orderError = ''" />
            <p v-if="orderError" id="report-order-error" class="field-error" role="alert">{{ orderError }}</p>
          </div>
          <button type="submit">转查订单</button>
        </form>
      </section>
    </template>
  </section>
</template>

<style scoped>
.report-tabs { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 20px; }
.report-tab {
  display: grid; gap: 3px; text-align: left; background: #f7faf7; color: #244236;
  border: 1px solid #cfe0d2; padding: 10px 14px; border-radius: 10px;
}
.report-tab:hover:not(.is-active) { background: #eaf2e9; }
.report-tab.is-active { background: #1d4936; color: #f4faef; border-color: #1d4936; }
.tab-label { font-size: 15px; font-weight: 650; }
.tab-hint { font-size: 12px; font-weight: 500; color: #4e6558; }
.report-tab.is-active .tab-hint { color: #d5e9ad; }
.report-search { flex-wrap: wrap; }
.report-search .field { flex: 1 1 170px; }
.report-body {
  display: grid; gap: 16px; grid-template-columns: minmax(0, 1fr);
}
.report-body > * { min-width: 0; }
.report-echo { color: #3c5849; font-size: 14px; line-height: 1.6; }
.dirty-hint { margin-top: 0; }
.close-panel .panel-head { margin-bottom: 12px; }
.close-status {
  flex-shrink: 0; border-radius: 8px; padding: 6px 10px; font-size: 13px; font-weight: 650;
  background: #eef1ee; color: #43564b;
}
.close-status.is-confirmed { background: #dcecdd; color: #1d4936; }
.close-status.is-provisional { background: #f3ebd0; color: #624a16; }
.close-facts { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px 24px; margin: 0; }
.close-facts dt { color: #4e6558; font-size: 13px; }
.close-facts dd { margin-top: 3px; line-height: 1.55; overflow-wrap: anywhere; }
.close-wide { grid-column: 1 / -1; }
.close-actions { display: flex; flex-wrap: wrap; gap: 10px; margin-top: 14px; }
.close-actions .secondary { margin: 0; }
.close-notice { margin-top: 12px; }
.close-hint { margin-top: 8px; color: #4e6558; font-size: 13px; }
.summary-panel .panel-head { margin-bottom: 4px; }
.metric-group { margin-top: 16px; }
.metric-group h3 { font-size: 15px; color: #365146; margin-bottom: 8px; }
.metric-cards {
  list-style: none; display: grid; grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: 10px 14px; margin: 0; padding: 0;
}
.metric-card {
  border: 1px solid #dae5dd; border-radius: 11px; background: #fbfdfb; padding: 11px 13px;
  display: grid; gap: 4px;
}
.metric-label { font-size: 13px; color: #4e6558; }
.metric-value { font-size: 20px; font-weight: 700; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.metric-value small { margin-left: 4px; font-size: 12px; font-weight: 500; color: #4e6558; }
.distribution-grid {
  display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 14px;
  align-items: start; margin-top: 18px;
}
.distribution { border: 1px solid #dce6df; border-radius: 12px; padding: 13px 15px; background: #fafcfa; }
.distribution h3 { font-size: 14px; color: #365146; margin-bottom: 8px; }
.distribution ul { list-style: none; display: grid; gap: 6px; margin: 0; padding: 0; font-size: 14px; }
.distribution li { display: flex; justify-content: space-between; gap: 12px; }
.distribution li strong { font-variant-numeric: tabular-nums; }
.distribution li.is-unknown strong { color: #8a2f18; }
.history-warning {
  margin-top: 9px; padding: 8px 10px; border-radius: 8px; background: #fdf6ea;
  color: #7c4a12; font-size: 13px; line-height: 1.6;
}
.drift-block { margin-top: 18px; padding-top: 14px; border-top: 1px solid #e3ebe5; }
.drift-block h3 { font-size: 15px; color: #365146; margin-bottom: 8px; }
.drift-block ul { list-style: none; display: grid; gap: 6px; margin: 0; padding: 0; font-size: 14px; line-height: 1.6; }
.drift-block .is-diff { color: #8a2f18; }
.drift-note { margin-top: 10px; color: #4e6558; font-size: 13px; line-height: 1.6; }
.sessions-table { min-width: 1080px; }
.sessions-table caption, .details-table caption {
  padding-bottom: 8px; text-align: left; color: #4e6558; font-size: 13px; font-weight: 600;
}
.sessions-table th[scope="row"] { font-weight: 650; color: #244236; white-space: nowrap; }
.nowrap { white-space: nowrap; font-variant-numeric: tabular-nums; }
.quota-tag, .history-tag, .kind-tag {
  display: inline-block; padding: 2px 7px; border-radius: 6px; font-size: 12.5px; font-weight: 650;
  background: #edf3ee; color: #375447; white-space: nowrap;
}
.quota-tag.is-unknown, .quota-tag.is-not_created, .history-tag.is-unknown {
  background: #fbe4dc; color: #8a2f18; border: 1px dashed #c4705a;
}
.history-tag.is-derived { background: #f3ebd0; color: #624a16; }
.conflict-tag {
  display: inline-block; margin-left: 6px; padding: 2px 6px; border-radius: 6px;
  background: #fbe4dc; color: #8a2f18; font-size: 12px; white-space: nowrap;
}
.details-table { min-width: 1040px; }
.details-table tr.is-unknown-history td { background: #fffaf7; }
.link-button {
  min-height: 0; padding: 0; border: 0; background: none; color: #1d4936; font-size: 14px;
  font-weight: 650; text-decoration: underline; text-underline-offset: 3px; white-space: nowrap;
}
.link-button:hover:not(:disabled) { background: none; color: #276047; }
.pager { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; margin-top: 14px; }
.pager .secondary { margin: 0; }
.pager-info { color: #4e6558; font-size: 13px; font-variant-numeric: tabular-nums; }
.empty { margin-top: 4px; color: #4e6558; font-size: 14px; line-height: 1.6; }
.contract-hint { color: #50695b; font-size: 13px; line-height: 1.6; }
.order-jump { margin-top: 0; }
.report-order-search { margin: 0; }
.report-order-search .field { flex: 1 1 260px; }
@media (max-width: 760px) {
  .report-tab { flex: 1 1 100%; }
  .close-facts { grid-template-columns: minmax(0, 1fr); }
  .report-search, .report-order-search { flex-direction: column; align-items: stretch; }
  .report-search .field, .report-order-search .field { flex: 1 1 auto; }
  .report-search button, .report-order-search button { width: 100%; }
  .pager { justify-content: space-between; }
  .pager-info { order: -1; flex: 1 1 100%; }
}
</style>
