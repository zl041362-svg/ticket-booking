<template>
  <view>
    <view class="booking-card account">
      <view v-if="viewer" class="row">
        <view>
          <text class="section-title">游客账户</text>
          <text class="muted">{{ viewer.username }}</text>
        </view>
        <button class="action outline compact" :disabled="authBusy || orderBusy" @tap="signOut">退出登录</button>
      </view>
      <view v-else>
        <text class="section-title">游客登录</text>
        <input v-model="username" class="field" maxlength="24" placeholder="游客用户名" />
        <input v-model="password" class="field" password maxlength="128" placeholder="密码（注册至少 8 位）" />
        <view class="actions">
          <button class="action main" :loading="authBusy && !registering" :disabled="authBusy" @tap="authenticate(false)">登录</button>
          <button class="action outline" :loading="authBusy && registering" :disabled="authBusy" @tap="authenticate(true)">注册并登录</button>
        </view>
      </view>
      <text v-if="authMessage" class="notice">{{ authMessage }}</text>
    </view>

    <view v-if="viewer && pending" class="booking-card recovery">
      <text class="section-title">下单结果待确认</text>
      <text class="muted">场次 {{ pending.sessionCode }} · {{ pending.quantity }} 张</text>
      <text class="notice">{{ orderMessage || '请先查询原订单，避免再次占票。' }}</text>
      <view class="actions">
        <button class="action main" :disabled="orderBusy" @tap="checkPending">查原订单</button>
        <button v-if="canReplay" class="action outline" :disabled="orderBusy" @tap="sendPending">重试原请求</button>
      </view>
    </view>

    <view v-if="viewer && order" class="booking-card order">
      <view class="row">
        <text class="section-title">订单详情</text>
        <text class="status-pill">{{ statusLabel }}</text>
      </view>
      <text class="muted">订单号</text>
      <text class="order-no" selectable>{{ order.orderNo }}</text>
      <text class="muted">{{ order.attractionName }} · {{ order.sessionCode }}</text>
      <text class="muted">{{ dateTime(order.startsAt) }} 至 {{ dateTime(order.endsAt) }} · 北京时间</text>
      <view class="row order-summary">
        <text>成交总额（订单快照）</text>
        <text class="price">{{ formatMoney(order.totalPriceFen) }}</text>
      </view>
      <text class="muted">{{ order.ticketTypeName }} · 成交单价 {{ formatMoney(order.unitPriceFen) }} × {{ order.quantity }} 张</text>
      <text class="muted">成交价按下单时的订单快照记录，不随票种现价变化。</text>
      <text class="muted">付款期限 {{ dateTime(order.payDeadlineAt) }} · 北京时间</text>
      <text v-if="order.status === 'PENDING_PAYMENT'" class="deadline">{{ countdown }}</text>
      <text class="muted">{{ order.refundRule }}</text>
      <button class="action outline" @tap="copyOrderNumber">复制订单号</button>
      <button class="action main" @tap="openOrderPage">
        {{ order.status === 'PENDING_PAYMENT' ? '去支付 / 查看电子票' : '查看电子票' }}
      </button>
    </view>

    <view v-if="sessionReady && !pending" class="booking-card">
      <text class="section-title">选票并预订</text>
      <view v-for="(restriction,i) in restrictions" :key="i" class="notice">
        <text>{{ restriction.kind === 'SALES_PAUSE' ? '暂停销售' : '临时闭园' }} {{ dateTime(restriction.start) }} 至 {{ dateTime(restriction.end) }}</text>
        <text>{{ restriction.reason }} · {{ restriction.notice }}</text>
      </view>
      <text v-if="typesBusy" class="muted">正在读取票种…</text>
      <view v-else-if="typesError">
        <text class="notice">{{ typesError }}</text>
        <button class="action outline" @tap="loadTicketTypes">重试票种查询</button>
      </view>
      <text v-else-if="!ticketTypes.length" class="muted">本场暂无可售票种。</text>
      <view v-else>
        <view class="tickets">
          <button v-for="ticket in ticketTypes" :key="ticket.code" class="ticket"
            :class="{ selected: ticket.code === selectedCode }" :disabled="orderBusy" @tap="selectTicket(ticket.code)">
            <text>{{ ticket.name }}</text>
            <text class="price-label">当前票价</text>
            <text class="price">{{ formatMoney(ticket.unitPriceFen) }}</text>
          </button>
        </view>
        <text class="muted">票价为后台最新配置（当前票价）；提交订单后按订单快照锁定金额，之后改价不影响已成交订单。</text>
        <text v-if="selectedTicket" class="muted">{{ selectedTicket.refundRule }}</text>
        <view class="row quantity-row">
          <text>数量</text>
          <view class="stepper">
            <button class="step" aria-label="减少一张" :disabled="quantity <= 1 || orderBusy" @tap="quantity -= 1">−</button>
            <text class="quantity">{{ quantity }}</text>
            <button class="step" aria-label="增加一张" :disabled="orderBusy" @tap="quantity += 1">+</button>
          </view>
        </view>
        <view class="row order-summary">
          <text>应付金额（按当前票价）</text>
          <text class="price">{{ estimate }}</text>
        </view>
        <text v-if="bookReason === 'TEMPORARY_CLOSURE'" class="notice">临时闭园，本场暂不可购票。</text>
        <text v-else-if="bookReason === 'SALES_PAUSED'" class="notice">本场暂停销售。</text>
        <text v-else-if="bookReason === 'SALES_CLOSED'" class="notice">本场已停售。</text>
        <text v-else-if="selectedTicket && selectedTicket.refundPolicyCode === 'LEGACY_UNSPECIFIED'" class="notice">退票条件待确认，请选择其他票种。</text>
        <text v-else-if="!available" class="notice">本场余票已用完。</text>
        <text v-else-if="!viewer" class="muted">登录后可提交本次预订。</text>
        <view v-if="quantity > available || bookReason" class="shortage">
          <text class="notice">本场无法一次购买 {{ quantity }} 张，不能跨场合并。</text>
          <text v-if="scheduleState === 'loading'" class="muted">正在查询当天其他场次…</text>
          <text v-else-if="scheduleState === 'error'" class="muted">暂时无法查询其他场次，请下拉刷新。</text>
          <template v-else-if="alternatives.length">
            <text class="muted">当天还有以下场次可选，换场后请确认票价与退票规则。</text>
            <button v-for="option in alternatives" :key="option.sessionCode" class="action outline alternative"
              :disabled="orderBusy" @tap="switchSession(option)">
              {{ option.time }} · {{ option.ticket.name }} {{ formatMoney(option.ticket.unitPriceFen) }} · 余 {{ option.available }} 张 ›
            </button>
          </template>
          <text v-else class="muted">当天没有余票足够的同票种场次，请减少数量或返回日历改日。</text>
        </view>
        <button v-if="viewer" class="action main" :disabled="!canBook" :loading="orderBusy" @tap="submitBooking">提交订单</button>
        <text v-if="bookingMessage" class="notice">{{ bookingMessage }}</text>
      </view>
    </view>

    <view v-if="viewer" class="booking-card">
      <text class="section-title">查询我的订单</text>
      <input v-model="orderLookup" class="field" maxlength="100" placeholder="输入订单号" />
      <button class="action outline" :disabled="orderBusy || !orderLookup.trim()" @tap="queryEnteredOrder">查询订单</button>
      <text v-if="orderMessage && !pending" class="notice">{{ orderMessage }}</text>
    </view>
  </view>
