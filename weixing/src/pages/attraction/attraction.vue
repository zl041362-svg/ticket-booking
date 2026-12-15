<template>
  <view class="page">
    <StateCard
      v-if="status === 'loading'"
      kind="loading"
      title="正在读取景点详情…"
      :message="code ? 'GET /api/v1/attractions/' + code : ''"
    />
    <StateCard
      v-else-if="status === 'error'"
      kind="error"
      title="景点详情读取失败"
      :message="error"
      retry-text="重新加载"
      :busy="busy"
      @retry="load"
    />

    <template v-else-if="status === 'ready'">
      <view class="card head">
        <view class="row">
          <text class="title">{{ attraction.name }}</text>
          <text class="pill">{{ attraction.region || '未标注地区' }}</text>
        </view>
        <text class="muted">{{ attraction.description || '暂无景点介绍。' }}</text>
        <text class="code mono">{{ attraction.code }}</text>
        <view class="head-refresh">
          <text class="hint inline">{{ refreshedHint }}</text>
          <button class="btn refresh-btn" :class="{ disabled: busy }" :disabled="busy" @tap="refresh">
            {{ busy ? '刷新中…' : '刷新' }}
          </button>
        </view>
      </view>

      <view class="card">
        <text class="section-title">开放时间</text>
        <text class="muted">{{ openingHoursText }}</text>
      </view>

      <view class="card">
        <text class="section-title">入园公告</text>
        <text class="notice">{{ attraction.notice || '暂无公告。' }}</text>
      </view>

      <view class="card">
        <text class="section-title">退票条件</text>
        <text class="muted">{{ attraction.refundRule || '暂无退票说明。' }}</text>
      </view>

      <view class="card">
        <view class="row">
          <text class="section-title">场次与余票</text>
          <text class="hint inline">共 {{ sessionsWithState.length }} 场</text>
        </view>
        <text class="muted">点可预订场次进入选票下单（票种、数量、提交订单沿用 M1.1 流程）。</text>
        <text v-if="!sessionsWithState.length" class="muted">该景点暂未排期。</text>
        <view
          v-for="session in sessionsWithState"
          :key="session.sessionCode"
          class="session"
          :class="{ closed: session.state !== 'open' }"
          @tap="openSession(session)"
        >
          <view class="row">
            <text class="session-time">{{ dateTime(session.startsAt) }}</text>
            <text class="pill" :class="session.state === 'open' ? 'ok' : 'gray'">{{ session.stateText }}</text>
          </view>
          <text class="session-sub">
            至 {{ dateTime(session.endsAt) }} · 停售 {{ dateTime(session.salesCutoffAt) }} · 北京时间
          </text>
          <view class="row session-foot">
            <text class="session-quota">可用 {{ session.quota.available }} / {{ session.quota.capacity }} 张</text>
            <text class="session-link">{{ session.state === 'open' ? '选票下单 ›' : '不可预订' }}</text>
          </view>
        </view>
      </view>

      <view class="card">
        <view class="row">
          <text class="section-title">本订单出票</text>
          <text v-if="viewer" class="pill ok">{{ viewer.username }}</text>
        </view>
        <text class="muted">输入订单号，展开该订单的真实出票列表；点任意一张票可查看二维码。</text>
        <input v-model="orderNoInput" class="field" maxlength="64" placeholder="订单号（TB-…）" />
        <view class="btn-row">
          <button class="btn primary" :class="{ disabled: lookupBusy }" :disabled="lookupBusy" @tap="loadIssuance">
            {{ lookupBusy ? '查询中…' : '查询出票' }}
          </button>
          <button class="btn" :disabled="!orderNoInput.trim()" @tap="openOrderPage">订单详情</button>
        </view>
        <text v-if="lookupError" class="notice">{{ lookupError }}</text>
        <view v-if="issuance" class="issuance-wrap">
          <TicketList :issuance="issuance" :use-state="useState" @select="openTicket" />
          <button v-if="!issuance.payment" class="btn primary block mt" @tap="openOrderPage">去支付该订单</button>
        </view>
        <LoginForm v-if="showLogin && !viewer" class="login-wrap" @logged-in="onLoggedIn" />
      </view>
    </template>
  </view>
</template>

<script>
import { fetchAttraction } from '../../api/attractions.js'
import { fetchIssuance, fetchOrder } from '../../api/booking.js'
import { orderUseState, validAttractionDetail, validIssuance } from '../../services/contracts.js'
import { beijingDateTime, orderStorageKeys, parseInstant, validOrder } from '../../services/booking.js'
import { loadSession } from '../../services/session-store.js'
import StateCard from '../../components/StateCard.vue'
import TicketList from '../../components/TicketList.vue'
import LoginForm from '../../components/LoginForm.vue'

