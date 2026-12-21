<template>
  <view class="page">
    <view class="card head">
      <view class="head-row">
        <text class="title">{{ attractionName }}</text>
        <text class="badge">{{ code }}</text>
      </view>
      <text class="sub">场次详情 · 北京时间 · 仅模拟交易</text>
      <view class="nav-row">
        <text class="nav-link" @tap="goSearch">‹ 景点搜索</text>
        <text class="nav-link" @tap="goTickets">我的电子票 ›</text>
      </view>
    </view>

    <view v-if="status === 'loading'" class="card state">
      <view class="spinner"></view>
      <text class="state-title">正在查询场次…</text>
      <text v-if="debug" class="state-sub">{{ requestUrl }}</text>
    </view>

    <view v-else-if="status === 'error'" class="card state">
      <text class="state-title error">读取失败</text>
      <text class="state-sub">{{ error }}</text>
      <text v-if="debug" class="state-sub">{{ requestUrl }}</text>
      <view class="btn primary" @tap="load">重试</view>
    </view>

    <view v-else class="card">
      <view class="quota">
        <text class="quota-num">{{ quota.available }}</text>
        <text class="quota-label">张可用余票</text>
      </view>
      <view v-if="debug" class="bar">
        <view class="bar-sold" :style="{ width: soldPercent + '%' }"></view>
        <view class="bar-reserved" :style="{ width: reservedPercent + '%' }"></view>
      </view>
      <view v-if="debug" class="grid">
        <view class="cell">
          <text class="cell-num">{{ quota.capacity }}</text>
          <text class="cell-label">总票额</text>
        </view>
        <view class="cell">
          <text class="cell-num">{{ quota.reserved }}</text>
          <text class="cell-label">预留</text>
        </view>
        <view class="cell">
          <text class="cell-num">{{ quota.sold }}</text>
          <text class="cell-label">已售</text>
        </view>
      </view>
    </view>

    <view v-if="status === 'ready'" class="card">
      <view class="line">
        <text class="line-key">开始</text>
        <text class="line-val">{{ startsAtText }} 北京时间</text>
      </view>
      <view class="line">
        <text class="line-key">结束</text>
        <text class="line-val">{{ endsAtText }} 北京时间</text>
      </view>
      <view class="line">
        <text class="line-key">停售</text>
        <text class="line-val">{{ salesCutoffAtText }} 北京时间</text>
      </view>
      <view class="line">
        <text class="line-key">景区编码</text>
        <text class="line-val">{{ attractionCode }}</text>
      </view>
    </view>

    <BookingPanel
      ref="booking"
      :session-code="code"
      :session-ready="status === 'ready'"
      :available="available"
      :initial-quantity="initialQuantity"
      :initial-ticket="initialTicket"
      :same-day="sameDay"
      :schedule-state="scheduleState"
      :book-reason="session?.bookReason || ''"
      :restrictions="session?.restrictions || []"
      @quota-changed="refreshAll"
    />

    <view class="card">
      <view v-if="debug" class="line">
        <text class="line-key">数据来源</text>
        <text class="line-val mono">{{ requestUrl }}</text>
      </view>
      <view v-if="debug" class="line">
        <text class="line-key">HTTP</text>
        <text class="line-val mono">{{ httpLine }}</text>
      </view>
      <view v-if="debug" class="line">
        <text class="line-key">刷新次数</text>
        <text class="line-val mono">{{ loadCount }}</text>
      </view>
      <view class="btn primary" @tap="refreshAll">{{ status === 'loading' ? '刷新中…' : '手动刷新' }}</view>
      <text class="hint">下拉页面也可刷新；数据每次点击都重新请求后端，不使用本地缓存。</text>
    </view>
  </view>
</template>

<script>
import { SESSION_CODE } from '../../config/index.js'
import { fetchSession } from '../../api/session.js'
import { isValidSession } from '../../../../shared/session-contract.mjs'
import BookingPanel from '../../components/BookingPanel.vue'

import { beijingDateTime as formatBeijing } from '../../utils/time.js'
import { fetchCalendar } from '../../api/attractions.js'
import { calendarDays, boundaryDelay } from '../../services/availability.js'

