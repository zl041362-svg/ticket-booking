<script setup>
import { computed, onUnmounted, ref, watch } from 'vue'
import {
  adminSession, expireAdminSession, onAdminSessionExpired, signInAdmin, signOutAdmin,
} from '../services/admin-session.js'
import { fetchAdminIssuance, fetchAdminOrder } from '../api/order-api.js'
import { fetchSession } from '../api/session-api.js'

/**
 * 报表核对页的「按订单号转查」入口。nonce 每次转查递增，
 * 使同一个订单号也能再次触发查询；未登录时先记入 resumeOrder，登录成功后补查。
 */
const props = defineProps({
  initialOrderNumber: { type: String, default: '' },
  initialOrderNonce: { type: Number, default: 0 },
})

const username = ref('')
const password = ref('')
const orderNumber = ref('')
const order = ref(null)
const attempt = ref('')
const action = ref('')
const accessError = ref('')
const queryError = ref('')
const issuance = ref(null)
const issuanceError = ref('')
const issuanceLoading = ref(false)
const quota = ref(null)
const quotaError = ref('')
const quotaLoading = ref(false)
const orderNumberPattern = /^[A-Za-z0-9_-]{1,64}$/
let clockTimer
let resumeOrder = ''
let issuanceSeq = 0
let quotaSeq = 0

const now = ref(Date.now())
const currency = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' })
const chinaTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium', hourCycle: 'h23',
})
const money = (fen) => currency.format(fen / 100)
const timestamp = (value) => chinaTime.format(new Date(value))

const statusLabels = {
  PENDING_PAYMENT: '待支付',
  PAID: '已支付',
  CLOSED: '已关闭',
  REFUND_REVIEWING: '退票审核中',
  REFUNDING: '退款中',
  REFUNDED: '已退款',
}
const closeReasonLabels = { CANCELLED_BY_TOURIST: '游客取消', PAYMENT_TIMEOUT: '支付超时' }
const ticketStatusLabels = { UNUSED: '待使用', USED: '已核销', VOID: '已作废' }
const useStateLabels = {
  NOT_PAID: '待支付',
  USABLE: '可正常用票',
  REFUND_FROZEN: '退票办理中（已冻结）',
  REFUNDED: '已退款',
  CLOSED: '已关闭',
}
const refundPolicyLabels = {
  FULL_REFUND_BEFORE_START: '整单全额退',
  NO_REFUND: '不可退',
  LEGACY_UNSPECIFIED: '无结构化策略',
}
const orderStatusKnown = computed(() => !!order.value && Object.hasOwn(statusLabels, order.value.status))
const orderStatusLabel = computed(() => {
  if (!order.value) return ''
  return statusLabels[order.value.status] ?? order.value.status
})
const orderIsPending = computed(() => order.value?.status === 'PENDING_PAYMENT')
const orderIsPaid = computed(() => order.value?.status === 'PAID')
/** 退款两态下原支付记录仍存在，用于支付与出票的一致性判断。 */
const orderWasPaid = computed(() => ['PAID', 'REFUND_REVIEWING', 'REFUNDING', 'REFUNDED']
  .includes(order.value?.status))
const orderStatusClass = computed(() => {
  if (!orderStatusKnown.value) return 'is-unknown'
  if (order.value.status === 'CLOSED') return 'is-closed'
  if (order.value.status === 'REFUNDED') return 'is-refunded'
  if (order.value.status === 'REFUNDING') return 'is-refunding'
  if (order.value.status === 'REFUND_REVIEWING') return 'is-review'
  return orderIsPaid.value ? 'is-paid' : 'is-pending'
})
const closeReasonLabel = computed(() => {
  const reason = order.value?.closeReason
  if (!reason) return ''
  return closeReasonLabels[reason] ?? reason
})
const orderIsClosed = computed(() => order.value?.status === 'CLOSED')
const closedAtValue = computed(() => (typeof order.value?.closedAt === 'string' ? order.value.closedAt : ''))

