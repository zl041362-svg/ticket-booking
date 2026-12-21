<template>
  <view class="page">
    <StateCard
      v-if="status === 'loading'"
      kind="loading"
      title="正在读取景点详情…"
      message="正在更新场次和票价"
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
      <view class="album">
        <swiper v-if="images.length" class="slides" :current="slide" @change="slide = $event.detail.current">
          <swiper-item v-for="image in images" :key="image.id">
            <image v-if="image.src" class="slides" mode="aspectFill" :src="image.src"
              :aria-label="image.alt || attraction.name" @error="imageFailed(image.id, image.src)" />
            <view v-else class="placeholder">{{ image.alt || attraction.name }}</view>
          </swiper-item>
        </swiper>
        <view v-else class="placeholder">{{ attraction.name }}</view>
        <text v-if="images.length" class="slide-count">{{ slide + 1 }} / {{ images.length }}</text>
      </view>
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

      <view class="card calendar">
        <view class="row">
          <button class="month-btn" :disabled="month <= today.slice(0,7)" @tap="shiftMonth(-1)">上月</button>
          <picker mode="date" fields="month" :value="month" :start="today.slice(0,7)" @change="chooseMonth">
            <text class="section-title">{{ month }} ▾</text>
          </picker>
          <button class="month-btn next-month" @tap="shiftMonth(1)">下月</button>
        </view>
        <text class="hint">北京时间 · 日历显示当日起价和余票</text>
        <text v-if="calendarBusy" class="muted">正在查询排期…</text>
        <button v-else-if="calendarError" class="btn" @tap="loadCalendar()">排期读取失败，点此重试</button>
        <template v-else>
          <view class="days">
            <text v-for="week in weeks" :key="week" class="weekday">{{ week }}</text>
            <view v-for="blank in offset" :key="'blank' + blank"></view>
            <view v-for="day in days" :key="day.date" class="day"
              :class="['day-' + day.date, { past: day.date < today, chosen: day.date === date, bookable: day.open }]"
              @tap="pickDate(day.date)">
              <text>{{ day.number }}</text>
              <text class="small">{{ day.date < today ? '已过' : day.compact }}</text>
              <text v-if="day.open && day.date >= today" class="small">余{{ day.available }}</text>
            </view>
          </view>
          <view v-if="selectedDay" class="day-summary">
            <text class="section-title">{{ date }} · {{ selectedDay.price }}</text>
            <text v-if="selectedDay.open" class="muted">当日余 {{ selectedDay.available }} 张，每笔订单限一个场次、一种票。</text>
            <button v-else-if="selectedDay.nextAvailableDate" class="btn next-date" @tap="pickDate(selectedDay.nextAvailableDate)">
              查看最近可售日 · {{ selectedDay.nextAvailableDate }} ›
            </button>
            <text v-else class="muted">未来 30 天暂无可售场次，请换日期。</text>
            <view v-for="session in selectedDay.sessions" :key="session.sessionCode" class="session"
              :class="{ closed: !session.open }" @tap="openSession(session)">
              <view class="row">
                <text class="session-time">{{ session.time }} 入园</text>
                <text class="pill" :class="session.open ? 'ok' : 'gray'">{{ session.stateText }}</text>
              </view>
              <text class="session-sub">结束 {{ dateTime(session.endsAt) }} · 停售 {{ dateTime(session.salesCutoffAt) }}</text>
              <text v-for="(restriction,i) in session.restrictions || []" :key="i" class="session-sub">{{ restriction.kind === 'SALES_PAUSE' ? '暂停销售' : '临时闭园' }} {{ dateTime(restriction.start) }} 至 {{ dateTime(restriction.end) }} · {{ restriction.reason }}</text>
              <view v-if="session.open" class="row session-foot">
                <text class="session-quota">{{ session.price }} · 余 {{ session.available }} 张</text>
                <text class="session-link">选票下单 ›</text>
              </view>
            </view>
          </view>
        </template>
      </view>

      <view class="card">
        <text class="section-title">开放时间</text>
        <text class="muted">{{ openingHoursText }}</text>
      </view>

      <view class="card">
        <text class="section-title">入园公告</text>
        <text class="notice">{{ attraction.notice || '暂无公告。' }}</text>
        <view v-for="(restriction,i) in attraction.restrictions || []" :key="i" class="notice">
          <text>{{ restriction.kind === 'SALES_PAUSE' ? '暂停销售' : '临时闭园' }} {{ dateTime(restriction.start) }} 至 {{ dateTime(restriction.end) }}</text>
          <text>{{ restriction.reason }} · {{ restriction.notice }}</text>
        </view>
      </view>

      <view class="card">
        <text class="section-title">退票条件</text>
        <text class="muted">{{ attraction.refundRule || '暂无退票说明。' }}</text>
      </view>
      <NearbyPanel v-if="visible" :code="attraction.code" />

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
import { boundaryDelay, beijingToday, monthStep, calendarDays, mediaUrl, validDate } from '../../services/availability.js'
import { fetchAttraction, fetchCalendar } from '../../api/attractions.js'
import { fetchIssuance, fetchOrder } from '../../api/booking.js'
import { orderUseState, validAttractionDetail, validIssuance } from '../../services/contracts.js'
import { beijingDateTime, orderStorageKeys, validOrder } from '../../services/booking.js'
import { loadSession } from '../../services/session-store.js'
import StateCard from '../../components/StateCard.vue'
import TicketList from '../../components/TicketList.vue'
import LoginForm from '../../components/LoginForm.vue'
import NearbyPanel from '../../components/NearbyPanel.vue'