function clockText() {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds())
}

export default {
  components: { StateCard, TicketList, LoginForm },
  data() {
    return {
      code: '',
      status: 'loading',
      error: '',
      busy: false,
      loaded: false,
      refreshedAt: '',
      attraction: { sessions: [] },
      nowTick: Date.now(),
      timer: null,
      viewer: null,
      orderNoInput: '',
      lookupBusy: false,
      lookupError: '',
      issuance: null,
      order: null,
      showLogin: false,
    }
  },
  computed: {
    useState() {
      return orderUseState(this.order)
    },
    openingHoursText() {
      const value = this.attraction.openingHours
      return typeof value === 'string' && value.trim() ? value.trim() : '暂未提供开放时间。'
    },
    refreshedHint() {
      return this.refreshedAt
        ? '更新于 ' + this.refreshedAt + ' · 每次进入或下拉都重新请求'
        : '每次进入或下拉都重新请求后端，不使用缓存'
    },
    sessionsWithState() {
      const sessions = this.attraction.sessions || []
      return sessions.map((session) => {
        const start = parseInstant(session.startsAt)
        const cutoff = parseInstant(session.salesCutoffAt)
        let state = 'open'
        if (Number.isFinite(start) && start <= this.nowTick) state = 'started'
        else if (session.quota.available <= 0) state = 'soldout'
        else if (Number.isFinite(cutoff) && cutoff <= this.nowTick) state = 'closed'
        const label = { open: '可预订', started: '已开始', soldout: '已售罄', closed: '已停售' }
        return { ...session, state, stateText: label[state] }
      })
    },
  },
  onLoad(query) {
    this.code = (query && typeof query.code === 'string') ? query.code.trim() : ''
    if (!this.code) {
      this.status = 'error'
      this.error = '缺少景点编号，请从搜索页进入。'
      return
    }
    this.viewer = loadSession()
    this.prefillOrderNo()
    this.load()
  },
  onShow() {
    this.viewer = loadSession()
    this.prefillOrderNo()
    if (this.status === 'ready') this.nowTick = Date.now()
    // 从下单/电子票页返回时也重新拉取，保证公告、开放时间、票价与票额是最新值。
    if (this.loaded && !this.busy) this.load(true)
    // 已展开的电子票也要重查，退票冻结/作废不能沿用上次结果。
    if (this.issuance && this.orderNoInput.trim()) this.loadIssuance()
  },
  onUnload() {
    clearInterval(this.timer)
  },
  onPullDownRefresh() {
    this.load(true).finally(() => uni.stopPullDownRefresh())
  },
  methods: {
    dateTime: beijingDateTime,
    refresh() {
      this.load(true)
    },
    prefillOrderNo() {
      if (!this.viewer || this.orderNoInput) return
      try {
        const latest = uni.getStorageSync(orderStorageKeys(this.viewer).latest)
        if (typeof latest === 'string' && latest) this.orderNoInput = latest
      } catch (e) {
        // 本地存储不可用时保持手工输入。
      }
    },
    async load(silent = false) {
      if (this.busy) return
      this.busy = true
      if (!silent) this.status = 'loading'
      this.error = ''
      try {
        const res = await fetchAttraction(this.code)
        if (res.statusCode === 200 && validAttractionDetail(res.data, this.code)) {
          this.attraction = res.data
          this.status = 'ready'
          this.refreshedAt = clockText()
          this.nowTick = Date.now()
          clearInterval(this.timer)
          this.timer = setInterval(() => { this.nowTick = Date.now() }, 30000)
          return
        }
        this.status = 'error'
        if (res.statusCode === 404) {
          this.error = '景点不存在或已下架（404）。'
        } else if (res.statusCode === 400) {
          this.error = '景点编号格式无效（400）。'
        } else if (res.statusCode === 200) {
          this.error = '景点详情数据格式异常，请稍后重试。'
        } else {
          this.error = `服务返回 ${res.statusCode}${res.data && res.data.detail ? '：' + res.data.detail : ''}`
        }
      } catch (err) {
        this.status = 'error'
        this.error = '无法连接景点服务（' + ((err && err.errMsg) || '网络错误') + '），请稍后重试。'
      } finally {
        this.busy = false
        this.loaded = true
      }
    },
    openSession(session) {
      if (session.state !== 'open') {
        uni.showToast({ title: session.stateText + '，无法预订', icon: 'none' })
        return
      }
      uni.navigateTo({ url: '/pages/index/index?code=' + encodeURIComponent(session.sessionCode) })
    },
    openOrderPage() {
      const orderNo = this.orderNoInput.trim()
      if (!orderNo) {
        uni.showToast({ title: '请先输入订单号', icon: 'none' })
        return
      }
      uni.navigateTo({ url: '/pages/order/order?orderNo=' + encodeURIComponent(orderNo) })
    },
    async loadIssuance() {
      const orderNo = this.orderNoInput.trim()
      if (!orderNo || this.lookupBusy) return
      if (!this.viewer) {
        this.lookupError = '登录后才能按订单号查看出票，请在下方登录。'
        this.showLogin = true
        return
      }
      this.lookupBusy = true
      this.lookupError = ''
      try {
        // 出票与订单并行读取；订单只用于冻结/退款判定，读不到就失败关闭、不放出二维码入口。
        const [res, orderRes] = await Promise.all([
          fetchIssuance(orderNo, this.viewer.token),
          fetchOrder(orderNo, this.viewer.token).catch(() => null),
        ])
        if (res.statusCode === 401 || (orderRes && orderRes.statusCode === 401)) {
          this.viewer = null
          this.issuance = null
          this.order = null
          this.showLogin = true
          this.lookupError = '登录已失效，请重新登录后查询。'
          return
        }
        if (res.statusCode === 200 && validIssuance(res.data, orderNo)) {
          this.issuance = res.data
          this.order = orderRes && orderRes.statusCode === 200 && validOrder(orderRes.data) &&
            orderRes.data.orderNo.toUpperCase() === orderNo.toUpperCase() ? orderRes.data : null
          return
        }
        this.issuance = null
        this.order = null
        if (res.statusCode === 404) {
          this.lookupError = '未查到该订单，请核对订单号（仅能查询本人订单）。'
        } else {
          this.lookupError = (res.data && res.data.detail) || `出票查询失败（${res.statusCode}），请稍后重试。`
        }
      } catch (err) {
        this.lookupError = '无法连接出票服务，请检查网络后重试。'
      } finally {
        this.lookupBusy = false
      }
    },
    onLoggedIn(viewer) {
      this.viewer = viewer
      this.showLogin = false
      this.prefillOrderNo()
      if (this.orderNoInput.trim()) this.loadIssuance()
    },
    openTicket(ticket) {
      const query = [
        'orderNo=' + encodeURIComponent(this.issuance.orderNo),
        'ticketCode=' + encodeURIComponent(ticket.ticketCode),
        'attractionName=' + encodeURIComponent(ticket.attractionName),
        'startsAt=' + encodeURIComponent(ticket.startsAt),
        'endsAt=' + encodeURIComponent(ticket.endsAt),
        'ordinal=' + encodeURIComponent(String(ticket.ordinal)),
        'status=' + encodeURIComponent(ticket.status),
      ].join('&')
      uni.navigateTo({ url: '/pages/ticket/ticket?' + query })
    },
  },
}
</script>