const deadlineExpired = computed(() => {
  if (!order.value) return false
  return Date.parse(order.value.payDeadlineAt) <= now.value
})
const deadlineHint = computed(() => {
  if (!order.value) return ''
  const remaining = Date.parse(order.value.payDeadlineAt) - now.value
  if (remaining <= 0) return '已超时'
  const totalSeconds = Math.floor(remaining / 1000)
  const hours = Math.floor(totalSeconds / 3600)
  const minutes = Math.floor((totalSeconds % 3600) / 60)
  const seconds = totalSeconds % 60
  if (hours > 0) return `剩余 ${hours} 小时 ${minutes} 分`
  if (minutes > 0) return `剩余 ${minutes} 分 ${seconds} 秒`
  return `剩余 ${seconds} 秒`
})
const hasPayment = computed(() => !!issuance.value?.payment)
const consistencyNotice = computed(() => {
  if (!order.value || !issuance.value) return ''
  if (orderWasPaid.value && !hasPayment.value) return '订单状态为已支付，但出票信息中没有支付记录。'
  if (!orderWasPaid.value && hasPayment.value) return '订单尚未标记为已支付，但出票信息中已有支付记录。'
  if (hasPayment.value && issuance.value.payment.amountFen !== order.value.totalPriceFen) {
    return '支付金额与订单应付金额不一致。'
  }
  return ''
})

/** 服务端新增派生字段 useState；旧响应缺失时按订单状态推导，避免显示空白。 */
const useStateValue = computed(() => {
  if (!order.value) return ''
  if (typeof order.value.useState === 'string') return order.value.useState
  if (order.value.status === 'PENDING_PAYMENT') return 'NOT_PAID'
  if (order.value.status === 'CLOSED') return 'CLOSED'
  if (order.value.status === 'REFUNDED') return 'REFUNDED'
  if (order.value.status === 'REFUND_REVIEWING' || order.value.status === 'REFUNDING') return 'REFUND_FROZEN'
  return 'USABLE'
})
const useStateLabel = computed(() => useStateLabels[useStateValue.value] ?? useStateValue.value)
const refundPolicyTag = computed(() => {
  const code = order.value?.refundPolicy?.code
  return code ? (refundPolicyLabels[code] ?? code) : ''
})
const refundBanner = computed(() => {
  const status = order.value?.status
  if (status === 'REFUND_REVIEWING') {
    return {
      tone: 'warn',
      title: '整单退票审核中：核销已冻结',
      text: '审核期间票状态与票额保持不变；游客端展示为「退票办理中」。',
    }
  }
  if (status === 'REFUNDING') {
    return {
      tone: 'warn',
      title: '退款处理中：核销已冻结',
      text: '退款由后台任务执行；结果以刷新后的申请状态为准，通过退票审核页查看。',
    }
  }
  if (status === 'REFUNDED') {
    return {
      tone: 'done',
      title: '已退款：全部票码作废',
      text: '已售已回补一次；原支付记录保留，本页不显示退款金额的二次流水。',
    }
  }
  return null
})
const refundedAtValue = computed(() => (
  typeof order.value?.refundedAt === 'string' && Number.isFinite(Date.parse(order.value.refundedAt))
    ? order.value.refundedAt
    : ''
))
/** 审核中/退款中冻结整单核销：未使用票按“已冻结”展示，避免误判为可核销。 */
const refundFrozen = computed(() => ['REFUND_REVIEWING', 'REFUNDING'].includes(order.value?.status))

function ticketStateLabel(ticket) {
  if (refundFrozen.value && ticket.status === 'UNUSED') return '已冻结'
  return ticketStatusLabels[ticket.status] ?? ticket.status
}

function ticketStateClass(ticket) {
  if (refundFrozen.value && ticket.status === 'UNUSED') return 'is-review'
  return `is-${String(ticket.status).toLowerCase()}`
}

watch(orderIsPending, (pending) => {
  clearInterval(clockTimer)
  clockTimer = undefined
  now.value = Date.now()
  if (pending) clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
}, { immediate: true })

function resetIssuance() {
  issuanceSeq += 1
  issuance.value = null
  issuanceError.value = ''
  issuanceLoading.value = false
}

function resetQuota() {
  quotaSeq += 1
  quota.value = null
  quotaError.value = ''
  quotaLoading.value = false
}

async function loadQuota(sessionCode) {
  if (!sessionCode || quotaLoading.value) return
  const seq = ++quotaSeq
  quotaLoading.value = true
  quotaError.value = ''
  const signal = AbortSignal.timeout(8000)
  try {
    const result = await fetchSession(sessionCode, signal)
    if (seq !== quotaSeq) return
    quota.value = result.quota
  } catch (error) {
    if (seq !== quotaSeq) return
    quota.value = null
    quotaError.value = signal.aborted ? '请求超时，请重试。' : (error.message || '票额暂不可用')
  } finally {
    if (seq === quotaSeq) quotaLoading.value = false
  }
}

