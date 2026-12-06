<script setup>
import { computed, reactive, ref } from 'vue'

/**
 * M3.1 报表核对页：只定义三种日期口径的契约与布局，不请求任何统计接口。
 * 数值列一律显示「待接入」，不得用 0、示例值或随机数占位。
 * 口径与表名依据 docs/M3.1/接口契约.md §5；核销表按实际库表 ticket_redemptions。
 */

const emit = defineEmits(['open-order'])

const attractionPattern = /^[A-Za-z0-9][A-Za-z0-9-]{0,31}$/
const sessionPattern = /^[A-Z0-9][A-Z0-9-]{0,31}$/i
const orderPattern = /^[A-Za-z0-9_-]{1,64}$/
const DRILL_NOTE = 'M3.2 接入后按指标下钻；当前可先按订单号转查'

const windowFields = [
  { metric: '场次编号', field: 'sessionCode', source: 'visit_sessions.code', unit: '文本' },
  { metric: '开始时刻', field: 'startsAt', source: 'visit_sessions.starts_at（北京时间展示）', unit: '时刻' },
  { metric: '结束时刻', field: 'endsAt', source: 'visit_sessions.ends_at（北京时间展示）', unit: '时刻' },
  { metric: '上限', field: 'capacity', source: 'visit_sessions.capacity', unit: '张' },
  { metric: '可用', field: 'availableCount', source: 'visit_sessions.available_count（生成列）', unit: '张' },
  { metric: '预留', field: 'reservedCount', source: 'visit_sessions.reserved_count', unit: '张' },
  { metric: '已售', field: 'soldCount', source: 'visit_sessions.sold_count', unit: '张' },
  { metric: '累计收款', field: 'totalPaidAmountFen', source: 'mock_payments.amount_fen（JOIN ticket_orders）', unit: '元' },
  { metric: '核销数', field: 'verifiedTicketCount', source: 'ticket_redemptions.redeemed_at_utc', unit: '张' },
]