function clockText() {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds())
}

export default {
  components: { StateCard, TicketList, LoginForm, NearbyPanel },
  data() {
    return {
      code: '',
      status: 'loading',
      error: '',
      busy: false,
      loaded: false,
      refreshedAt: '',
      attraction: { sessions: [] },
      images: [], slide: 0, today: beijingToday(), date: '', days: [],
      calendarBusy: false, calendarError: false, calendarSerial: 0, timer: null, visible: false,
      weeks: ['一','二','三','四','五','六','日'],
      viewer: null,
      orderNoInput: '',
      lookupBusy: false, lookupVersion: 0,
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
    month() { return this.date.slice(0, 7) },
    offset() { return (new Date(this.month + '-01T00:00:00Z').getUTCDay() + 6) % 7 },
    selectedDay() { return this.days.find(day => day.date === this.date) },
  },
  onLoad(query) {
    this.code = (query && typeof query.code === 'string') ? query.code.trim() : ''
    if (!this.code) {
      this.status = 'error'
      this.error = '缺少景点编号，请从搜索页进入。'
      return
    }
    this.date = validDate(query.date) ? query.date : this.today
    this.viewer = loadSession()
    this.prefillOrderNo()
    this.load()
  },
  onHide() {
    this.lookupVersion++
    this.lookupBusy = false
    this.issuance = this.order = null
    this.visible = false
    clearTimeout(this.timer)
  },
  onUnload() {
    this.visible = false
    clearTimeout(this.timer)
  },
  onShow() {
    this.visible = true
    const current = loadSession()
    if (current?.token !== this.viewer?.token) {
      this.orderNoInput = ''
      this.issuance = this.order = null
    }
    this.viewer = current
    this.prefillOrderNo()
    // 从下单/电子票页返回时也重新拉取，保证公告、开放时间、票价与票额是最新值。
    if (this.loaded && !this.busy) this.load(true)
    // 已展开的电子票也要重查，退票冻结/作废不能沿用上次结果。
    if (this.issuance && this.orderNoInput.trim()) this.loadIssuance()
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
    imageFailed(id, src) {
      const image = this.images.find(item => item.id === id && item.src === src)
      if (image) image.src = ''
    },
    shiftMonth(step) {
      return this.chooseMonth({ detail: { value: monthStep(this.month, step) } })
    },
    chooseMonth(event) {
      const first = event.detail.value + '-01'
      return this.pickDate(first < this.today ? this.today : first)
    },
    pickDate(date) {
      if (!validDate(date) || date < this.today) return
      const sameMonth = this.month === date.slice(0, 7)
      this.date = date
      if (!sameMonth) return this.loadCalendar()
    },
    async loadCalendar() {
      clearTimeout(this.timer)
      const serial = ++this.calendarSerial
      const month = this.month
      this.calendarBusy = true
      this.calendarError = false
      try {
        const res = await fetchCalendar(this.code, month)
        if (serial !== this.calendarSerial) return
        if (res.statusCode !== 200) throw new Error('calendar unavailable')
        if (validDate(res.data?.today)) this.today = res.data.today
        if (this.date < this.today) {
          this.date = this.today
          if (month !== this.month) return this.loadCalendar()
        }
        this.days = calendarDays(res.data, month)
        if (!this.selectedDay) throw new Error('missing day')
        const boundaries = this.days.flatMap(day => day.sessions.flatMap(slot => [
          ...(slot.open ? [slot.salesCutoffAt] : []), ...(slot.restrictions || []).flatMap(r => [r.start,r.end]),
        ]))
        boundaries.push(new Date(Date.parse(this.today + 'T00:00:00+08:00') + 86400000).toISOString())
        const delay = boundaryDelay(res.serverTime, boundaries)
        if (delay && this.visible) this.timer = setTimeout(() => this.load(true), delay)
      } catch {
        if (serial === this.calendarSerial) this.calendarError = true
      } finally {
        if (serial === this.calendarSerial) this.calendarBusy = false
      }
    },
    async load(silent = false) {
      if (this.busy) return
      this.busy = true
      const refreshDays = this.loadCalendar()
      if (!silent) this.status = 'loading'
      this.error = ''
      try {
        const res = await fetchAttraction(this.code)
        if (res.statusCode === 200 && validAttractionDetail(res.data, this.code)) {
          this.attraction = res.data
          this.status = 'ready'
          this.refreshedAt = clockText()
          this.slide = 0
          this.images = (res.data.images || []).map(image => ({ ...image, src: mediaUrl(image.url) }))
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
        await refreshDays
        this.busy = false
        this.loaded = true
      }
    },
    openSession(session) {
      if (!session.open) {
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
      const token = this.viewer.token
      const version = ++this.lookupVersion
      this.lookupError = ''
      try {
        // 出票与订单并行读取；订单只用于冻结/退款判定，读不到就失败关闭、不放出二维码入口。
        const [res, orderRes] = await Promise.all([
          fetchIssuance(orderNo, this.viewer.token),
          fetchOrder(orderNo, this.viewer.token).catch(() => null),
        ])
        if (version !== this.lookupVersion || loadSession()?.token !== token) return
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
        'ordinal=' + encodeURIComponent(String(ticket.ordinal)),
      ].join('&')
      uni.navigateTo({ url: '/pages/ticket/ticket?' + query })
    },
  },
}
</script>

<style>
.album { position: relative; border-radius: 22rpx; overflow: hidden; margin-bottom: 18rpx; }
.slides, .placeholder { width: 100%; height: 330rpx; }
.placeholder { display: flex; align-items: center; justify-content: center; background: linear-gradient(145deg,#cde1ff,#e1faf4); color: #315e83; font-size: 40rpx; }
.slide-count { position: absolute; right: 18rpx; bottom: 18rpx; padding: 6rpx 18rpx; color: #fff; background: rgba(17,33,61,.65); border-radius: 32rpx; font-size: 24rpx; }
.month-btn { margin: 0; background: #eef4ff; font-size: 26rpx; color: #184991; }
.calendar { padding: 24rpx 16rpx; }
.days { display: grid; grid-template-columns: repeat(7,minmax(0,1fr)); gap: 5rpx; text-align: center; margin-top: 22rpx; }
.weekday { color: #67768d; font-size: 22rpx; padding-bottom: 10rpx; }
.day { display: flex; flex-direction: column; padding: 10rpx 0; min-height: 80rpx; background: #f5f7fb; border-radius: 12rpx; font-size: 26rpx; color: #636f82; }
.day.bookable { background: #e2f4ef; color: #086a56; }
.day.chosen { background: #1f5fd8; color: #fff; }
.day.past { opacity: .5; background: transparent; }
.small { font-size: 20rpx; line-height: 1.3; word-break: break-all; }
.day-summary { border-top: 1rpx solid #e3e9f2; margin-top: 24rpx; padding: 24rpx 8rpx 0; }
.next-date { margin-top: 16rpx; color: #1f5fd8; background: #e8f0ff; }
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