function endSession(message = '', resume = '') {
  resumeOrder = resume
  attempt.value = resume
  orderNumber.value = resume
  accessError.value = message
  expireAdminSession(message)
}

const stopExpiryListener = onAdminSessionExpired((notice) => {
  order.value = null
  resetIssuance()
  resetQuota()
  queryError.value = ''
  accessError.value = notice
  if (orderNumberPattern.test(orderNumber.value.trim())) resumeOrder = orderNumber.value.trim()
})

async function signIn() {
  if (action.value) return
  accessError.value = ''
  action.value = 'login'
  try {
    await signInAdmin(username.value.trim(), password.value)
  } catch (error) {
    accessError.value = error.message
  } finally {
    password.value = ''
    action.value = ''
  }
  if (adminSession.token && resumeOrder) {
    const requested = resumeOrder
    resumeOrder = ''
    await searchOrder(requested)
  }
}

async function signOut() {
  if (!adminSession.token || action.value) return
  accessError.value = ''
  action.value = 'logout'
  try {
    await signOutAdmin()
    resumeOrder = ''
    attempt.value = ''
    orderNumber.value = ''
  } catch (error) {
    if (error.status === 401) endSession()
    else accessError.value = `退出失败。${error.message}`
  } finally {
    action.value = ''
  }
}

async function loadIssuance(orderNo, activeToken = adminSession.token) {
  if (!orderNo || orderNo !== order.value?.orderNo || issuanceLoading.value) return
  const seq = ++issuanceSeq
  issuanceLoading.value = true
  issuanceError.value = ''
  try {
    const result = await fetchAdminIssuance(orderNo, activeToken)
    if (adminSession.token !== activeToken || seq !== issuanceSeq || order.value?.orderNo !== orderNo) return
    issuance.value = result
  } catch (error) {
    if (adminSession.token !== activeToken || seq !== issuanceSeq || order.value?.orderNo !== orderNo) return
    issuance.value = null
    if (error.status === 401) {
      endSession('登录已失效，请重新登录后继续查询。', orderNo)
      return
    }
    issuanceError.value = error.status === 403
      ? '当前账号没有出票信息查询权限。'
      : error.message
  } finally {
    if (seq === issuanceSeq) issuanceLoading.value = false
  }
}

function retryIssuance() {
  if (order.value) loadIssuance(order.value.orderNo)
}

async function searchOrder(requested = orderNumber.value) {
  if (!adminSession.token || action.value) return
  requested = requested.trim()
  orderNumber.value = requested
  if (requested !== order.value?.orderNo) {
    order.value = null
    resetIssuance()
    resetQuota()
  }
  attempt.value = requested
  if (!orderNumberPattern.test(requested)) {
    queryError.value = '请输入有效的订单号。'
    return
  }

  const activeToken = adminSession.token
  queryError.value = ''
  resetIssuance()
  resetQuota()
  action.value = 'query'
  try {
    const result = await fetchAdminOrder(requested, activeToken)
    if (adminSession.token !== activeToken) return
    order.value = result
    loadQuota(result.sessionCode)
    await loadIssuance(requested, activeToken)
  } catch (error) {
    if (adminSession.token !== activeToken) return
    if (error.status === 401 || error.status === 403) {
      const message = error.status === 401 ? '登录已失效，请重新登录后继续查询。' : error.message
      endSession(message, requested)
    } else {
      if (error.status === 404) order.value = null
      queryError.value = error.message
    }
  } finally {
    action.value = ''
  }
}

watch(() => props.initialOrderNonce, () => {
  const requested = (props.initialOrderNumber || '').trim()
  if (!requested || !orderNumberPattern.test(requested)) return
  if (adminSession.token) {
    orderNumber.value = requested
    attempt.value = requested
    searchOrder(requested)
  } else {
    orderNumber.value = requested
    attempt.value = requested
    resumeOrder = requested
  }
})

onUnmounted(() => {
  stopExpiryListener()
  clearInterval(clockTimer)
})
</script>