const modes = [
  {
    key: 'transaction',
    label: '交易发生日',
    fullLabel: '交易发生日 + 景点',
    question: '这一天收了多少、退了多少、核销了几张？',
    timeline: '各事件的业务发生时刻：下单 created_at_utc、支付 paid_at_utc、出票 issued_at_utc、退款 refunded_at_utc、核销 redeemed_at_utc。',
    quantity: '当日发生量（流量）：单、张、元。',
    note: '金额按交易记录计（mock_payments 一单一条、refund_transactions 一条一笔），票数按逐票记录计；金额与张数不 JOIN 后同乘。到期未用数是状态量，不在本口径。',
    groups: [
      {
        title: '当日发生量指标',
        caption: '交易发生日指标（北京时间单日，左闭右开）',
        rows: [
          { metric: '下单订单数', field: 'orderCount', source: 'ticket_orders.created_at_utc（COUNT(*)，id 已唯一）', unit: '单' },
          { metric: '支付订单数', field: 'paidOrderCount', source: 'mock_payments.paid_at_utc（COUNT(*)，uk(order_id) 保证一单一条）', unit: '单' },
          { metric: '支付总额', field: 'paidAmountFen', source: 'mock_payments.amount_fen（按 paid_at_utc 归属，分整型汇总）', unit: '元' },
          { metric: '出票数', field: 'issuedTicketCount', source: 'electronic_tickets.issued_at_utc（COUNT(*)，逐票）', unit: '张' },
          { metric: '退款票数', field: 'refundedTicketCount', source: 'refund_transactions.ticket_count（按 refunded_at_utc 归属，SUM）', unit: '张' },
          { metric: '退款额', field: 'refundedAmountFen', source: 'refund_transactions.amount_fen（按 refunded_at_utc 归属，SUM）', unit: '元' },
          { metric: '核销数', field: 'verifiedTicketCount', source: 'ticket_redemptions.redeemed_at_utc（COUNT(*)，逐票）', unit: '张' },
          { metric: '净额', field: 'netAmountFen', source: '派生：支付总额 − 退款额（允许为负）', unit: '元' },
        ],
      },
      {
        title: '明细追溯字段',
        caption: '交易发生日明细追溯字段（M3.2 按指标下钻用）',
        note: '明细按 (occurredAt, eventKey) 升序返回，用于把每个指标对回到具体订单、支付、退款或核销记录。',
        rows: [
          { metric: '事件键', field: 'eventKey', source: '按事件类型取 orderNo / paymentNo / refundNo / redemptionNo', unit: '文本' },
          { metric: '订单号', field: 'orderNo', source: 'ticket_orders.order_no', unit: '文本' },
          { metric: '场次编号', field: 'sessionCode', source: 'visit_sessions.code', unit: '文本' },
          { metric: '事件时刻', field: 'occurredAt', source: '各来源表的业务时刻列，按 +08:00 展示', unit: '时刻' },
        ],
      },
    ],
  },
  {
    key: 'visit',
    label: '游玩日期',
    fullLabel: '游玩日期 + 景点（可展开场次）',
    question: '为这一天安排的场次，累计卖了多少、退了多少、用了几张？',
    timeline: '场次时间轴：visit_sessions.starts_at 落在北京日期 D 的场次。',
    quantity: '该场次累计量（自建场至查询时刻）：元、张。',
    note: '这是「该场次截至查询时刻的累计量」，含前几日支付的票；当日增量只在交易发生日口径。该日无场次时返回空集并明确提示，不以容量 0 代替。',
    groups: [
      {
        title: '场次累计指标',
        caption: '游玩日场次累计量指标（累计值，不是当日增量）',
        rows: [
          { metric: '累计收款', field: 'totalPaidAmountFen', source: 'mock_payments.amount_fen（JOIN ticket_orders → session_id）', unit: '元' },
          { metric: '累计退款', field: 'totalRefundedAmountFen', source: 'refund_transactions.amount_fen（JOIN ticket_orders）', unit: '元' },
          { metric: '累计净额', field: 'netAmountFen', source: '派生：累计收款 − 累计退款', unit: '元' },
          { metric: '出票数', field: 'issuedTicketCount', source: 'electronic_tickets（JOIN ticket_orders，COUNT(*) 逐票）', unit: '张' },
          { metric: '退款作废票数', field: 'voidedTicketCount', source: 'refund_transactions.ticket_count（SUM）', unit: '张' },
          { metric: '已售', field: 'soldCount', source: 'visit_sessions.sold_count（与「出票数 − 退款作废票数」交叉核对）', unit: '张' },
          { metric: '核销数', field: 'verifiedTicketCount', source: 'ticket_redemptions.redeemed_at_utc（COUNT(*) 逐票）', unit: '张' },
          { metric: '到期未用数', field: 'expiredUnusedCount', source: 'electronic_tickets.status=UNUSED 且场次 ends_at ≤ 查询时刻', unit: '张' },
        ],
      },
    ],
  },
  {
    key: 'cutoff',
    label: '截至日末',
    fullLabel: '截至日末 + 景点/场次',
    question: '那天收盘时，这场还剩多少、预留多少、已售多少？',
    timeline: '业务时刻 < 北京时间次日 00:00 的所有事件，重演当日收盘状态。',
    quantity: '截点状态量（存量）：张、单。',
    note: '业务时刻 < 北京时间次日 00:00；恰好该时刻的事件归次日，次日事件不得改写前日收盘。无票额事件时返回 quotaKnown=false，不返回 0。',
    groups: [
      {
        title: '场次票额',
        caption: '截至日末场次票额（状态量，截点回放）',
        note: '校验恒等式：capacity = available + reserved + sold。',
        rows: [
          { metric: '上限', field: 'capacity', source: 'visit_sessions.capacity；截点值由 session_quota_events 回放到 occurred_at_utc < 截点', unit: '张' },
          { metric: '可用', field: 'availableCount', source: 'visit_sessions.available_count（生成列 capacity − reserved − sold）', unit: '张' },
          { metric: '预留', field: 'reservedCount', source: 'visit_sessions.reserved_count（截点回放）', unit: '张' },
          { metric: '已售', field: 'soldCount', source: 'visit_sessions.sold_count（截点回放）', unit: '张' },
        ],
      },
      {
        title: '订单状态分布',
        caption: '截至日末订单状态分布（取截点前最后一条状态流水）',
        note: '优先 order_state_transitions：取 occurred_at_utc < 截点中 (occurred_at_utc, seq_no) 最大行的 to_status；无流水时按派生法并标记 historySource="DERIVED"。',
        rows: [
          { metric: '待支付订单', field: 'pendingPaymentOrderCount', source: 'order_state_transitions.to_status = PENDING_PAYMENT', unit: '单' },
          { metric: '已支付订单', field: 'paidOrderCount', source: 'order_state_transitions.to_status = PAID', unit: '单' },
          { metric: '已关闭订单', field: 'closedOrderCount', source: 'order_state_transitions.to_status = CLOSED', unit: '单' },
          { metric: '退票审核中订单', field: 'refundReviewingOrderCount', source: 'order_state_transitions.to_status = REFUND_REVIEWING', unit: '单' },
          { metric: '退款中订单', field: 'refundingOrderCount', source: 'order_state_transitions.to_status = REFUNDING', unit: '单' },
          { metric: '已退款订单', field: 'refundedOrderCount', source: 'order_state_transitions.to_status = REFUNDED', unit: '单' },
        ],
      },
      {
        title: '票状态',
        caption: '截至日末票状态（按截点前事件推导，不读当前值）',
        note: 'sold = 已核销 + 未使用（含退票冻结票，只可另列「其中退票处理中」）；到期未用是「未使用」在场次结束后的子集，不另加。',
        rows: [
          { metric: '已核销', field: 'usedTicketCount', source: 'ticket_redemptions.redeemed_at_utc < 截点（逐票）', unit: '张' },
          { metric: '未使用', field: 'unusedTicketCount', source: 'electronic_tickets.issued_at_utc < 截点，且该票无截点前核销、无截点前作废', unit: '张' },
          { metric: '已作废', field: 'voidTicketCount', source: 'refund_transactions.refunded_at_utc < 截点（同事务全票 VOID）', unit: '张' },
          { metric: '到期未用', field: 'expiredUnusedCount', source: '场次 ends_at ≤ 截点，且已出票、未核销、未作废（未使用子集）', unit: '张' },
        ],
      },
    ],
  },
]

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