<style>
.title {
  font-size: 40rpx;
  font-weight: 700;
}

.code {
  display: block;
  margin-top: 14rpx;
  color: #8a919c;
}

.head-refresh {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16rpx;
  margin-top: 18rpx;
  padding-top: 18rpx;
  border-top: 1rpx solid #eef1f5;
}

.head-refresh .hint {
  flex: 1;
  margin-top: 0;
  text-align: left;
}

.refresh-btn {
  flex: 0 0 auto;
  padding: 12rpx 28rpx;
  font-size: 24rpx;
}

.hint.inline {
  margin-top: 0;
}

.session {
  margin-top: 18rpx;
  padding: 22rpx;
  border: 2rpx solid #e3e9f2;
  border-radius: 16rpx;
  background: #f7f9fd;
}

.session.closed {
  background: #f4f5f7;
  border-color: #e8eaee;
}

.session-time {
  font-size: 30rpx;
  font-weight: 650;
}

.session-sub {
  display: block;
  margin-top: 8rpx;
  font-size: 23rpx;
  color: #6b7686;
}

.session-foot {
  margin-top: 12rpx;
}

.session-quota {
  font-size: 26rpx;
  color: #184991;
}

.session-link {
  font-size: 24rpx;
  color: #1f5fd8;
}

.session.closed .session-link {
  color: #8a919c;
}

.btn-row {
  display: flex;
  gap: 16rpx;
  margin-top: 18rpx;
}

.btn-row .btn {
  flex: 1;
}

.issuance-wrap {
  margin-top: 24rpx;
  padding-top: 20rpx;
  border-top: 1rpx solid #eef1f5;
}

.login-wrap {
  margin-top: 20rpx;
  box-shadow: none;
  border: 1rpx solid #e3e9f2;
}
</style>
