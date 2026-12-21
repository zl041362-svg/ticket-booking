<template>
  <view class="page">
    <LoginForm
      v-if="needsLogin"
      title="登录后查看订单与支付"
      @logged-in="onLoggedIn"
    />

    <template v-else>
      <StateCard
        v-if="status === 'loading'"
        kind="loading"
        title="正在读取订单…"
        message="正在核对订单状态"
      />
      <StateCard
        v-else-if="status === 'error'"
        kind="error"
        title="订单读取失败"
        :message="error"
        retry-text="重新读取"
        :busy="loadBusy"
        @retry="load"
      />

      <template v-else-if="order">
        <view class="card">
          <view class="row">
            <text class="section-title">订单</text>
            <text class="pill" :class="statusClass">{{ statusLabel }}</text>
          </view>
          <text class="order-no mono" selectable>{{ order.orderNo }}</text>
          <text class="muted">{{ order.attractionName }} · {{ order.sessionCode }}</text>
          <text class="muted">{{ dateTime(order.startsAt) }} 至 {{ dateTime(order.endsAt) }} · 北京时间</text>
          <view class="divider"></view>
          <view class="row">
            <text class="muted tight">成交总额（订单快照）</text>
            <text class="price">{{ money(order.totalPriceFen) }}</text>
          </view>
          <text class="muted">{{ order.ticketTypeName }} · 成交单价 {{ money(order.unitPriceFen) }} × {{ order.quantity }} 张</text>
          <text class="muted">价格取自下单时的订单快照，不随后台改价变化。</text>
          <text class="muted">付款期限 {{ dateTime(order.payDeadlineAt) }} · 北京时间</text>
          <text class="muted">{{ order.refundRule }}</text>
          <view v-for="(restriction,i) in order.restrictions || []" :key="i" class="notice">
            <text>{{ restriction.kind === 'SALES_PAUSE' ? '暂停销售' : '临时闭园' }} {{ dateTime(restriction.start) }} 至 {{ dateTime(restriction.end) }}</text>
            <text>{{ restriction.reason }} · {{ restriction.notice }}</text>
            <text v-if="restriction.kind === 'SALES_PAUSE'">原订单在原期限内可付款，原票按原入园时段使用。</text>
          </view>
        </view>

        <view v-if="order.status === 'PENDING_PAYMENT'" class="card pay-card">
          <text class="section-title">模拟支付</text>
          <view class="row amount-row">
            <text class="muted tight">应付金额</text>
            <text class="amount">{{ amountText }}</text>
          </view>
          <text class="notice">{{ deadlineText }}</text>
          <text v-if="order.payReason === 'TEMPORARY_CLOSURE'" class="notice">临时闭园，暂停付款。可取消订单或在原期限内刷新重试。</text>
          <button class="btn primary block mt" :disabled="!canPay" @tap="pay">
            {{ payButtonText }}
          </button>
          <button
            v-if="needsVerify"
            class="btn block mt"
            :class="{ disabled: paying || checking }"
            :disabled="paying || checking"
            @tap="verifyPayment"
          >
            {{ checking ? '核对中…' : '核对支付结果' }}
          </button>
          <button
            class="btn cancel-btn block mt"
            :class="{ disabled: cancelling || cancelChecking || paying }"
            :disabled="cancelling || cancelChecking || paying"
            @tap="cancelOrder"
          >
            {{ cancelling ? '取消中…' : '取消订单' }}
          </button>
          <button
            v-if="cancelVerifyNeeded"
            class="btn block mt"
            :class="{ disabled: cancelChecking }"
            :disabled="cancelChecking"
            @tap="verifyCancel"
          >
            {{ cancelChecking ? '核对中…' : '核对取消结果' }}
          </button>
          <text class="hint left">
            点一次提交后按钮禁用；超时或 5xx 先重新查订单，仍待支付才用同一请求编号重试。
          </text>
        </view>

        <view v-else-if="order.status === 'PAID'" class="card">
          <view class="row">
            <text class="section-title">支付结果</text>
            <text class="pill ok">已支付</text>
          </view>
          <text v-if="!issuance" class="muted">正在读取支付与出票记录…</text>
          <TicketList v-if="issuance" :issuance="issuance" :use-state="useState" @select="openTicket" />
          <view v-if="usageText" class="row usage-row">
            <text class="muted tight">使用进度（已核销 / 总票数）</text>
            <text class="usage">{{ usageText }}</text>
          </view>
          <button class="btn primary block mt" @tap="goTickets(order.orderNo)">查看电子票列表</button>
          <button v-if="usable && debug" class="btn block mt" :class="{ disabled: replaying }" :disabled="replaying" @tap="replayPayment">
            {{ replaying ? '重复提交中…' : '重复提交原请求（幂等校验）' }}
          </button>
          <text v-if="replayResult" class="notice ok">{{ replayResult }}</text>

          <view v-if="refundOutcome" class="notice refund-outcome" :class="refundOutcome.kind">
            <text class="refund-outcome-title">{{ refundOutcome.title }}</text>
            <text class="refund-outcome-text">{{ refundOutcome.detail }}</text>
          </view>

          <view v-if="refundEligible" class="refund-box">
            <text class="section-title">申请整单退票</text>
            <text class="muted">成交退票规则：{{ order.refundRule }}</text>
            <text class="muted">整单全额退回 {{ money(order.totalPriceFen) }}，零手续费；提交后全部票码立即冻结、不可入园。</text>
            <text class="muted">管理员审核后发起模拟退款；驳回或退款失败会恢复为已支付并说明原因。</text>
            <textarea
              v-model="refundReason"
              class="field refund-reason"
              maxlength="255"
              :disabled="refunding || refundChecking || refundVerifyNeeded"
              placeholder="退票原因（可选，不超过 255 字）"
            />
            <text class="hint left">{{ refundReason.length }}/255</text>
            <button
              v-if="!refundVerifyNeeded"
              class="btn primary block mt"
              :class="{ disabled: !canApplyRefund }"
              :disabled="!canApplyRefund"
              @tap="applyRefund"
            >
              {{ refunding ? '提交中…' : '申请整单退票' }}
            </button>
            <button
              v-else
              class="btn block mt"
              :class="{ disabled: refundChecking }"
              :disabled="refundChecking"
              @tap="verifyRefund"
            >
              {{ refundChecking ? '核对中…' : '核对退票结果' }}
            </button>
            <text class="hint left">
              提交超时或服务异常时先核对订单与退票记录；确认仍未申请成功，才用同一请求编号与原内容重试。
            </text>
            <text v-if="!canApplyRefund && refundBlockedText" class="muted refund-blocked">{{ refundBlockedText }}</text>
          </view>
          <text v-else-if="refundBlockedText" class="muted refund-blocked">{{ refundBlockedText }}</text>
        </view>

        <view v-else-if="refundFrozen" class="card frozen-card">
          <view class="row">
            <text class="section-title">{{ frozenTitle }}</text>
            <text class="pill warn">{{ frozenShort }}</text>
          </view>
          <text class="notice">已冻结核销，票码暂停使用，办理期间不可入园；订单不可取消或再次申请。</text>
          <view class="kv">
            <text class="kv-key">退票单号</text>
            <text class="kv-val mono">{{ refundNoText }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">申请时间</text>
            <text class="kv-val">{{ refundAppliedText }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">申请原因</text>
            <text class="kv-val">{{ refundReasonText }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">退款金额</text>
            <text class="kv-val price">{{ money(order.totalPriceFen) }}</text>
          </view>
          <TicketList v-if="issuance" :issuance="issuance" :use-state="useState" @select="openTicket" />
          <text v-else class="muted">正在读取逐票状态…</text>
          <button
            v-if="refundVerifyNeeded"
            class="btn block mt"
            :class="{ disabled: refundChecking }"
            :disabled="refundChecking"
            @tap="verifyRefund"
          >
            {{ refundChecking ? '核对中…' : '核对退票结果' }}
          </button>
        </view>

        <view v-else-if="order.status === 'REFUNDED'" class="card refunded-card">
          <view class="row">
            <text class="section-title">退款已完成</text>
            <text class="pill gray">已退款</text>
          </view>
          <text class="notice">退款已完成，全部票码已作废，不能入园。</text>
          <view class="kv">
            <text class="kv-key">退票单号</text>
            <text class="kv-val mono">{{ refundNoText }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">退款时间</text>
            <text class="kv-val">{{ refundedAtText }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">退款金额</text>
            <text class="kv-val price">{{ refundAmountText }}</text>
          </view>
          <TicketList v-if="issuance" :issuance="issuance" :use-state="useState" @select="openTicket" />
          <text v-else class="muted">正在读取逐票状态…</text>
        </view>

        <view v-else-if="order.status === 'CLOSED'" class="card closed-card">
          <view class="row">
            <text class="section-title">订单已关闭</text>
            <text class="pill gray">已关闭</text>
          </view>
          <view class="kv">
            <text class="kv-key">关闭原因</text>
            <text class="kv-val">{{ closeReasonText }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">关闭时间</text>
            <text class="kv-val">{{ closedAtText }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">订单号</text>
            <text class="kv-val mono">{{ order.orderNo }}</text>
          </view>
          <text class="muted">已关闭订单不能支付；如需出行请重新下单。</text>
        </view>

        <view v-else class="card">
          <text class="section-title">订单状态：{{ statusLabel }}</text>
          <text class="muted">该订单当前不可支付。可回到首页按订单号重新查询。</text>
        </view>
        <NearbyPanel v-if="nearbyVisible && order.status === 'PAID' && issuance && issuance.payment" :session-code="order.sessionCode" />

        <view v-if="refund && refund.history && refund.history.length" class="card">
          <text class="section-title">退票申请记录</text>
          <view v-for="item in refund.history" :key="item.refundNo" class="mt">
            <view class="row">
              <text>第 {{ item.attemptNo }} 次申请</text>
              <text>{{ refundStatusText(item.status) }}</text>
            </view>
            <text class="hint left mono">退票单号 {{ item.refundNo }}</text>
            <text v-if="item.applyReason" class="hint left">申请原因 {{ item.applyReason }}</text>
          </view>
        </view>

        <view v-if="message" class="card message" :class="messageKind">
          <text class="msg-text">{{ message }}</text>
        </view>
      </template>
    </template>
  </view>
</template>

<script>
import {
  applyRefund as submitRefundApplication, cancelOrder, fetchIssuance, fetchOrder, fetchRefund,
  fetchRefundByRequest, payOrder,
} from '../../api/booking.js'
import {
  orderUseState, refundPolicyCode, refundStatusText, validIssuance, validRefundApplication,
  validRefundProgress,
} from '../../services/contracts.js'
import {
  beijingDateTime, beijingDateTimeFull, money, orderStorageKeys, parseInstant, validOrder,
} from '../../services/booking.js'
import { clearSession, loadSession } from '../../services/session-store.js'
import {
  loadPaymentAttempt, newPaymentRequestId, savePaymentAttempt, clearPaymentAttempt,
  loadCancelRequest, newCancelRequestId, saveCancelRequest,
  forgetRefundAttempt, loadRefundAttempt, newRefundRequestId, saveRefundAttempt,
} from '../../services/payment.js'
import StateCard from '../../components/StateCard.vue'
import TicketList from '../../components/TicketList.vue'
import LoginForm from '../../components/LoginForm.vue'
import NearbyPanel from '../../components/NearbyPanel.vue'

const STATUS_LABELS = {
  PENDING_PAYMENT: '待支付',
  PAID: '已支付',
  CLOSED: '已关闭',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
  REFUND_REVIEWING: '退票审核中',
  REFUNDING: '退款处理中',
  REFUNDED: '已退款',
}

const CLOSE_REASONS = {
  CANCELLED_BY_TOURIST: '游客主动取消',
  PAYMENT_TIMEOUT: '超时未支付自动关闭',
}

function confirmCancel() {
  return new Promise((resolve) => {
    uni.showModal({
      title: '取消订单',
      content: '取消后订单立即关闭、预留票额释放，且不能恢复。确定取消吗？',
      confirmText: '确认取消',
      cancelText: '暂不取消',
      success: (res) => resolve(!!res.confirm),
      fail: () => resolve(false),
    })
  })
}

function confirmRefund(amountText) {
  return new Promise((resolve) => {
    uni.showModal({
      title: '申请整单退票',
      content: '将按成交额 ' + amountText + ' 整单退款，零手续费。提交后全部票码立即冻结、不可入园，需管理员审核。确定申请吗？',
      confirmText: '确认申请',
      cancelText: '再想想',
      success: (res) => resolve(!!res.confirm),
      fail: () => resolve(false),
    })
  })
}

function privateOrderState() {
  return {
    status: 'loading',
    error: '',
    loadBusy: false,
    order: null,
    issuance: null,
    paying: false,
    checking: false,
    replaying: false,
    needsVerify: false,
    attempt: null,
    message: '',
    messageKind: '',
    replayResult: '',
    cancelling: false,
    cancelChecking: false,
    cancelRequestId: '',
    cancelVerifyNeeded: false,
    refund: null,
    refundLatest: null,
    refundReason: '',
    refunding: false,
    refundChecking: false,
    refundVerifyNeeded: false,
    refundAttempt: null,
    refundLoadError: '',
  }
}

export default {
  components: { StateCard, TicketList, LoginForm, NearbyPanel },
  data() {
    return {
      orderNo: '',
      viewer: null,
      needsLogin: false,
      ...privateOrderState(),
      debug: typeof process !== 'undefined' && process.env.NODE_ENV === 'development',
      tick: Date.now(),
      timer: null,
      nearbyVisible: true,
    }
  },
  computed: {
    amountText() {
      return this.order ? money(this.order.totalPriceFen) : ''
    },
    payButtonText() {
      return this.paying ? '支付中…' : '模拟支付 ' + this.amountText
    },
    deadlinePassed() {
      return !!this.order && parseInstant(this.order.payDeadlineAt) <= this.tick
    },
    deadlineText() {
      if (!this.order) return ''
      if (this.deadlinePassed) return '已超过支付截止时间。'
      const remaining = Math.max(0, Math.ceil((parseInstant(this.order.payDeadlineAt) - this.tick) / 1000))
      const minutes = Math.floor(remaining / 60)
      const seconds = String(remaining % 60).padStart(2, '0')
      return '剩余支付时间 ' + minutes + ' 分 ' + seconds + ' 秒（到期当刻起不可支付）'
    },
    canPay() {
      return this.order && this.order.status === 'PENDING_PAYMENT' &&
        this.order.canPay !== false && !this.paying && !this.checking && !this.deadlinePassed
    },
    statusLabel() {
      return (this.order && STATUS_LABELS[this.order.status]) || (this.order && this.order.status) || '—'
    },
    statusClass() {
      if (!this.order) return 'gray'
      if (this.order.status === 'PAID') return 'ok'
      if (this.order.status === 'PENDING_PAYMENT') return 'warn'
      if (this.order.status === 'REFUND_REVIEWING' || this.order.status === 'REFUNDING') return 'warn'
      return 'gray'
    },
    closeReasonText() {
      if (!this.order) return '—'
      return CLOSE_REASONS[this.order.closeReason] || this.order.closeReason || '未提供关闭原因'
    },
    closedAtText() {
      if (!this.order || !this.order.closedAt) return '—'
      return beijingDateTimeFull(this.order.closedAt) + ' · 北京时间'
    },
    useState() {
      return orderUseState(this.order)
    },
    usable() {
      return this.useState === 'USABLE'
    },
    refundFrozen() {
      return this.useState === 'REFUND_FROZEN'
    },
    frozenTitle() {
      return this.order && this.order.status === 'REFUNDING' ? '退款办理中' : '退票审核中'
    },
    frozenShort() {
      return this.order && this.order.status === 'REFUNDING' ? '退款中' : '审核中'
    },
    refundNoText() {
      return (this.refundLatest && this.refundLatest.refundNo) || '—'
    },
    refundAppliedText() {
      if (!this.refundLatest || !this.refundLatest.appliedAt) return '—'
      return beijingDateTimeFull(this.refundLatest.appliedAt) + ' · 北京时间'
    },
    refundReasonText() {
      if (!this.refundLatest) return '—'
      return this.refundLatest.applyReason || '未填写'
    },
    refundedAtText() {
      const value = (this.order && this.order.refundedAt) ||
        (this.refundLatest && this.refundLatest.refund && this.refundLatest.refund.refundedAt)
      return value ? beijingDateTimeFull(value) + ' · 北京时间' : '—'
    },
    refundAmountText() {
      const refund = this.refundLatest && this.refundLatest.refund
      if (refund && Number.isSafeInteger(refund.amountFen)) return money(refund.amountFen)
      return this.order ? money(this.order.totalPriceFen) : '—'
    },
    startsPassed() {
      return !!this.order && parseInstant(this.order.startsAt) <= this.tick
    },
    hasUsedTickets() {
      return !!(this.issuance && Array.isArray(this.issuance.tickets) &&
        this.issuance.tickets.some((ticket) => ticket.status !== 'UNUSED'))
    },
    // M2.3：逐票核销进度，直接取自出票结果里的 status，不缓存。
    usageText() {
      const tickets = this.issuance && this.issuance.tickets
      if (!tickets || !tickets.length) return ''
      const used = tickets.filter((ticket) => ticket.status === 'USED').length
      return used + '/' + tickets.length
    },
    // 申请入口门禁：契约按 useState=USABLE + 订单快照策略；若后端显式给 refundable 则以它为准。
    refundEligible() {
      if (!this.order || this.order.status !== 'PAID' || !this.usable) return false
      if (this.order.refundable === false) return false
      if (this.order.refundable === true) return true
      return refundPolicyCode(this.order) === 'FULL_REFUND_BEFORE_START'
    },
    canApplyRefund() {
      return this.refundEligible && !this.startsPassed && !this.hasUsedTickets &&
        !this.refunding && !this.refundChecking && !this.refundVerifyNeeded
    },
    refundBlockedText() {
      if (!this.order || this.order.status !== 'PAID') return ''
      if (this.order.refundBlockedReason) return this.order.refundBlockedReason
      if (this.order.refundable === false) return '该订单当前不可申请退票。'
      const policy = refundPolicyCode(this.order)
      const policyInfo = this.order.refundPolicy
      const policyReason = policyInfo && typeof policyInfo === 'object' && typeof policyInfo.reason === 'string'
        ? policyInfo.reason : ''
      if (policy === 'NO_REFUND') return policyReason || '该订单按成交退票规则不可退。'
      if (policy !== 'FULL_REFUND_BEFORE_START') {
        return policyReason || '该订单成交时没有可识别的结构化退票策略，无法在线申请，请联系工作人员处理。'
      }
      if (this.startsPassed) return '场次已开始，不能申请整单退票。'
      if (this.hasUsedTickets) return '订单中有已核销票，不能整单退票。'
      if (this.refundLoadError) return this.refundLoadError
      return ''
    },
    refundOutcome() {
      const latest = this.refundLatest
      if (!this.order || this.order.status !== 'PAID' || !latest) return null
      if (latest.status === 'REJECTED') {
        const reviewedAt = latest.review && latest.review.reviewedAt
        const reason = (latest.review && latest.review.reason) || '管理员未填写原因'
        return {
          kind: 'warn',
          title: '退票申请已驳回，订单恢复为已支付',
          detail: (reviewedAt ? beijingDateTimeFull(reviewedAt) + ' · ' : '') + reason,
        }
      }
      if (latest.status === 'FAILED') {
        const code = latest.processing && latest.processing.lastErrorCode
        const reason = code === 'REFUND_FAILED' ? '模拟退款渠道失败' : (code || '未提供错误码')
        return {
          kind: 'error',
          title: '退款处理失败，订单恢复为已支付',
          detail: '原因：' + reason + '。票码已恢复可用，可重新申请退票。',
        }
      }
      return null
    },
  },
  onLoad(query) {
    this.orderNo = (query && typeof query.orderNo === 'string') ? query.orderNo.trim() : ''
    if (!this.orderNo) {
      this.status = 'error'
      this.error = '缺少订单号，请从首页「我的订单与电子票」进入。'
      return
    }
    this.viewer = loadSession()
    if (!this.viewer) {
      this.needsLogin = true
      return
    }
    this.startClock()
    this.load()
  },
  onShow() {
    this.nearbyVisible = true
    const current = loadSession()
    if (this.viewer?.token !== current?.token) {
      Object.assign(this, privateOrderState())
      this.viewer = current
      this.needsLogin = !current
      if (current) { this.startClock(); this.load() }
      return
    }
    // 契约 §2.5：回到前台必须重查订单与出票，不能沿用内存里的旧状态。
    if (this.order && !this.loadBusy && !this.paying && !this.checking && !this.cancelling &&
        !this.cancelChecking && !this.refunding && !this.refundChecking) {
      this.load(true)
    }
  },
  onUnload() {
    this.nearbyVisible = false
    this.viewer = null
    clearInterval(this.timer)
  },
  onHide() {
    this.nearbyVisible = false
  },
  onPullDownRefresh() {
    this.load(true).finally(() => uni.stopPullDownRefresh())
  },
  methods: {
    dateTime: beijingDateTime,
    money,
    refundStatusText,
    startClock() {
      if (this.timer) return
      this.timer = setInterval(() => {
        this.tick = Date.now()
        if (this.viewer) this.activeViewer()
      }, 1000)
    },
    activeViewer() {
      const viewer = this.viewer
      if (!viewer) return null
      if (!Number.isFinite(parseInstant(viewer.expiresAt)) || parseInstant(viewer.expiresAt) <= Date.now()) {
        this.handleUnauthorized()
        return null
      }
      return viewer
    },
    onLoggedIn(viewer) {
      Object.assign(this, privateOrderState())
      this.viewer = viewer
      this.needsLogin = false
      this.message = ''
      this.startClock()
      this.load()
    },
    async load(silent = false) {
      const viewer = this.activeViewer()
      if (!viewer || this.loadBusy) return
      this.loadBusy = true
      if (!silent && !this.order) this.status = 'loading'
      this.error = ''
      try {
        const res = await fetchOrder(this.orderNo, viewer.token)
        if (this.viewer !== viewer) return
        if (res.statusCode === 401) {
          this.handleUnauthorized()
          return
        }
        if (res.statusCode === 200 && validOrder(res.data) &&
            res.data.orderNo.toUpperCase() === this.orderNo.toUpperCase()) {
          this.order = res.data
          this.status = 'ready'
          this.saveLatest(res.data.orderNo)
          const paidFamily = ['PAID', 'REFUND_REVIEWING', 'REFUNDING', 'REFUNDED'].includes(res.data.status)
          if (paidFamily) {
            // M2.2：退款两态也要读逐票状态；退票记录与订单同时刷新。
            await Promise.all([this.loadIssuance(true), this.loadRefundProgress(true)])
          } else {
            this.issuance = null
            this.refund = null
            this.refundLatest = null
          }
          return
        }
        if (res.statusCode === 404) {
          this.status = 'error'
          this.error = '未查到该订单（404）。订单号仅能由下单账户本人查询。'
          return
        }
        this.status = 'error'
        this.error = (res.data && res.data.detail) || `订单读取失败（${res.statusCode}），请稍后重试。`
      } catch (err) {
        if (this.viewer !== viewer) return
        if (!silent || !this.order) {
          this.status = 'error'
          this.error = '无法连接订单服务（' + ((err && err.errMsg) || '网络错误') + '），请稍后重试。'
        }
      } finally {
        if (this.viewer === viewer) this.loadBusy = false
      }
    },
    saveLatest(orderNo) {
      if (!this.viewer) return
      try {
        uni.setStorageSync(orderStorageKeys(this.viewer).latest, orderNo)
      } catch (e) {
        // 本地存储不可用不影响本次查看。
      }
    },
    handleUnauthorized() {
      const saved = loadSession()
      if (!saved || saved.token === this.viewer?.token) clearSession()
      this.viewer = null
      this.needsLogin = true
      Object.assign(this, privateOrderState())
      this.message = '登录已失效，请重新登录后继续。'
      this.messageKind = 'warn'
    },
    ensureAttempt() {
      if (!this.viewer || !this.order) return null
      if (this.attempt) return this.attempt
      const amountFen = this.order.totalPriceFen
      let attempt = loadPaymentAttempt(this.viewer, this.order.orderNo)
      if (!attempt || attempt.amountFen !== amountFen) {
        attempt = { requestId: newPaymentRequestId(), amountFen, createdAt: new Date().toISOString() }
        if (!savePaymentAttempt(this.viewer, this.order.orderNo, attempt)) return null
      }
      this.attempt = attempt
      return attempt
    },
    requestPayment(attempt, viewer) {
      return payOrder(this.order.orderNo, {
        requestId: attempt.requestId,
        amountFen: attempt.amountFen,
      }, viewer.token)
    },
    async pay() {
      if (!this.canPay) return
      const viewer = this.activeViewer()
      if (!viewer) return
      const attempt = this.ensureAttempt()
      if (!attempt) {
        this.message = '无法保存支付请求编号，本次未提交。请检查小程序存储后重试。'
        this.messageKind = 'error'
        return
      }
      this.paying = true
      this.message = ''
      this.messageKind = ''
      this.needsVerify = false
      try {
        const res = await this.requestPayment(attempt, viewer)
        if (this.viewer !== viewer) return
        const outcome = await this.handlePaymentResponse(res, attempt, viewer)
        if (outcome === 'recover') {
          await this.recoverAfterUncertain('支付请求没有收到明确响应，先核对订单是否已支付…', attempt, viewer)
        }
      } catch (err) {
        if (this.viewer !== viewer) return
        await this.recoverAfterUncertain('支付请求超时或网络中断，先核对订单是否已支付…', attempt, viewer)
      } finally {
        if (this.viewer === viewer) this.paying = false
      }
    },
    async verifyPayment() {
      if (this.paying || this.checking) return
      const viewer = this.activeViewer()
      if (!viewer || !this.order) return
      const attempt = this.attempt || loadPaymentAttempt(viewer, this.order.orderNo)
      if (!attempt) {
        this.message = '本地没有原支付请求可核对，请直接点「模拟支付」发起一次。'
        this.messageKind = 'warn'
        return
      }
      this.attempt = attempt
      this.paying = true
      try {
        await this.recoverAfterUncertain('正在核对支付结果…', attempt, viewer)
      } finally {
        if (this.viewer === viewer) this.paying = false
      }
    },
    ensureCancelRequest() {
      if (!this.cancelRequestId) {
        const saved = this.viewer ? loadCancelRequest(this.viewer, this.order.orderNo) : ''
        const requestId = saved || newCancelRequestId()
        if (!saved && (!this.viewer || !saveCancelRequest(this.viewer, this.order.orderNo, requestId))) {
          return ''
        }
        this.cancelRequestId = requestId
      }
      return this.cancelRequestId
    },
    async cancelOrder() {
      if (this.cancelling || this.cancelChecking || this.paying) return
      if (!this.order || this.order.status !== 'PENDING_PAYMENT') return
      const viewer = this.activeViewer()
      if (!viewer) return
      const confirmed = await confirmCancel()
      if (this.viewer !== viewer) return
      if (!confirmed) return
      this.cancelling = true
      this.cancelVerifyNeeded = false
      this.message = ''
      this.messageKind = ''
      try {
        const requestId = this.ensureCancelRequest()
        if (!requestId) {
          this.message = '无法保存取消请求编号，本次未提交。请检查小程序存储后重试。'
          this.messageKind = 'error'
          return
        }
        const res = await cancelOrder(this.order.orderNo, requestId, viewer.token)
        if (this.viewer !== viewer) return
        const outcome = await this.handleCancelResponse(res, viewer)
        if (outcome === 'recover') {
          await this.recoverCancel('取消请求没有收到明确响应，先重新查订单…', viewer)
        }
      } catch (err) {
        if (this.viewer !== viewer) return
        await this.recoverCancel('取消请求超时或网络中断，先重新查订单…', viewer)
      } finally {
        if (this.viewer === viewer) this.cancelling = false
      }
    },
    async verifyCancel() {
      if (this.cancelChecking) return
      const viewer = this.activeViewer()
      if (!viewer || !this.order) return
      this.cancelChecking = true
      try {
        await this.recoverCancel('正在核对取消结果…', viewer)
      } finally {
        if (this.viewer === viewer) this.cancelChecking = false
      }
    },
    // 返回 'done' | 'recover' | 'stop'
    async handleCancelResponse(res, viewer) {
      if (res.statusCode === 200 && validOrder(res.data) &&
          res.data.orderNo.toUpperCase() === this.orderNo.toUpperCase()) {
        if (res.data.status === 'CLOSED') {
          this.applyClosed(res.data)
          return 'done'
        }
        this.order = res.data
        this.message = '取消请求已受理，但订单状态仍为 ' +
          (STATUS_LABELS[res.data.status] || res.data.status) + '，请稍后刷新。'
        this.messageKind = 'warn'
        return 'done'
      }
      if (res.statusCode === 401) {
        this.handleUnauthorized()
        this.message = '登录已失效，请重新登录。登录后会自动重新读取原订单，不会重发取消请求。'
        this.messageKind = 'warn'
        return 'stop'
      }
      if (res.statusCode === 404) {
        this.message = '本单暂时无法在线取消，请稍后再试。'
        this.messageKind = 'error'
        return 'stop'
      }
      if (res.statusCode >= 500) return 'recover'
      this.message = (res.data && res.data.detail) || `取消失败（${res.statusCode}），请稍后再试。`
      this.messageKind = 'error'
      return 'stop'
    },
    async recoverCancel(text, viewer) {
      this.message = text
      this.messageKind = 'warn'
      let orderRes = null
      try {
        orderRes = await fetchOrder(this.order.orderNo, viewer.token)
      } catch (err) {
        if (this.viewer !== viewer) return
        orderRes = null
      }
      if (this.viewer !== viewer) return
      if (orderRes && orderRes.statusCode === 401) {
        this.handleUnauthorized()
        return
      }
      if (orderRes && orderRes.statusCode === 200 && validOrder(orderRes.data) &&
          orderRes.data.orderNo.toUpperCase() === this.orderNo.toUpperCase()) {
        this.order = orderRes.data
        if (orderRes.data.status === 'CLOSED') {
          this.applyClosed(orderRes.data)
          return
        }
        if (orderRes.data.status === 'PAID') {
          this.message = '订单已支付，取消未生效。'
          this.messageKind = 'warn'
          this.cancelVerifyNeeded = false
          return
        }
      }
      if (!orderRes || orderRes.statusCode !== 200 || !validOrder(orderRes.data) ||
          orderRes.data.orderNo.toUpperCase() !== this.orderNo.toUpperCase() ||
          orderRes.data.status !== 'PENDING_PAYMENT') {
        this.cancelVerifyNeeded = true
        this.message = '订单状态暂时查不清。请稍后点「核对取消结果」，确认仍待支付后才会重试原请求。'
        this.messageKind = 'warn'
        return
      }
      // 查明仍待支付后，复用持久化的同一请求编号。
      const requestId = this.cancelRequestId || this.ensureCancelRequest()
      if (!requestId) {
        this.cancelVerifyNeeded = true
        this.message = '无法读取取消请求编号，请检查小程序存储后再核对。'
        this.messageKind = 'error'
        return
      }
      try {
        this.message = '核对结果：订单仍待支付。使用同一请求编号重试一次…'
        const retry = await cancelOrder(this.order.orderNo, requestId, viewer.token)
        if (this.viewer !== viewer) return
        const outcome = await this.handleCancelResponse(retry, viewer)
        if (outcome === 'recover') {
          this.cancelVerifyNeeded = true
          this.message = '取消结果仍未确认。请稍后点「核对取消结果」，系统会复用同一请求编号。'
          this.messageKind = 'warn'
        }
      } catch (err) {
        if (this.viewer !== viewer) return
        this.cancelVerifyNeeded = true
        this.message = '取消结果未确认（网络仍不可用）。请稍后点「核对取消结果」，系统会复用同一请求编号。'
        this.messageKind = 'warn'
      }
    },
    applyClosed(order) {
      this.order = order
      this.cancelVerifyNeeded = false
      this.message = '订单已关闭：' +
        (CLOSE_REASONS[order.closeReason] || order.closeReason || '未提供原因') +
        ' · ' + beijingDateTimeFull(order.closedAt)
      this.messageKind = 'ok'
      this.saveLatest(order.orderNo)
    },

    // ---- M2.2 整单退票 ----
    ensureRefundAttempt() {
      if (this.refundAttempt) return this.refundAttempt
      if (!this.viewer || !this.order) return null
      let attempt = loadRefundAttempt(this.viewer, this.order.orderNo)
      if (attempt) {
        // 结果未知时沿用原请求编号与原原因，绝不按输入框新内容重发。
        this.refundReason = attempt.reason || ''
      } else {
        const reason = String(this.refundReason || '').trim().slice(0, 255)
        attempt = { requestId: newRefundRequestId(), reason, createdAt: new Date().toISOString() }
        if (!saveRefundAttempt(this.viewer, this.order.orderNo, attempt)) return null
      }
      this.refundAttempt = attempt
      return attempt
    },
    clearRefundAttempt() {
      this.refundAttempt = null
      if (this.viewer && this.order) forgetRefundAttempt(this.viewer, this.order.orderNo)
    },
    applyRefundApplication(data) {
      this.refundLatest = {
        refundNo: data.refundNo,
        status: data.status,
        attemptNo: data.attemptNo,
        appliedAt: data.appliedAt,
        applyReason: data.applyReason || '',
        review: data.review || null,
        processing: data.processing || null,
        refund: data.refund || null,
      }
      const orderStatus = data.orderStatus || 'REFUND_REVIEWING'
      this.order = { ...this.order, status: orderStatus, useState: orderUseState({ status: orderStatus }) }
    },
    async loadRefundProgress(silent) {
      const viewer = this.viewer
      if (!this.order || !this.viewer) return
      this.refundLoadError = ''
      try {
        const res = await fetchRefund(this.order.orderNo, this.viewer.token)
        if (this.viewer !== viewer) return
        if (res.statusCode === 401) {
          this.handleUnauthorized()
          return
        }
        if (res.statusCode === 200 && validRefundProgress(res.data, this.orderNo)) {
          this.refund = res.data
          this.refundLatest = res.data.latest || null
          if (res.data.orderStatus && this.order && res.data.orderStatus !== this.order.status) {
            this.order = {
              ...this.order,
              status: res.data.orderStatus,
              useState: res.data.useState || orderUseState({ status: res.data.orderStatus }),
              refundedAt: res.data.refundedAt || this.order.refundedAt,
            }
          }
          this.settleRefundAttempt()
          return
        }
        if (res.statusCode === 404) {
          this.refund = null
          this.refundLatest = null
          return
        }
        if (!silent) {
          this.refundLoadError = '退票记录读取失败（' + res.statusCode + '），请下拉刷新。'
        }
      } catch (err) {
        if (this.viewer !== viewer) return
        if (!silent) this.refundLoadError = '退票记录读取失败，请稍后刷新。'
      }
    },
    settleRefundAttempt() {
      const latest = this.refundLatest
      if (!latest) return
      // 终态申请不再改变；下一轮申请必须换新标识（契约 §2.3）。
      if (latest.status === 'REJECTED' || latest.status === 'FAILED' || latest.status === 'SUCCEEDED') {
        this.clearRefundAttempt()
        this.refundVerifyNeeded = false
      }
    },
    async applyRefund() {
      if (!this.canApplyRefund) return
      const viewer = this.activeViewer()
      if (!viewer) return
      const confirmed = await confirmRefund(this.amountText)
      if (this.viewer !== viewer) return
      if (!confirmed) return
      this.refunding = true
      this.message = ''
      this.messageKind = ''
      this.refundVerifyNeeded = false
      try {
        const attempt = this.ensureRefundAttempt()
        if (!attempt) {
          this.message = '无法保存退票请求编号，本次未提交。请检查小程序存储后重试。'
          this.messageKind = 'error'
          return
        }
        const body = { requestId: attempt.requestId }
        if (attempt.reason) body.reason = attempt.reason
        const res = await submitRefundApplication(this.order.orderNo, body, viewer.token)
        if (this.viewer !== viewer) return
        const outcome = await this.handleRefundResponse(res, viewer)
        if (outcome === 'recover') {
          await this.recoverRefund('退票申请没有收到明确响应，先核对订单与退票记录…', viewer)
        }
      } catch (err) {
        if (this.viewer !== viewer) return
        await this.recoverRefund('退票申请超时或网络中断，先核对订单与退票记录…', viewer)
      } finally {
        if (this.viewer === viewer) this.refunding = false
      }
    },
    async verifyRefund() {
      if (this.refunding || this.refundChecking) return
      const viewer = this.activeViewer()
      if (!viewer || !this.order) return
      this.refundChecking = true
      try {
        await this.recoverRefund('正在核对退票申请结果…', viewer)
      } finally {
        if (this.viewer === viewer) this.refundChecking = false
      }
    },
    // 返回 'done' | 'recover' | 'stop'
    async handleRefundResponse(res, viewer) {
      const data = res.data || {}
      const code = data.code || ''
      if ((res.statusCode === 201 || res.statusCode === 200) && validRefundApplication(data, this.orderNo)) {
        this.applyRefundApplication(data)
        this.message = data.replayed
          ? '该退票申请此前已提交成功（原结果）：退票单号 ' + data.refundNo + '。'
          : '退票申请已提交，退票单号 ' + data.refundNo + '，等待管理员审核。'
        this.messageKind = 'ok'
        this.refundVerifyNeeded = false
        this.clearRefundAttempt()
        await Promise.all([this.loadRefundProgress(true), this.loadIssuance(true)])
        return 'done'
      }
      if (res.statusCode === 401) {
        this.handleUnauthorized()
        this.message = '登录已失效，请重新登录。登录后会自动重新读取原订单，不会重发退票申请。'
        this.messageKind = 'warn'
        return 'stop'
      }
      if (res.statusCode === 409) {
        if (code === 'REQUEST_CONFLICT') {
          // 不直接换标识重发：先按订单号核对当前退票记录。
          this.message = '该请求编号已用于其他内容（REQUEST_CONFLICT）。已按订单号核对当前退票记录；如仍可申请，请重新提交（会使用新请求编号）。'
          this.messageKind = 'warn'
          this.clearRefundAttempt()
          await this.load(true)
          return 'stop'
        }
        // 状态/资格类 409：本次未写入，停止重试并刷新真实状态。
        this.clearRefundAttempt()
        this.message = data.detail || '当前状态不能申请退票（' + (code || '409') + '）。'
        this.messageKind = 'warn'
        await this.load(true)
        return 'stop'
      }
      if (res.statusCode === 400) {
        this.clearRefundAttempt()
        this.message = data.detail || '退票申请内容不合法（400），请修改后重试。'
        this.messageKind = 'error'
        return 'stop'
      }
      if (res.statusCode === 404) {
        this.message = '未查到该订单（404）。订单号仅能由下单账户本人申请退票。'
        this.messageKind = 'error'
        return 'stop'
      }
      if (res.statusCode === 403) {
        this.message = data.detail || '当前角色无权申请退票（403）。'
        this.messageKind = 'error'
        return 'stop'
      }
      if (res.statusCode === 503) {
        this.message = data.detail || '服务端时钟异常（503），请稍后再试。'
        this.messageKind = 'warn'
        await this.load(true)
        return 'stop'
      }
      if (res.statusCode >= 500) return 'recover'
      this.message = data.detail || `退票申请失败（${res.statusCode}），请稍后再试。`
      this.messageKind = 'error'
      return 'stop'
    },
    async recoverRefund(text, viewer) {
      this.message = text
      this.messageKind = 'warn'
      try {
        const attempt = this.refundAttempt ||
          (this.viewer && this.order ? loadRefundAttempt(this.viewer, this.order.orderNo) : null)
        if (attempt) {
          this.refundAttempt = attempt
          this.refundReason = attempt.reason || ''
        }
        const [orderRes, appRes, progressRes] = await Promise.all([
          fetchOrder(this.order.orderNo, viewer.token).catch(() => null),
          attempt ? fetchRefundByRequest(attempt.requestId, viewer.token).catch(() => null) : Promise.resolve(null),
          fetchRefund(this.order.orderNo, viewer.token).catch(() => null),
        ])
        if (this.viewer !== viewer) return
        if ([orderRes, appRes, progressRes].some((res) => res && res.statusCode === 401)) {
          this.handleUnauthorized()
          return
        }
        if (orderRes && orderRes.statusCode === 200 && validOrder(orderRes.data) &&
            orderRes.data.orderNo.toUpperCase() === this.orderNo.toUpperCase()) {
          this.order = orderRes.data
        }
        if (progressRes && progressRes.statusCode === 200 && validRefundProgress(progressRes.data, this.orderNo)) {
          this.refund = progressRes.data
          this.refundLatest = progressRes.data.latest || null
          if (this.order && progressRes.data.orderStatus && progressRes.data.orderStatus !== this.order.status) {
            this.order = {
              ...this.order,
              status: progressRes.data.orderStatus,
              useState: progressRes.data.useState || orderUseState({ status: progressRes.data.orderStatus }),
              refundedAt: progressRes.data.refundedAt || this.order.refundedAt,
            }
          }
        }
        // 1) 按原请求标识查到了申请：说明提交已成功，本次不重发。
        if (appRes && appRes.statusCode === 200 && validRefundApplication(appRes.data) &&
            appRes.data.orderNo.toUpperCase() === this.orderNo.toUpperCase()) {
          this.applyRefundApplication(appRes.data)
          this.refundVerifyNeeded = false
          this.message = '已查到原退票申请：' + appRes.data.refundNo +
            '（' + refundStatusText(appRes.data.status) + '），本次不重发。'
          this.messageKind = 'ok'
          this.clearRefundAttempt()
          await Promise.all([this.loadRefundProgress(true), this.loadIssuance(true)])
          return
        }
        // 2) 订单已进入退款两态或已退款：不重发。
        if (this.order && ['REFUND_REVIEWING', 'REFUNDING', 'REFUNDED'].includes(this.order.status)) {
          this.refundVerifyNeeded = false
          this.message = '订单已进入「' + (STATUS_LABELS[this.order.status] || this.order.status) + '」，本次不重发申请。'
          this.messageKind = 'ok'
          this.clearRefundAttempt()
          await Promise.all([this.loadRefundProgress(true), this.loadIssuance(true)])
          return
        }
        // 3) 已有在办申请（可能是本机此前提交）：不重发。
        if (this.refundLatest &&
            (this.refundLatest.status === 'PENDING_REVIEW' || this.refundLatest.status === 'APPROVED')) {
          this.refundVerifyNeeded = false
          this.message = '该订单已有在办退票申请（' + refundStatusText(this.refundLatest.status) + '），本次不重发。'
          this.messageKind = 'warn'
          this.clearRefundAttempt()
          return
        }
        // 4) 仍为已支付且可申请、且按原标识未查到申请：用原标识 + 原原因重试一次。
        if (this.order && this.order.status === 'PAID' && this.refundEligible && attempt) {
          this.message = '核对结果：订单仍已支付且未查到退票申请，使用同一请求编号与原内容重试一次…'
          const body = { requestId: attempt.requestId }
          if (attempt.reason) body.reason = attempt.reason
          try {
            const retry = await submitRefundApplication(this.order.orderNo, body, viewer.token)
            if (this.viewer !== viewer) return
            const outcome = await this.handleRefundResponse(retry, viewer)
            if (outcome === 'recover') {
              this.refundVerifyNeeded = true
              this.message = '退票结果仍未确认。请稍后点「核对退票结果」，系统会复用同一请求编号。'
              this.messageKind = 'warn'
            }
          } catch (err) {
            if (this.viewer !== viewer) return
            this.refundVerifyNeeded = true
            this.message = '退票结果未确认（网络仍不可用）。请稍后点「核对退票结果」，系统会复用同一请求编号。'
            this.messageKind = 'warn'
          }
          return
        }
        this.refundVerifyNeeded = true
        this.message = '暂未查到退票申请结果，请稍后点「核对退票结果」。'
        this.messageKind = 'warn'
      } catch (err) {
        if (this.viewer !== viewer) return
        this.refundVerifyNeeded = true
        this.message = '退票结果未确认（网络仍不可用）。请稍后点「核对退票结果」，系统会复用同一请求编号。'
        this.messageKind = 'warn'
      }
    },

    // 返回 'done' | 'recover' | 'stop'
    async handlePaymentResponse(res, attempt, viewer) {
      if (res.statusCode === 200) {
        if (validIssuance(res.data, this.orderNo) && res.data.payment) {
          this.applyPaid(res.data, attempt, '', false)
          return 'done'
        }
        return 'recover'
      }
      if (res.statusCode === 401) {
        this.handleUnauthorized()
        return 'stop'
      }
      const data = res.data || {}
      const code = data.code || ''
      if (res.statusCode === 409) {
        if (code === 'REQUEST_CONFLICT') {
          clearPaymentAttempt(viewer, this.order.orderNo)
          this.attempt = null
          this.message = '请求已用于其他内容（REQUEST_CONFLICT）。已丢弃原请求编号，正在核对订单状态…'
          this.messageKind = 'warn'
          return 'recover'
        }
        if (code === 'ORDER_ALREADY_PAID') {
          this.message = '订单已支付（ORDER_ALREADY_PAID），正在刷新到已支付状态…'
          this.messageKind = 'ok'
          await this.loadPaidState()
          return 'done'
        }
        if (code === 'AMOUNT_MISMATCH') {
          this.message = '支付金额与订单应付金额不一致（AMOUNT_MISMATCH），请刷新订单后重试。'
          this.messageKind = 'error'
          await this.load(true)
          return 'stop'
        }
        if (code === 'TEMPORARY_CLOSURE') {
          this.message = '临时闭园，暂不可付款。'
          this.messageKind = 'error'
          await this.load(true)
          return 'stop'
        }
        if (code === 'PAYMENT_EXPIRED') {
          this.message = '订单已超过支付截止时间（PAYMENT_EXPIRED），不能再支付。'
          this.messageKind = 'error'
          await this.load(true)
          return 'stop'
        }
        this.message = data.detail || '支付被拒绝（409），请稍后重试。'
        this.messageKind = 'error'
        return 'stop'
      }
      if (res.statusCode >= 500) return 'recover'
      if (res.statusCode === 404) {
        this.message = '当前暂时无法支付，请刷新订单后重试。'
        this.messageKind = 'error'
        return 'stop'
      }
      this.message = data.detail || `支付失败（${res.statusCode}），请稍后重试。`
      this.messageKind = 'error'
      return 'stop'
    },
    async recoverAfterUncertain(text, attempt, viewer) {
      if (this.checking) return
      this.checking = true
      this.message = text
      this.messageKind = 'warn'
      try {
        const issuanceRes = await fetchIssuance(this.order.orderNo, viewer.token).catch(() => null)
        if (this.viewer !== viewer) return
        if (issuanceRes && issuanceRes.statusCode === 401) {
          this.handleUnauthorized()
          return
        }
        if (issuanceRes && issuanceRes.statusCode === 200 &&
            validIssuance(issuanceRes.data, this.orderNo) && issuanceRes.data.payment) {
          this.applyPaid(issuanceRes.data, attempt, '已确认支付成功（通过出票结果补查），直接进入电子票。', true)
          this.needsVerify = false
          return
        }
        const orderRes = await fetchOrder(this.order.orderNo, viewer.token).catch(() => null)
        if (this.viewer !== viewer) return
        if (orderRes && orderRes.statusCode === 401) {
          this.handleUnauthorized()
          return
        }
        if (!orderRes || orderRes.statusCode !== 200 || !validOrder(orderRes.data) ||
            orderRes.data.orderNo.toUpperCase() !== this.orderNo.toUpperCase()) {
          this.needsVerify = true
          this.message = '暂未查到支付结果，请稍后再核对。'
          return
        }
        this.order = orderRes.data
        if (this.order.status === 'PAID') {
          await this.loadPaidState(true)
          this.needsVerify = false
          return
        }
        if (this.order.status !== 'PENDING_PAYMENT' || this.deadlinePassed ||
            this.attempt?.requestId !== attempt.requestId) {
          this.needsVerify = false
          return
        }
        // 仍待支付：用原 requestId + 原金额重试一次
        this.message = '核对结果：订单仍待支付。使用原请求编号与原金额重试一次…'
        const retry = await this.requestPayment(attempt, viewer)
        if (this.viewer !== viewer) return
        const outcome = await this.handlePaymentResponse(retry, attempt, viewer)
        if (outcome === 'recover') {
          this.needsVerify = true
          this.message = '支付结果仍未确认。请稍后点「核对支付结果」，系统不会改用新请求编号。'
          this.messageKind = 'warn'
        }
      } catch (err) {
        if (this.viewer !== viewer) return
        this.needsVerify = true
        this.message = '支付结果未确认（网络仍不可用）。请稍后点「核对支付结果」，系统会复用原请求编号与原金额。'
        this.messageKind = 'warn'
      } finally {
        if (this.viewer === viewer) this.checking = false
      }
    },
    async loadPaidState(autoGo = false) {
      const viewer = this.viewer
      if (!this.order || !this.viewer) return
      try {
        const res = await fetchIssuance(this.order.orderNo, this.viewer.token)
        if (this.viewer !== viewer) return
        if (res.statusCode === 401) {
          this.handleUnauthorized()
          return
        }
        if (res.statusCode === 200 && validIssuance(res.data, this.orderNo)) {
          if (res.data.payment) this.applyPaid(res.data, this.attempt, '', autoGo)
          else {
            this.issuance = res.data
            this.message = '订单状态为已支付，但出票结果为空，请稍后刷新。'
            this.messageKind = 'warn'
          }
          return
        }
        this.message = '订单已支付，但出票记录读取失败，请稍后刷新。'
        this.messageKind = 'warn'
      } catch (err) {
        if (this.viewer !== viewer) return
        this.message = '订单已支付，但出票记录读取失败，请稍后刷新。'
        this.messageKind = 'warn'
      }
    },
    applyPaid(issuance, attempt, note, autoGo) {
      this.issuance = issuance
      this.order = { ...this.order, status: 'PAID', useState: 'USABLE' }
      this.saveLatest(issuance.orderNo)
      const paymentNo = issuance.payment ? issuance.payment.paymentNo : ''
      const replay = !!(attempt && attempt.paymentNo && paymentNo && attempt.paymentNo === paymentNo)
      if (attempt) {
        attempt.paymentNo = paymentNo
        this.attempt = attempt
        savePaymentAttempt(this.viewer, issuance.orderNo, attempt)
      }
      this.message = replay
        ? '已支付，这是原结果：支付号 ' + paymentNo + '（同一请求编号重放，未产生新支付）。'
        : (note || '支付成功，电子票已生成。')
      this.messageKind = 'ok'
      if (autoGo) this.goTickets(issuance.orderNo)
    },
    async loadIssuance(silent) {
      const viewer = this.viewer
      if (!this.order || !this.viewer) return
      try {
        const res = await fetchIssuance(this.order.orderNo, this.viewer.token)
        if (this.viewer !== viewer) return
        if (res.statusCode === 401) {
          this.handleUnauthorized()
          return
        }
        if (res.statusCode === 200 && validIssuance(res.data, this.orderNo)) this.issuance = res.data
      } catch (err) {
        if (this.viewer !== viewer) return
        if (!silent) {
          this.message = '出票记录读取失败，请稍后刷新。'
          this.messageKind = 'warn'
        }
      }
    },
    async replayPayment() {
      if (this.replaying) return
      const viewer = this.activeViewer()
      if (!viewer || !this.order) return
      const attempt = this.attempt || loadPaymentAttempt(viewer, this.order.orderNo)
      if (!attempt) {
        this.replayResult = '本地没有保存原请求编号，无法做幂等校验（可重新发起支付验证 ORDER_ALREADY_PAID）。'
        return
      }
      this.replaying = true
      this.replayResult = ''
      try {
        const res = await this.requestPayment(attempt, viewer)
        if (this.viewer !== viewer) return
        if (res.statusCode === 200 && validIssuance(res.data, this.orderNo) && res.data.payment) {
          const previous = this.issuance && this.issuance.payment ? this.issuance.payment.paymentNo : ''
          const current = res.data.payment.paymentNo
          const same = previous && previous === current
          this.replayResult = 'HTTP 200 · 支付号 ' + current + ' · 与原支付号' +
            (same ? '一致，未产生新支付。' : (previous ? '不一致，请检查。' : '（本次首次记录）'))
          this.issuance = res.data
          this.attempt = { ...attempt, paymentNo: current }
          savePaymentAttempt(viewer, this.order.orderNo, this.attempt)
        } else {
          const data = res.data || {}
          this.replayResult = `HTTP ${res.statusCode} · ${data.code || ''} ${data.detail || ''}`
        }
      } catch (err) {
        if (this.viewer !== viewer) return
        this.replayResult = '网络错误，未完成幂等校验。'
      } finally {
        if (this.viewer === viewer) this.replaying = false
      }
    },
    goTickets(orderNo) {
      uni.navigateTo({ url: '/pages/tickets/tickets?orderNo=' + encodeURIComponent(orderNo) })
    },
    openTicket(ticket) {
      const query = [
        'orderNo=' + encodeURIComponent(this.order.orderNo),
        'ordinal=' + encodeURIComponent(String(ticket.ordinal)),
      ].join('&')
      uni.navigateTo({ url: '/pages/ticket/ticket?' + query })
    },
  },
}
</script>

<style>
.order-no {
  display: block;
  margin-top: 10rpx;
  font-size: 32rpx;
  font-weight: 650;
}

.tight {
  margin-top: 0;
}

.price {
  font-size: 30rpx;
  font-weight: 650;
  color: #184991;
}

.usage-row {
  margin-top: 16rpx;
}

.usage {
  font-size: 30rpx;
  font-weight: 650;
  color: #184991;
}

.amount {
  font-size: 46rpx;
  font-weight: 700;
  color: #d93025;
}

.amount-row {
  margin-top: 16rpx;
}

.pay-card {
  border-left: 7rpx solid #1f5fd8;
}

.closed-card {
  border-left: 7rpx solid #8a919c;
}

.frozen-card {
  border-left: 7rpx solid #c37223;
}

.refunded-card {
  border-left: 7rpx solid #1c7a45;
}

.refund-box {
  margin-top: 26rpx;
  padding-top: 20rpx;
  border-top: 1rpx solid #eef1f5;
}

.refund-box .section-title {
  display: block;
  margin-bottom: 10rpx;
}

.refund-reason {
  display: block;
  width: 100%;
  min-height: 120rpx;
  margin-top: 14rpx;
  padding: 16rpx;
  box-sizing: border-box;
  border: 1rpx solid #dde3ec;
  border-radius: 12rpx;
  background: #f8fafd;
  font-size: 26rpx;
  line-height: 1.5;
}

.refund-outcome {
  display: block;
  margin-top: 22rpx;
}

.refund-outcome-title {
  display: block;
  font-size: 28rpx;
  font-weight: 650;
}

.refund-outcome-text {
  display: block;
  margin-top: 6rpx;
  font-size: 25rpx;
  line-height: 1.5;
}

.refund-outcome.warn {
  background: #fffaf0;
  border-left: 7rpx solid #c37223;
}

.refund-outcome.error {
  background: #fff5f4;
  border-left: 7rpx solid #d93025;
}

.refund-blocked {
  display: block;
  margin-top: 20rpx;
}

.cancel-btn {
  background: #fff1f0;
  color: #b3261e;
}

.kv {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 20rpx;
  padding: 10rpx 0;
  border-bottom: 1rpx solid #f0f2f5;
}

.kv-key {
  flex: 0 0 auto;
  font-size: 24rpx;
  color: #8a919c;
}

.kv-val {
  flex: 1;
  text-align: right;
  font-size: 26rpx;
  word-break: break-all;
}

.hint.left {
  text-align: left;
}

.message {
  border-left: 7rpx solid #a9b7ca;
}

.message.ok {
  border-left-color: #1c7a45;
  background: #f2fbf5;
}

.message.warn {
  border-left-color: #c37223;
  background: #fffaf0;
}

.message.error {
  border-left-color: #d93025;
  background: #fff5f4;
}

.message .msg-text {
  font-size: 26rpx;
  line-height: 1.6;
  word-break: break-all;
}

.notice.ok {
  color: #1c7a45;
}
</style>