</template>

<script>
import { resolveBaseUrl } from '../config/index.js'
import {
  fetchOrder, fetchOrderByRequest, fetchTicketTypes, login, logout, placeOrder, register,
} from '../api/booking.js'
import {
  beijingDateTime, matchesRequest, money, newRequestId, orderStorageKeys, parseInstant, validOrder, validTicketTypes,
} from '../services/booking.js'
import { clearSession, loadSession, saveSession } from '../services/session-store.js'

const rejectedOrderCodes = {
  400: ['INVALID_INPUT', 'OFFER_REQUIRED'],
  403: ['FORBIDDEN'],
  404: ['NOT_FOUND'],
  409: ['OFFER_CHANGED', 'POLICY_UNCONFIRMED', 'SALES_PAUSED', 'TEMPORARY_CLOSURE', 'REQUEST_CONFLICT', 'SALES_CLOSED', 'QUOTA_INSUFFICIENT'],
}

export default {
  props: {
    sessionCode: { type: String, required: true },
    bookReason: { type: String, default: '' },
    restrictions: { type: Array, default: () => [] },
    sessionReady: { type: Boolean, required: true },
    available: { type: Number, required: true },
    initialQuantity: { type: Number, default: 1 },
    initialTicket: { type: String, default: '' },
    sameDay: { type: Array, default: () => [] },
    scheduleState: { type: String, default: '' },
  },
  emits: ['quota-changed'],
  data() {
    return {
      username: '', password: '', viewer: null,
      authBusy: false, registering: false, authMessage: '',
      ticketTypes: [], selectedCode: '', quantity: 1, typesBusy: false, typesError: '',
      pending: null, canReplay: false, orderBusy: false, orderMessage: '', orderLookup: '', order: null,
      bookingMessage: '', recoveryLoaded: false,
      tick: Date.now(), serverOffset: 0, timer: null,
    }
  },
  computed: {
    alternatives() {
      if (!this.selectedCode || (!this.bookReason && this.quantity <= this.available)) return []
      return this.sameDay
        .filter(slot => slot.open && slot.sessionCode !== this.sessionCode && slot.available >= this.quantity)
        .map(slot => ({ ...slot, ticket: slot.ticketTypes.find(type => type.code === this.selectedCode) }))
        .filter(slot => slot.ticket)
    },
    selectedTicket() { return this.ticketTypes.find((ticket) => ticket.code === this.selectedCode) },
    estimate() { return this.selectedTicket ? money(this.selectedTicket.unitPriceFen * this.quantity) : '—' },
    canBook() {
      return this.sessionReady && this.viewer && !this.bookReason && this.selectedTicket &&
        ['FULL_REFUND_BEFORE_START', 'NO_REFUND'].includes(this.selectedTicket.refundPolicyCode) && this.quantity >= 1 &&
        this.quantity <= this.available && !this.orderBusy && !this.authBusy && !this.pending && this.recoveryLoaded
    },
    statusLabel() {
      const labels = { PENDING_PAYMENT: '待支付', PAID: '已支付', CANCELLED: '已取消', EXPIRED: '已过期' }
      return (this.order && labels[this.order.status]) || this.order?.status
    },
    countdown() {
      const remaining = Math.max(0, Math.ceil((parseInstant(this.order.payDeadlineAt) - this.tick - this.serverOffset) / 1000))
      if (!remaining) return '支付时间已到，请刷新订单'
      return '剩余 ' + Math.floor(remaining / 60) + ' 分 ' + String(remaining % 60).padStart(2, '0') + ' 秒'
    },
  },
  mounted() {
    this.quantity = this.initialQuantity
    this.selectedCode = this.initialTicket
    this.loadTicketTypes()
    this.timer = setInterval(() => { this.tick = Date.now() }, 1000)
    this.restoreSession()
  },
  beforeUnmount() {
    clearInterval(this.timer)
  },
  methods: {
    dateTime: beijingDateTime,
    formatMoney: money,
    switchSession(option) {
      if (this.pending || this.orderBusy || !this.alternatives.some(slot => slot.sessionCode === option.sessionCode)) return
      uni.redirectTo({
        url: '/pages/index/index?code=' + encodeURIComponent(option.sessionCode) +
          '&quantity=' + this.quantity + '&ticket=' + encodeURIComponent(this.selectedCode),
      })
    },
    async loadTicketTypes() {
      if (this.typesBusy) return
      this.typesBusy = true
      this.typesError = ''
      const origin = resolveBaseUrl()
      try {
        const res = await fetchTicketTypes(this.sessionCode)
        if (origin !== resolveBaseUrl()) return
        if (res.statusCode !== 200 || !validTicketTypes(res.data, this.sessionCode)) {
          this.typesError = res.data?.detail || '无法读取场次票种，请稍后重试。'
          this.ticketTypes = []
          return
        }
        this.ticketTypes = res.data.ticketTypes
        if (this.selectedCode && !this.selectedTicket) {
          this.bookingMessage = '所选票种已不可用，请重新选择。'
          return
        }
        if (!this.selectedTicket) this.selectedCode = this.ticketTypes[0]?.code || ''
      } catch {
        this.typesError = '无法连接票种服务，请检查网络后重试。'
        this.ticketTypes = []
      } finally {
        this.typesBusy = false
      }
    },
    selectTicket(code) {
      this.selectedCode = code
      this.bookingMessage = ''
    },
    async authenticate(createAccount) {
      if (this.authBusy || this.viewer) return
      const username = this.username.trim()
      if (!/^[a-zA-Z0-9_]{4,24}$/.test(username) || this.password.length < (createAccount ? 8 : 6)) {
        this.authMessage = createAccount ? '用户名用 4 至 24 位英文字母、数字或下划线，注册密码至少 8 位。' : '用户名或登录密码格式不正确。'
        return
      }
      const credentials = { username, password: this.password }
      const origin = resolveBaseUrl()
      this.authBusy = true
      this.registering = createAccount
      this.authMessage = ''
      try {
        if (createAccount) {
          const result = await register(credentials)
          if (result.statusCode !== 201) {
            this.authMessage = result.data?.detail || '注册失败，请检查用户名后重试。'
            return
          }
        }
        if (origin !== resolveBaseUrl()) {
          this.authMessage = '服务地址已经变更，请重新登录。'
          return
        }
        const res = await login(credentials)
        if (res.statusCode !== 200) {
          this.authMessage = res.data?.detail || '登录失败，请检查用户名和密码。'
          return
        }
        if (origin !== resolveBaseUrl() || res.data?.role !== 'TOURIST' ||
            typeof res.data.username !== 'string' || typeof res.data.token !== 'string' ||
            !res.data.token || !Number.isFinite(Date.parse(res.data.expiresAt))) {
          this.authMessage = '登录响应无效，请重试。'
          return
        }
        this.calibrateClock(res)
        this.viewer = { ...res.data, origin }
        saveSession(this.viewer)
        this.username = res.data.username
        this.password = ''
        await this.restoreOrder()
      } catch {
        this.authMessage = '账户服务或本地记录暂时无法访问，请稍后重试。'
      } finally {
        this.authBusy = false
      }
    },
    async signOut() {
      const viewer = this.activeViewer()
      if (!viewer || this.authBusy || this.orderBusy) return
      this.authBusy = true
      this.authMessage = ''
      try {
        const res = await logout(viewer.token)
        if (res.statusCode === 204 || res.statusCode === 401) {
          this.clearViewer()
        } else {
          this.authMessage = res.data?.detail || '退出失败，请稍后重试。'
        }
      } catch {
        this.authMessage = '无法确认退出结果，请恢复网络后重试。'
      } finally {
        this.authBusy = false
      }
    },
    clearViewer(message = '') {
      clearSession()
      this.viewer = null
      this.pending = null
      this.canReplay = false
      this.order = null
      this.orderLookup = ''
      this.orderMessage = ''
      this.bookingMessage = ''
      this.recoveryLoaded = false
      this.authMessage = message
    },
    activeViewer() {
      if (!this.viewer) return null
      if (this.viewer.origin !== resolveBaseUrl() ||
          parseInstant(this.viewer.expiresAt) <= Date.now() + this.serverOffset) {
        this.clearViewer('会话已失效，请重新登录。')
      }
      return this.viewer
    },
    async restoreSession() {
      const stored = loadSession()
      if (!stored) return
      this.viewer = stored
      this.username = stored.username
      try {
        await this.restoreOrder()
      } catch (e) {
        this.recoveryLoaded = true
        this.authMessage = '本地订单记录读取失败，可重新查询订单。'
      }
    },
    openOrderPage() {
      if (!this.order) return
      uni.navigateTo({ url: '/pages/order/order?orderNo=' + encodeURIComponent(this.order.orderNo) })
    },
    calibrateClock(res) {
      if (Number.isFinite(res.serverTime)) this.serverOffset = res.serverTime + res.elapsed / 2 - Date.now()
      this.tick = Date.now()
    },
    async restoreOrder() {
      const { pending, latest } = orderStorageKeys(this.viewer)
      this.pending = uni.getStorageSync(pending) || null
      this.recoveryLoaded = true
      if (this.pending) {
        await this.checkPending()
        return
      }
      const orderNo = uni.getStorageSync(latest)
      if (orderNo) await this.queryOrder(orderNo)
    },
    refreshOnShow() {
      const current = loadSession()
      if (current?.token !== this.viewer?.token) {
        this.viewer = null
        this.order = this.pending = null
        this.orderLookup = this.orderMessage = this.bookingMessage = ''
        this.recoveryLoaded = false
        if (current) this.restoreSession()
        return
      }
      const viewer = this.activeViewer()
      if (!viewer || this.orderBusy || this.authBusy) return
      if (this.pending) this.checkPending()
      else if (this.order) this.queryOrder(this.order.orderNo)
    },
    async submitBooking() {
      const viewer = this.activeViewer()
      if (!viewer || !this.canBook) return
      this.bookingMessage = ''
      const pending = {
        requestId: newRequestId(),
        sessionCode: this.sessionCode,
        ticketTypeCode: this.selectedCode,
        quantity: this.quantity,
        expectedUnitPriceFen: this.selectedTicket.unitPriceFen,
        expectedPolicyCode: this.selectedTicket.refundPolicyCode,
      }
      try {
        uni.setStorageSync(orderStorageKeys(viewer).pending, pending)
      } catch {
        this.bookingMessage = '无法保存下单记录，本次尚未提交。请检查小程序存储后重试。'
        return
      }
      this.pending = pending
      await this.sendPending()
    },
    async sendPending() {
      await this.withOrderRequest(async (viewer) => {
        const pending = this.pending
        this.canReplay = false
        const res = await placeOrder(pending, viewer.token)
        if (!this.acceptResponse(viewer, res)) return
        if ([200, 201].includes(res.statusCode) && matchesRequest(res.data, pending)) {
          this.showOrder(res.data)
          this.finishPending(viewer)
          this.$emit('quota-changed')
          uni.showToast({ title: '订单已预留', icon: 'success' })
        } else if (rejectedOrderCodes[res.statusCode]?.includes(res.data?.code)) {
          this.finishPending(viewer, false)
          if (res.data.code === 'OFFER_CHANGED' && res.data.latestOffer) {
            const offer = res.data.latestOffer
            const type = this.ticketTypes.find(item => item.code === pending.ticketTypeCode)
            if (type) Object.assign(type, offer)
            this.bookingMessage = '报价已变更为 ' + money(offer.unitPriceFen) + ' / 张，' + offer.refundRule + '。确认后请重新提交。'
            return
          }
          this.bookingMessage = res.data?.detail || '未能创建订单，请刷新后再试。'
          this.$emit('quota-changed')
        } else {
          this.orderMessage = '暂未收到明确的下单结果，请先查询原订单。'
        }
      })
    },
    async checkPending() {
      await this.withOrderRequest(async (viewer) => {
        const pending = this.pending
        this.canReplay = false
        const res = await fetchOrderByRequest(pending.requestId, viewer.token)
        if (!this.acceptResponse(viewer, res)) return
        if (res.statusCode === 200 && matchesRequest(res.data, pending)) {
          this.showOrder(res.data)
          this.finishPending(viewer)
          this.$emit('quota-changed')
        } else if (res.statusCode === 404 && res.data?.code === 'NOT_FOUND') {
          this.canReplay = true
          this.orderMessage = '暂未查到此订单。可以重试原请求，系统会复用原编号。'
        } else {
          this.orderMessage = res.data?.detail || '暂时无法确认原订单，请再试一次查询。'
        }
      })
    },
    async queryEnteredOrder() {
      const orderNo = this.orderLookup.trim()
      if (orderNo) await this.queryOrder(orderNo)
    },
    async queryOrder(orderNo) {
      await this.withOrderRequest(async (viewer) => {
        const res = await fetchOrder(orderNo, viewer.token)
        if (!this.acceptResponse(viewer, res)) return
        if (res.statusCode === 200 && validOrder(res.data) &&
            res.data.orderNo.toUpperCase() === orderNo.toUpperCase()) {
          this.showOrder(res.data)
        } else {
          this.order = null
          this.orderMessage = res.data?.detail || '未查到该订单，请核对订单号。'
        }
      })
    },
    async withOrderRequest(action) {
      const viewer = this.activeViewer()
      if (!viewer || this.orderBusy) return
      this.orderBusy = true
      this.orderMessage = ''
      try {
        await action(viewer)
      } catch {
        if (viewer === this.viewer) {
          this.orderMessage = this.pending ? '连接中断，请先查询原订单再重试。' : '无法连接订单服务，请检查网络后重试。'
        }
      } finally {
        this.orderBusy = false
      }
    },
    acceptResponse(viewer, res) {
      if (viewer !== this.viewer || viewer.origin !== resolveBaseUrl()) return false
      if (res.statusCode === 401) {
        this.clearViewer('会话已失效。请重新登录原账户以继续查询。')
        return false
      }
      this.calibrateClock(res)
      return true
    },
    showOrder(order) {
      this.order = order
      this.orderLookup = order.orderNo
    },
    finishPending(viewer, confirmed = true) {
      const keys = orderStorageKeys(viewer)
      try {
        if (confirmed) uni.setStorageSync(keys.latest, this.order.orderNo)
        uni.removeStorageSync(keys.pending)
        this.pending = null
      } catch {
        this.orderMessage = '本地记录未能更新，可以再次查询原订单。'
      }
      this.canReplay = false
    },
    copyOrderNumber() {
      uni.setClipboardData({ data: this.order.orderNo })
    },
  },
}
</script>