const modeKey = ref('transaction')
const form = reactive({ date: beijingToday(), attractionCode: '', sessionCode: '' })
const fieldErrors = reactive({ date: '', attractionCode: '', sessionCode: '' })
const validated = ref(false)
const orderNumber = ref('')
const orderError = ref('')

const mode = computed(() => modes.find((item) => item.key === modeKey.value) ?? modes[0])
const hasErrors = computed(() => Object.values(fieldErrors).some(Boolean))

/** 北京日期 D 对应的 [D 00:00, D+1 00:00) 与等价 UTC 区间。 */
const windowInfo = computed(() => {
  const startMs = parseBeijingDate(form.date)
  if (startMs === null) return null
  const next = new Date(startMs + 86_400_000)
  const nextDate = `${next.getUTCFullYear()}-${pad(next.getUTCMonth() + 1)}-${pad(next.getUTCDate())}`
  const utc = (ms) => new Date(ms).toISOString().slice(0, 16).replace('T', ' ') + 'Z'
  return {
    date: form.date,
    nextDate,
    utcFrom: utc(startMs - 8 * 3_600_000),
    utcTo: utc(startMs + 86_400_000 - 8 * 3_600_000),
  }
})

const intervalText = computed(() => {
  const info = windowInfo.value
  if (!info) return '请填写有效的北京日期后查看区间。'
  if (mode.value.key === 'visit') {
    return `按场次开始时刻判定：visit_sessions.starts_at ∈ [${info.date} 00:00, ${info.nextDate} 00:00)（北京时间，左闭右开）。`
  }
  if (mode.value.key === 'cutoff') {
    return `截点 = ${info.nextDate} 00:00（北京时间，等价 UTC ${info.utcTo}）；只统计业务时刻严格早于截点的记录，恰在截点的事件归次日。`
  }
  return `北京时间 [${info.date} 00:00, ${info.nextDate} 00:00)，等价 UTC [${info.utcFrom}, ${info.utcTo})；按事件自身业务时刻判定归属。`
})