function clockText() {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

export default {
  components: { BookingPanel },
  data() {
    return {
      debug: typeof process !== 'undefined' && process.env.NODE_ENV === 'development',
      code: SESSION_CODE,
      initialQuantity: 1, initialTicket: '', sameDay: [], scheduleState: '', scheduleSerial: 0, timer: null, visible: false,
      status: 'loading',
      error: '',
      requestUrl: '',
      statusCode: 0,
      elapsed: 0,
      loadCount: 0,
      requestPending: false,
      loaded: false,
      updatedAt: '',
      session: {},
    }
  },
  computed: {
    attractionName() {
      return this.status === 'ready' ? this.session.attractionName : '场次票额'
    },
    attractionCode() {
      return this.session.attractionCode || '—'
    },
    quota() {
      return this.session.quota
    },
    available() {
      return this.quota?.available ?? 0
    },
    startsAtText() {
      return formatBeijing(this.session.startsAt)
    },
    endsAtText() {
      return formatBeijing(this.session.endsAt)
    },
    salesCutoffAtText() {
      return formatBeijing(this.session.salesCutoffAt)
    },
    soldPercent() {
      const c = this.quota.capacity
      return c > 0 ? Math.min(100, (this.quota.sold / c) * 100) : 0
    },
    reservedPercent() {
      const c = this.quota.capacity
      return c > 0 ? Math.min(100, (this.quota.reserved / c) * 100) : 0
    },
    httpLine() {
      if (!this.statusCode) return '—'
      return `${this.statusCode} · ${this.elapsed} ms · ${this.updatedAt}`
    }
  },
  onLoad(query) {
    const requested = query && typeof query.code === 'string' ? query.code.trim() : ''
    if (requested) this.code = requested
    const quantity = Number(query?.quantity)
    if (Number.isSafeInteger(quantity) && quantity > 0) this.initialQuantity = quantity
    if (typeof query?.ticket === 'string') this.initialTicket = query.ticket
    this.load()
  },
  onHide() {
    this.visible = false
    clearTimeout(this.timer)
  },
  onUnload() {
    this.visible = false
    clearTimeout(this.timer)
  },
  onShow() {
    this.visible = true
    this.$refs.booking?.refreshOnShow()
    // 从订单/电子票页返回时重新拉取场次票额与票种，后台调额或改价后立即看到新值。
    if (this.loaded && !this.requestPending) {
      this.load(true)
      this.$refs.booking?.loadTicketTypes()
    }
  },
  onPullDownRefresh() {
    this.refreshAll().finally(() => uni.stopPullDownRefresh())
  },
  methods: {
    async loadSameDay(session) {
      const serial = ++this.scheduleSerial
      const date = formatBeijing(session.startsAt).slice(0, 10)
      const month = date.slice(0, 7)
      this.sameDay = []
      this.scheduleState = 'loading'
      try {
        const res = await fetchCalendar(session.attractionCode, month)
        if (serial !== this.scheduleSerial) return
        if (res.statusCode !== 200) throw new Error()
        const day = calendarDays(res.data, month).find(item => item.date === date)
        if (!day) throw new Error()
        this.sameDay = day.sessions
        this.scheduleState = 'ready'
      } catch {
        if (serial === this.scheduleSerial) this.scheduleState = 'error'
      }
    },
    refreshAll() {
      return Promise.all([this.load(), this.$refs.booking?.loadTicketTypes()])
    },
    goSearch() {
      uni.navigateBack({
        fail: () => uni.reLaunch({ url: '/pages/attractions/attractions' }),
      })
    },
    goTickets() {
      uni.navigateTo({ url: '/pages/orders/orders?tickets=1' })
    },
    load(silent = false) {
      if (this.requestPending) return Promise.resolve()
      clearTimeout(this.timer)
      this.requestPending = true
      if (!silent) this.status = 'loading'
      this.error = ''
      return fetchSession(this.code)
        .then((res) => {
          this.requestUrl = res.url
          this.statusCode = res.statusCode
          this.elapsed = res.elapsed
          this.updatedAt = clockText()
          this.loadCount += 1
          if (res.statusCode === 200 && isValidSession(res.data, this.code)) {
            this.session = res.data
            this.loadSameDay(res.data)
            const delay = boundaryDelay(res.serverTime, [res.data.nextBoundaryAt, res.data.salesCutoffAt])
            if (delay && this.visible) this.timer = setTimeout(() => this.refreshAll(), delay)
            this.status = 'ready'
            return
          }
          this.status = 'error'
          if (res.statusCode === 404) {
            this.error = `场次不存在（404）${(res.data && res.data.detail) || ''}`
          } else if (res.statusCode === 400) {
            this.error = `场次编号格式无效（400）${(res.data && res.data.detail) || ''}`
          } else if (res.statusCode === 200) {
            this.error = '场次或票额数据格式异常，请稍后重试。'
          } else {
            this.error = '暂时无法读取场次，请刷新后重试。'
          }
        })
        .catch((err) => {
          this.requestUrl = err.url || ''
          this.elapsed = err.elapsed || 0
          this.statusCode = 0
          this.updatedAt = clockText()
          this.status = 'error'
          this.error = '暂时无法查询场次，请检查网络后重试。'
        })
        .finally(() => {
          this.requestPending = false
          this.loaded = true
        })
    }
  }
}
</script>

<style>
.page {
  padding: 24rpx 24rpx 48rpx;
}

.card {
  background: #ffffff;
  border-radius: 20rpx;
  padding: 32rpx;
  margin-bottom: 24rpx;
  box-shadow: 0 4rpx 16rpx rgba(15, 35, 95, 0.06);
}

.head-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.title {
  font-size: 40rpx;
  font-weight: 600;
}

.badge {
  font-size: 24rpx;
  color: #1f5fd8;
  background: #e8f0ff;
  border-radius: 999rpx;
  padding: 6rpx 18rpx;
}

.sub {
  display: block;
  margin-top: 12rpx;
  font-size: 24rpx;
  color: #8a919c;
}

.nav-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 18rpx;
  padding-top: 16rpx;
  border-top: 1rpx solid #f0f2f5;
}