<template>
  <section aria-labelledby="orders-title">
    <header class="page-header">
      <h1 id="orders-title">订单查询</h1>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <div v-if="accessError" class="message error access-message" role="alert">{{ accessError }}</div>

    <form v-if="!adminSession.token" class="login-panel" @submit.prevent="signIn">
      <h2>管理员登录</h2>
      <div class="field">
        <label for="admin-username">管理员账号</label>
        <input id="admin-username" v-model="username" autocomplete="username" autocapitalize="off"
          spellcheck="false" maxlength="24" :disabled="!!action" required />
      </div>
      <div class="field">
        <label for="admin-password">密码</label>
        <input id="admin-password" v-model="password" type="password" autocomplete="current-password"
          :disabled="!!action" required />
      </div>
      <button type="submit" :disabled="!!action">{{ action === 'login' ? '登录中…' : '登录' }}</button>
    </form>

    <template v-else>
      <div class="account-bar">
        <span>{{ adminSession.username }}</span>
        <button class="secondary" type="button" :disabled="!!action" @click="signOut">
          {{ action === 'logout' ? '正在退出…' : '退出登录' }}
        </button>
      </div>

      <form class="search order-search" @submit.prevent="searchOrder()">
        <div class="field">
          <label for="order-number">订单号</label>
          <input id="order-number" v-model="orderNumber" autocomplete="off" autocapitalize="off"
            spellcheck="false" maxlength="64" :disabled="!!action" required />
        </div>
        <button type="submit" :disabled="!!action">{{ action === 'query' ? '查询中…' : '查订单' }}</button>
      </form>

      <div :aria-busy="action === 'query'">
        <p v-if="action === 'query' && !order" class="message" role="status">正在读取订单…</p>
        <div v-if="queryError" class="message error" role="alert">
          <strong>{{ order ? '刷新失败，显示上次读取的订单' : '未能读取订单' }}</strong>
          <p>{{ queryError }}</p>
          <button v-if="attempt === orderNumber.trim() && orderNumberPattern.test(attempt)"
            class="secondary" type="button" :disabled="!!action" @click="searchOrder(attempt)">重试</button>
        </div>

        <article v-if="order" class="order-details" aria-labelledby="found-order">
          <div class="order-head">
            <div>
              <p>订单号</p>
              <h2 id="found-order">{{ order.orderNo }}</h2>
            </div>
            <span class="order-status" :class="orderStatusClass"
              :title="orderStatusKnown ? undefined : '未知订单状态'">
              {{ orderStatusLabel }}
            </span>
          </div>
          <dl class="order-summary">
            <div><dt>票种</dt><dd>{{ order.ticketTypeName }}</dd></div>
            <div><dt>购票数量</dt><dd>{{ order.quantity }} 张</dd></div>
            <div><dt>成交单价</dt><dd>{{ money(order.unitPriceFen) }}</dd></div>
            <div><dt>应付金额</dt><dd class="order-total">{{ money(order.totalPriceFen) }}</dd></div>
          </dl>
          <dl class="order-meta">
            <div><dt>景区</dt><dd>{{ order.attractionName }}</dd></div>
            <div><dt>场次编号</dt><dd>{{ order.sessionCode }}</dd></div>
            <div><dt>下单时间</dt><dd><time :datetime="order.createdAt">{{ timestamp(order.createdAt) }}</time></dd></div>
            <div><dt>支付截止</dt><dd><time :datetime="order.payDeadlineAt">{{ timestamp(order.payDeadlineAt) }}</time></dd></div>
            <div class="order-wide"><dt>入园时段</dt><dd>{{ timestamp(order.startsAt) }} 至 {{ timestamp(order.endsAt) }}</dd></div>
            <div class="order-wide">
              <dt>退票条件</dt>
              <dd>{{ order.refundRule }}<span v-if="refundPolicyTag" class="policy-tag">{{ refundPolicyTag }}</span></dd>
            </div>
          </dl>

          <div v-if="refundBanner" class="refund-panel" :class="`is-${refundBanner.tone}`">
            <strong>{{ refundBanner.title }}</strong>
            <p>{{ refundBanner.text }}</p>
            <p v-if="refundedAtValue">退款完成时间 <time :datetime="refundedAtValue">{{ timestamp(refundedAtValue) }}</time></p>
            <p class="refund-state">用票状态：{{ useStateLabel }}</p>
          </div>

          <div v-if="orderIsClosed && (closeReasonLabel || closedAtValue)" class="closed-panel">
            <p v-if="closeReasonLabel">
              <span class="closed-key">关闭原因</span><span class="closed-value">{{ closeReasonLabel }}</span>
            </p>
            <p v-if="closedAtValue">
              <span class="closed-key">关单时间</span>
              <time :datetime="closedAtValue">{{ timestamp(closedAtValue) }}</time>
            </p>
          </div>

          <section class="quota-panel" aria-labelledby="order-quota-title">
            <div class="quota-head">
              <h3 id="order-quota-title">场次票额</h3>
              <span class="quota-code">{{ order.sessionCode }}</span>
            </div>
            <p v-if="quotaLoading && !quota" class="quota-note" role="status">正在读取票额…</p>
            <div v-else-if="quotaError" class="quota-error" role="alert">
              <strong>票额暂不可用</strong>
              <p>{{ quotaError }}</p>
              <button class="secondary" type="button" :disabled="quotaLoading"
                @click="loadQuota(order.sessionCode)">重试</button>
            </div>
            <dl v-else-if="quota" class="quota-grid">
              <div><dt>容量</dt><dd>{{ quota.capacity }}<span>张</span></dd></div>
              <div><dt>可用</dt><dd class="quota-available">{{ quota.available }}<span>张</span></dd></div>
              <div><dt>预留</dt><dd>{{ quota.reserved }}<span>张</span></dd></div>
              <div><dt>已售</dt><dd>{{ quota.sold }}<span>张</span></dd></div>
            </dl>
          </section>
        </article>

        <section v-if="order" class="settlement" aria-labelledby="settlement-title">
          <div class="settlement-head">
            <h3 id="settlement-title">支付与出票</h3>
            <span class="settlement-state"
              :class="issuance && hasPayment ? 'is-paid' : (issuance ? 'is-pending' : 'is-unknown')">
              {{ issuance ? (hasPayment ? '已支付' : (orderIsClosed ? '已关闭' : '未支付')) : '待确认' }}
            </span>
          </div>

          <p v-if="issuanceLoading && !issuance" class="settlement-note" role="status">正在读取支付与出票信息…</p>

          <div v-else-if="issuanceError" class="settlement-unavailable" role="alert">
            <strong>出票信息暂不可用</strong>
            <p>{{ issuanceError }}</p>
            <button class="secondary" type="button" :disabled="!!action || issuanceLoading"
              @click="retryIssuance">重试</button>
          </div>

          <template v-else-if="issuance">
            <p v-if="consistencyNotice" class="settlement-warning" role="alert">{{ consistencyNotice }}</p>

            <dl v-if="hasPayment" class="settlement-grid">
              <div class="settlement-wide"><dt>支付单号</dt><dd>{{ issuance.payment.paymentNo }}</dd></div>
              <div><dt>实付金额</dt><dd class="settlement-money">{{ money(issuance.payment.amountFen) }}</dd></div>
              <div><dt>支付时间</dt><dd><time :datetime="issuance.payment.paidAt">{{ timestamp(issuance.payment.paidAt) }}</time></dd></div>
              <div><dt>已出票</dt><dd>{{ issuance.issuedTicketCount }} 张</dd></div>
            </dl>
            <dl v-else class="settlement-grid">
              <div><dt>支付状态</dt><dd>{{ orderIsClosed ? '订单已关闭' : '未支付' }}</dd></div>
              <div><dt>应付金额</dt><dd class="settlement-money">{{ money(order.totalPriceFen) }}</dd></div>
              <div>
                <dt>支付截止</dt>
                <dd>
                  <time :datetime="order.payDeadlineAt">{{ timestamp(order.payDeadlineAt) }}</time>
                  <span v-if="!orderIsClosed" class="deadline-hint" :class="{ expired: deadlineExpired }">{{ deadlineHint }}</span>
                </dd>
              </div>
              <div><dt>出票情况</dt><dd>{{ issuance.issuedTicketCount === 0 ? '暂无出票' : `${issuance.issuedTicketCount} 张` }}</dd></div>
            </dl>

            <div v-if="hasPayment && issuance.tickets.length" class="tickets">
              <h4>出票明细</h4>
              <ul class="ticket-list">
                <li v-for="ticket in issuance.tickets" :key="ticket.ticketCode" class="ticket">
                  <div class="ticket-line">
                    <span class="ticket-ordinal">第 {{ ticket.ordinal }} 张</span>
                    <code class="ticket-code">{{ ticket.ticketCode }}</code>
                    <span class="ticket-state" :class="ticketStateClass(ticket)">
                      {{ ticketStateLabel(ticket) }}
                    </span>
                  </div>
                  <p class="ticket-meta">
                    {{ ticket.attractionName }} · {{ timestamp(ticket.startsAt) }} 至 {{ timestamp(ticket.endsAt) }}
                  </p>
                </li>
              </ul>
            </div>
            <p v-else-if="hasPayment" class="settlement-note">暂无出票</p>
          </template>
        </section>
      </div>
    </template>
  </section>