const conditionEcho = computed(() => {
  if (!validated.value) return ''
  return `口径：${mode.value.fullLabel}；北京日期：${form.date}；景点：${form.attractionCode}；场次：${form.sessionCode || '全部场次'}。`
})

function clearError(key) {
  fieldErrors[key] = ''
  validated.value = false
}

function validateConditions() {
  fieldErrors.date = ''
  fieldErrors.attractionCode = ''
  fieldErrors.sessionCode = ''
  let ok = true

  if (!form.date) {
    fieldErrors.date = '请选择北京日期。'
    ok = false
  } else if (windowInfo.value === null) {
    fieldErrors.date = '日期无效，请选择真实存在的日期（格式 YYYY-MM-DD）。'
    ok = false
  }

  const attraction = form.attractionCode.trim()
  if (!attraction) {
    fieldErrors.attractionCode = '请输入景点编号，例如 QINGLAN。'
    ok = false
  } else if (!attractionPattern.test(attraction)) {
    fieldErrors.attractionCode = '景点编号为 1–32 位字母、数字或连字符，且以字母或数字开头。'
    ok = false
  }

  const session = form.sessionCode.trim()
  if (session && !sessionPattern.test(session)) {
    fieldErrors.sessionCode = '场次编号为 1–32 位字母、数字或连字符，且以字母或数字开头，例如 M31-AM-001。'
    ok = false
  }

  if (ok) {
    form.attractionCode = attraction.toUpperCase()
    form.sessionCode = session.toUpperCase()
  }
  validated.value = ok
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
</script>

<template>
  <section aria-labelledby="reports-title">
    <header class="page-header">
      <div>
        <h1 id="reports-title">报表核对</h1>
        <p>核对三种日期口径的定义、字段来源与单位；统计值由 M3.2 接口提供。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <div class="notice report-intro">
      <strong>M3.1 只定契约与布局：本页不发送任何统计请求。</strong>
      <p>数值列统一显示「待接入」，不使用 0、示例值或随机数占位。M3.2 接入统计 API 后，由服务端按下列同一口径返回真实数值。</p>
      <p>三条硬约定：自然日一律按北京时间（Asia/Shanghai）划分；区间左闭右开（含起点、不含终点）；只统计已提交记录，回滚、被拒与重复请求不计入。</p>
    </div>

    <div class="report-tabs" role="tablist" aria-label="日期口径">
      <button v-for="item in modes" :id="`report-tab-${item.key}`" :key="item.key"
        class="report-tab" :class="{ 'is-active': modeKey === item.key }" type="button" role="tab"
        :aria-selected="modeKey === item.key" aria-controls="report-mode-panel"
        @click="modeKey = item.key">
        <span class="tab-label">{{ item.label }}</span>
        <span class="tab-question">{{ item.question }}</span>
      </button>
    </div>

    <div id="report-mode-panel" class="mode-panel" role="tabpanel" tabindex="0"
      :aria-labelledby="`report-tab-${modeKey}`">
      <dl class="mode-facts">
        <div><dt>回答的问题</dt><dd>{{ mode.question }}</dd></div>
        <div><dt>时间轴</dt><dd>{{ mode.timeline }}</dd></div>
        <div><dt>计量单位</dt><dd>{{ mode.quantity }}</dd></div>
        <div><dt>区间说明</dt><dd>{{ intervalText }}</dd></div>
      </dl>
      <p class="mode-note">{{ mode.note }}</p>
    </div>

    <form class="search report-search" novalidate @submit.prevent="validateConditions">
      <div class="field">
        <label for="report-date">北京日期</label>
        <input id="report-date" v-model="form.date" type="date"
          :aria-invalid="!!fieldErrors.date" :aria-describedby="fieldErrors.date ? 'report-date-error' : undefined"
          @input="clearError('date')" />
        <p v-if="fieldErrors.date" id="report-date-error" class="field-error" role="alert">{{ fieldErrors.date }}</p>
      </div>
      <div class="field">
        <label for="report-attraction">景点编号</label>
        <input id="report-attraction" v-model="form.attractionCode" maxlength="32" spellcheck="false"
          autocomplete="off" placeholder="如 QINGLAN"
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
      <button type="submit">核对口径</button>
    </form>

    <div v-if="hasErrors" class="notice error" role="alert">
      <strong>查询条件未通过校验</strong>
      <p>请按各字段下的提示修正。本次没有，也不会向服务端发送任何请求。</p>
    </div>
    <div v-else-if="validated" class="notice success report-status" role="status">
      <strong>条件已通过格式校验（未发送任何网络请求）</strong>
      <p>{{ conditionEcho }}</p>
    </div>
    <div v-else class="notice report-status">
      <strong>尚未核对条件</strong>
      <p>选择日期口径并填写条件后点击「核对口径」。M3.1 只做格式校验，M3.2 才提供统计接口。</p>
    </div>

    <section class="panel report-results" aria-labelledby="report-result-title">
      <div class="panel-head">
        <div>
          <h2 id="report-result-title">指标契约与接入状态</h2>
          <p>当前口径：{{ mode.fullLabel }}。所有「值」列均为待接入占位，不代表 0 或任何实际统计结果。</p>
        </div>
        <span class="pending-badge">待接入 M3.2</span>
      </div>

      <div v-for="group in mode.groups" :key="group.title" class="report-group">
        <h3>{{ group.title }}</h3>
        <p v-if="group.note" class="group-note">{{ group.note }}</p>
        <div class="table-wrap" role="region" tabindex="0" :aria-label="`${group.title}（表格可横向滚动）`">
          <table class="data-table report-table">
            <caption>{{ group.caption }}</caption>
            <thead>
              <tr>
                <th scope="col">指标</th>
                <th scope="col">值</th>
                <th scope="col">单位</th>
                <th scope="col">契约字段名</th>
                <th scope="col">来源表与时刻列</th>
                <th scope="col">明细入口</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in group.rows" :key="row.field">
                <th scope="row">{{ row.metric }}</th>
                <td><span class="pending-value">待接入</span></td>
                <td class="report-unit">{{ row.unit }}</td>
                <td><code>{{ row.field }}</code></td>
                <td class="report-source">{{ row.source }}</td>
                <td class="report-drill">{{ DRILL_NOTE }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <details v-if="modeKey === 'visit'" class="session-details">
        <summary>展开游玩日场次明细（待接入 M3.2）</summary>
        <p class="group-note">
          场次集合：visit_sessions.starts_at 落在北京日期
          <strong>{{ form.date || '（未填写）' }}</strong> 的场次。该日无场次时返回空集并明确写「该日尚无此场次」，不以容量 0 代替。
        </p>
        <div class="table-wrap" role="region" tabindex="0" aria-label="游玩日场次清单与票额（表格可横向滚动）">
          <table class="data-table report-table">
            <caption>游玩日场次清单与票额（字段契约，逐场次一行）</caption>
            <thead>
              <tr>
                <th scope="col">字段</th>
                <th scope="col">值</th>
                <th scope="col">单位</th>
                <th scope="col">契约字段名</th>
                <th scope="col">来源表与时刻列</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in windowFields" :key="row.field">
                <th scope="row">{{ row.metric }}</th>
                <td><span class="pending-value">待接入</span></td>
                <td class="report-unit">{{ row.unit }}</td>
                <td><code>{{ row.field }}</code></td>
                <td class="report-source">{{ row.source }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </details>

      <p class="missing-reason">
        <strong>缺失原因：</strong>M3.1 只定义统计口径与页面布局，不实现统计接口。因此本页没有可用的真实数值，也不以 0、示例值或随机数占位；三种口径的查询参数、返回字段与单位如上表。M3.2 需要补齐：交易发生日按「景点 + 北京日期」汇总并返回明细数组；游玩日按「景点 + 北京日期」返回场次清单与累计指标；截至日末按「景点/场次 + 截点」返回票额、订单状态分布与票状态。
      </p>
    </section>

    <section class="panel order-jump" aria-labelledby="report-order-title">
      <div class="panel-head">
        <div>
          <h2 id="report-order-title">按订单号转查</h2>
          <p>统计值待 M3.2 接口提供。当前可按订单号转到「订单查询」，核对具体订单、支付、出票与票状态。</p>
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
      <p class="form-hint drill-hint">{{ DRILL_NOTE }}</p>
    </section>
  </section>
</template>

<style scoped>
.report-intro { margin-top: 18px; }
.report-tabs { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 18px; }
.report-tab {
  display: grid; gap: 3px; text-align: left; background: #f7faf7; color: #244236;
  border: 1px solid #cfe0d2; padding: 10px 14px; border-radius: 10px;
}
.report-tab:hover:not(.is-active) { background: #eaf2e9; }
.report-tab.is-active { background: #1d4936; color: #f4faef; border-color: #1d4936; }
.tab-label { font-size: 15px; font-weight: 650; }
.tab-question { font-size: 12px; font-weight: 500; color: #4e6558; }
.report-tab.is-active .tab-question { color: #d5e9ad; }
.mode-panel {
  margin-top: 14px; padding: 16px 18px; border: 1px solid #dce6df;
  border-radius: 14px; background: #fcfdfc;
}
.mode-facts { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px 24px; margin: 0; }
.mode-facts > div { min-width: 0; }
.mode-facts dt { color: #4e6558; font-size: 13px; font-weight: 650; }
.mode-facts dd { margin-top: 3px; font-size: 14px; line-height: 1.6; overflow-wrap: anywhere; }
.mode-note {
  margin-top: 12px; padding-top: 11px; border-top: 1px solid #e3ebe5;
  color: #3c5849; font-size: 13.5px; line-height: 1.65;
}
.report-search { flex-wrap: wrap; }
.report-search .field { flex: 1 1 180px; }
.report-status { margin-top: 0; }
.report-results { margin-top: 16px; }
.pending-badge {
  flex-shrink: 0; background: #f3ebd0; color: #624a16; font-weight: 650; font-size: 13px;
  border-radius: 8px; padding: 6px 10px;
}
.report-group + .report-group { margin-top: 22px; }
.report-group h3 { font-size: 16px; margin-top: 18px; }
.group-note { margin-top: 5px; color: #4e6558; font-size: 13px; line-height: 1.65; }
.report-table { min-width: 940px; }
.report-table caption {
  padding-bottom: 8px; text-align: left; color: #4e6558; font-size: 13px; font-weight: 600;
}
.report-table th[scope="row"] { font-weight: 650; color: #244236; white-space: nowrap; }
.report-table td code { white-space: nowrap; }
.report-unit { white-space: nowrap; }
.report-source { min-width: 230px; color: #43564b; font-size: 13px; }
.pending-value {
  display: inline-block; padding: 2px 8px; border: 1px dashed #c9ab74; border-radius: 6px;
  background: #fdf6ea; color: #7c4a12; font-size: 13px; font-weight: 650; white-space: nowrap;
}
.report-drill { min-width: 220px; color: #50695b; font-size: 12.5px; line-height: 1.6; }
.missing-reason {
  margin-top: 18px; padding: 12px 14px; border: 1px dashed #d5c1a3; border-radius: 10px;
  background: #fbf8f2; color: #6a4f28; font-size: 13.5px; line-height: 1.7;
}
.session-details { margin-top: 18px; padding-top: 14px; border-top: 1px solid #e3ebe5; }
.session-details summary { cursor: pointer; font-weight: 650; color: #1d4936; font-size: 15px; }
.session-details[open] summary { margin-bottom: 4px; }
.session-details .table-wrap { margin-top: 10px; }
.order-jump { margin-top: 18px; }
.report-order-search { margin: 0; }
.report-order-search .field { flex: 1 1 260px; }
.drill-hint { margin-top: 10px; }
@media (max-width: 760px) {
  .mode-facts { grid-template-columns: minmax(0, 1fr); }
  .report-tab { flex: 1 1 100%; }
}
</style>