.nav-link {
  font-size: 24rpx;
  color: #1f5fd8;
}

.quota {
  display: flex;
  flex-direction: column;
}

.quota-num {
  font-size: 96rpx;
  font-weight: 700;
  color: #1f5fd8;
  line-height: 1.1;
}

.quota-label {
  font-size: 26rpx;
  color: #8a919c;
}

.bar {
  display: flex;
  height: 16rpx;
  border-radius: 8rpx;
  background: #eef1f5;
  overflow: hidden;
  margin: 24rpx 0;
}

.bar-sold {
  background: #1f5fd8;
  height: 100%;
}

.bar-reserved {
  background: #f0a132;
  height: 100%;
}

.grid {
  display: flex;
}

.cell {
  flex: 1;
  display: flex;
  flex-direction: column;
}

.cell-num {
  font-size: 36rpx;
  font-weight: 600;
}

.cell-label {
  font-size: 24rpx;
  color: #8a919c;
  margin-top: 6rpx;
}

.line {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  padding: 14rpx 0;
  border-bottom: 1rpx solid #f0f2f5;
}

.line-key {
  flex: 0 0 auto;
  margin-right: 24rpx;
  font-size: 26rpx;
  color: #8a919c;
}

.line-val {
  flex: 1;
  text-align: right;
  font-size: 26rpx;
  word-break: break-all;
}

.mono {
  font-family: 'SF Mono', Menlo, Consolas, monospace;
  font-size: 22rpx;
}

.state {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 64rpx 32rpx;
}

.state-title {
  font-size: 32rpx;
  font-weight: 600;
  margin-bottom: 12rpx;
}

.state-title.error {
  color: #d93025;
}

.state-sub {
  font-size: 24rpx;
  color: #8a919c;
  text-align: center;
  word-break: break-all;
  margin-bottom: 12rpx;
}

.spinner {
  width: 48rpx;
  height: 48rpx;
  border: 4rpx solid #dbe3ef;
  border-top-color: #1f5fd8;
  border-radius: 50%;
  margin-bottom: 20rpx;
  animation: spin 0.9s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

.btn {
  margin-top: 20rpx;
  border-radius: 14rpx;
  padding: 24rpx 0;
  text-align: center;
  font-size: 30rpx;
}

.btn.primary {
  background: #1f5fd8;
  color: #ffffff;
}

.state .btn {
  align-self: stretch;
  min-width: 240rpx;
}

.hint {
  display: block;
  margin-top: 16rpx;
  font-size: 22rpx;
  color: #a0a6b0;
  text-align: center;
}
</style>