</template>

<style scoped>
.login-panel, .order-details {
  padding: clamp(19px, 4vw, 29px);
  border: 1px solid #dce6df;
  border-radius: 15px;
  background: #fcfdfc;
}
.login-panel { display: grid; gap: 17px; width: min(100%, 430px); margin-top: 24px; }
.login-panel h2 { font-size: 21px; }
.login-panel button { justify-self: start; min-width: 100px; }
.access-message { margin-top: 16px; }
.account-bar { display: flex; align-items: center; justify-content: flex-end; gap: 12px; margin-top: 18px; }
.account-bar span { color: #4e6558; overflow-wrap: anywhere; }
.account-bar .secondary { margin: 0; }
.order-search { margin-top: 14px; }
.message + .order-details { margin-top: 16px; }
.order-head { display: flex; align-items: flex-start; gap: 12px; justify-content: space-between; }
.order-head h2 { margin-top: 6px; font-size: clamp(20px, 4.5vw, 28px); overflow-wrap: anywhere; }
.order-head p, .order-details dt { color: #4e6558; font-size: 14px; }
.order-status {
  background: #f3ebd0; color: #624a16; font-weight: 650; font-size: 14px;
  border-radius: 8px; padding: 6px 10px; flex-shrink: 0;
}
.order-status.is-paid { background: #dcecdd; color: #1d4936; }
.order-status.is-pending { background: #f3ebd0; color: #624a16; }
.order-status.is-unknown { background: #fbe4dc; color: #8a2f18; border: 1px dashed #c4705a; }
.order-status.is-closed { background: #e4e9e5; color: #34473b; }
.order-status.is-review { background: #f3ebd0; color: #624a16; }
.order-status.is-refunding { background: #dde8f0; color: #1d3f5a; }
.order-status.is-refunded { background: #e4e9e5; color: #34473b; }
.policy-tag {
  display: inline-block; margin-left: 8px; padding: 1px 7px; border-radius: 5px;
  background: #edf3ee; color: #375447; font-size: 12px; font-weight: 650;
}
.refund-panel {
  display: grid; gap: 5px; margin-top: 16px; padding: 13px 15px;
  border: 1px solid #dde4df; border-radius: 10px; background: #f7faf7;
  font-size: 14px; line-height: 1.6;
}
.refund-panel strong { font-size: 15px; }
.refund-panel.is-warn { border-color: #ecd3b4; background: #fdf6ea; color: #7c4a12; }
.refund-panel.is-done { border-color: #cfe0c5; background: #f2f8ec; color: #2d4a24; }
.refund-panel .refund-state { color: #43564b; font-size: 13px; }
.closed-panel {
  display: grid; gap: 6px; margin-top: 16px; padding: 13px 15px;
  border: 1px solid #dde4df; border-radius: 10px; background: #f2f4f3;
}
.closed-panel p { display: flex; flex-wrap: wrap; gap: 8px; align-items: baseline; font-size: 14px; line-height: 1.6; }
.closed-key { color: #4e6558; }
.closed-value, .closed-panel time { font-weight: 650; color: #2c3f34; }
.quota-panel { margin-top: 18px; padding-top: 16px; border-top: 1px solid #e3ebe5; }
.quota-head { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; }
.quota-head h3 { margin: 0; font-size: 16px; }
.quota-code { color: #4e6558; font-size: 13px; letter-spacing: .04em; }
.quota-note { margin-top: 11px; color: #4e6558; font-size: 14px; line-height: 1.6; }
.quota-grid { display: flex; flex-wrap: wrap; gap: 12px 26px; margin: 11px 0 0; }
.quota-grid > div { flex: 1 1 100px; min-width: 0; }
.quota-grid dt { color: #4e6558; font-size: 13px; }
.quota-grid dd { margin-top: 3px; font-weight: 650; font-variant-numeric: tabular-nums; }
.quota-grid dd span { margin-left: 4px; color: #4e6558; font-size: 12px; font-weight: 500; }
.quota-grid .quota-available { color: #1d4936; }
.quota-error {
  margin-top: 11px; padding: 11px 13px; border: 1px solid #ebd4cb;
  border-radius: 10px; background: #fff8f5; color: #6f3524; font-size: 14px;
}
.quota-error p { margin-top: 4px; line-height: 1.55; }
.quota-error .secondary { margin-top: 10px; }
.order-summary, .order-meta { display: grid; gap: 14px; }
.order-summary {
  grid-template-columns: repeat(4, minmax(0, 1fr)); padding: 15px 16px;
  margin: 18px 0; background: #edf5ec; border-radius: 10px;
}
.order-meta { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.order-details dd { margin-top: 4px; line-height: 1.5; overflow-wrap: anywhere; }
.order-summary dd { font-weight: 650; font-variant-numeric: tabular-nums; }
.order-summary .order-total { color: #1d4936; font-size: 18px; }
.order-wide { grid-column: 1 / -1; }

.settlement {
  margin-top: 16px;
  padding: clamp(19px, 4vw, 29px);
  border: 1px solid #dce6df;
  border-radius: 15px;
  background: #fcfdfc;
}
.settlement-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.settlement-head h3 { margin: 0; font-size: 19px; }
.settlement h4 { margin: 0; font-size: 15px; }
.settlement-state {
  background: #eef1ee; color: #43564b; font-weight: 650; font-size: 13px;
  border-radius: 8px; padding: 5px 10px; flex-shrink: 0;
}
.settlement-state.is-paid { background: #dcecdd; color: #1d4936; }
.settlement-state.is-pending { background: #f3ebd0; color: #624a16; }
.settlement-state.is-unknown { background: #f1f4f1; color: #56695c; }
.settlement-grid {
  display: flex; flex-wrap: wrap; gap: 16px 30px;
  padding: 15px 16px; margin: 14px 0 0; background: #f2f6f2; border-radius: 10px;
}
.settlement-grid > div { flex: 1 1 170px; min-width: 0; }
.settlement-grid > .settlement-wide { flex: 1 1 100%; }
.settlement-grid dt { color: #4e6558; font-size: 14px; }
.settlement-grid dd {
  margin-top: 4px; font-weight: 650; line-height: 1.5;
  overflow-wrap: anywhere; font-variant-numeric: tabular-nums;
}
.settlement-grid .settlement-money { color: #1d4936; font-size: 18px; }
.deadline-hint { display: inline-block; margin-left: 6px; font-size: 13px; font-weight: 600; color: #624a16; }
.deadline-hint.expired { color: #8a2f18; }
.settlement-note { margin-top: 14px; color: #4e6558; font-size: 14px; line-height: 1.6; }
.settlement-unavailable {
  margin-top: 14px; padding: 17px 18px; border: 1px solid #ebd4cb;
  border-radius: 12px; background: #fff8f5; color: #6f3524;
}
.settlement-unavailable p { margin-top: 6px; line-height: 1.6; }
.settlement-unavailable .secondary { margin-top: 12px; }
.settlement-warning {
  margin-top: 14px; padding: 11px 14px; border-radius: 10px;
  background: #fdf1e4; border: 1px solid #ecd3b4; color: #7c4a12; font-size: 14px;
}
.tickets { margin-top: 18px; border-top: 1px solid #e3ebe5; padding-top: 16px; }
.ticket-list { list-style: none; margin: 11px 0 0; padding: 0; display: grid; gap: 9px; }
.ticket { padding: 12px 14px; border: 1px solid #dce6df; border-radius: 10px; background: #fafcfa; }
.ticket-line { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.ticket-ordinal { font-size: 13px; font-weight: 650; color: #375447; flex-shrink: 0; }
.ticket-code {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 14px;
  background: #edf3ee; border-radius: 5px; padding: 3px 7px; overflow-wrap: anywhere;
}
.ticket-state {
  margin-left: auto; font-size: 12px; font-weight: 650; color: #1d4936;
  background: #dcecdd; border-radius: 6px; padding: 3px 8px;
}
.ticket-state.is-used { background: #f3ebd0; color: #624a16; }
.ticket-state.is-review { background: #f3ebd0; color: #624a16; }
.ticket-state.is-void { background: #e4e9e5; color: #6b756e; text-decoration: line-through; }
.ticket-meta { margin-top: 7px; color: #4e6558; font-size: 13px; line-height: 1.55; overflow-wrap: anywhere; }

@media (max-width: 600px) {
  .order-summary { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .settlement-grid > div { flex: 1 1 130px; }
}
</style>