<style scoped>
.booking-card {
  padding: 28rpx 30rpx;
  margin-bottom: 24rpx;
  border-radius: 20rpx;
  background: #fff;
  box-shadow: 0 4rpx 16rpx rgba(15, 35, 95, 0.06);
}
.section-title {
  display: block;
  font-size: 34rpx;
  font-weight: 650;
}
.row, .actions, .stepper, .tickets {
  display: flex;
  align-items: center;
  gap: 16rpx;
}
.row {
  justify-content: space-between;
}
.actions, .tickets {
  margin-top: 14rpx;
}
.actions .action, .ticket {
  flex: 1;
}
.muted, .notice, .deadline {
  display: block;
  margin-top: 12rpx;
  font-size: 26rpx;
  line-height: 1.55;
}
.muted {
  color: #526075;
}
.notice, .deadline {
  color: #864213;
}
.field {
  box-sizing: border-box;
  height: 86rpx;
  padding: 0 18rpx;
  margin-top: 18rpx;
  border: 1rpx solid #a9b7ca;
  border-radius: 12rpx;
  font-size: 28rpx;
}
.action, .ticket, .step {
  box-sizing: border-box;
  margin: 0;
  border-radius: 12rpx;
  line-height: 1.35;
  font-size: 28rpx;
}
.action {
  padding: 21rpx 22rpx;
  margin-top: 16rpx;
}
.action.compact {
  margin-top: 0;
  padding: 18rpx 20rpx;
  font-size: 26rpx;
}
.main {
  background: #1f5fd8;
  color: #fff;
}
.outline, .step {
  background: #e8f0ff;
  color: #154797;
}
.ticket {
  padding: 20rpx 10rpx;
  border: 2rpx solid #e3e9f2;
  background: #f6f8fc;
  color: #25354d;
}
.ticket.selected {
  border-color: #1f5fd8;
  background: #eef4ff;
}
.ticket .price {
  display: block;
  margin-top: 8rpx;
}
.ticket .price-label {
  display: block;
  margin-top: 6rpx;
  font-size: 22rpx;
  color: #8a919c;
}
.quantity-row, .order-summary {
  margin-top: 22rpx;
}
.step {
  min-width: 76rpx;
  padding: 12rpx 20rpx;
}
.quantity {
  min-width: 45rpx;
  text-align: center;
}
.order-summary {
  padding-top: 18rpx;
  border-top: 1rpx solid #e8edf4;
}
.price {
  color: #184991;
  font-weight: 650;
  white-space: nowrap;
}
.order-no {
  display: block;
  font-size: 31rpx;
  font-weight: 600;
  word-break: break-all;
}
.status-pill {
  padding: 7rpx 16rpx;
  border-radius: 999rpx;
  background: #ffedce;
  color: #864213;
  font-size: 23rpx;
}
.recovery {
  border-left: 7rpx solid #c37223;
}
.order {
  border-left: 7rpx solid #1f5fd8;
}
</style>
