<template>
  <view class="page">
    <view class="card hero">
      <view class="row">
        <text class="hero-title">景点门票</text>
        <text class="link" @tap="openOrders">我的订单 ›</text>
        <text class="link" @tap="myTickets">我的电子票 ›</text>
        <text class="link" @tap="openMessages">消息{{ unreadMessages ? '（'+unreadMessages+'）' : '' }} ›</text>
      </view>
      <picker class="date-picker" mode="date" :value="date || today" :start="today" @change="changeDate">
        <view class="row">
          <text>游玩日期 · 北京时间</text>
          <text>{{ date || '今天' }} ▾</text>
        </view>
      </picker>
      <view class="search-row">
        <input v-model="keyword" class="field search-field" confirm-type="search" maxlength="120"
          placeholder="搜索景点名称或地区" @confirm="search" />
        <button class="btn primary search-btn" @tap="search">搜索</button>
      </view>
      <view class="row filters">
        <picker class="sort-picker" :range="sortLabels" :value="sortIndex" @change="changeSort">
          <text>{{ sortLabels[sortIndex] }} ▾</text>
        </picker>
        <view class="only-open" :class="{ active: availableOnly }" @tap="toggleOpen">
          {{ availableOnly ? '✓ ' : '' }}仅看可订
        </view>
      </view>
      <view class="row meta-row">
        <text class="hint left">共 {{ attractions.length }} 个景点</text>
        <view class="meta-links">
          <text class="link" @tap="refresh">刷新</text>
          <text v-if="keyword || availableOnly || sortIndex" class="link" @tap="reset">查看全部</text>
        </view>
      </view>
    </view>

    <StateCard v-if="status === 'loading'" kind="loading" title="正在查询当天票价和余票…" />
    <StateCard v-else-if="status === 'error'" kind="error" title="景点服务暂不可用"
      :message="error" retry-text="重新加载" :busy="busy" @retry="load" />
    <StateCard v-else-if="status === 'empty'" kind="empty" title="没有找到匹配的景点"
      :message="availableOnly ? '当天没有符合条件的可订景点，试试其他日期。' : '试试其他景点名称或地区。'"
      retry-text="查看全部景点" :busy="busy" @retry="reset" />
    <view v-else class="list">
      <view v-for="item in attractions" :key="item.code" class="card item" @tap="openDetail(item.code)">
        <view class="result">
          <image v-if="item.cover" :src="item.cover" class="cover" mode="aspectFill" :aria-label="item.name" @error="coverFailed(item.code, item.cover)" />
          <view v-else class="cover placeholder">{{ item.name.slice(0, 1) }}</view>
          <view class="result-copy">
            <text class="item-name">{{ item.name }}</text>
            <text class="item-desc">{{ item.region || '未标注地区' }}</text>
            <view class="row item-foot">
              <text class="day-price" :class="{ unavailable: !item.open }">{{ item.price }}</text>
              <text v-if="item.open" class="pill ok">余 {{ item.available }} 张</text>
            </view>
          </view>
        </view>
        <view class="row item-foot">
          <text v-if="item.open" class="item-desc">当日合计，按场次预订</text>
          <text v-else-if="item.nextAvailableDate" class="link next-date" @tap.stop="openDetail(item.code, item.nextAvailableDate)">最近可售 {{ item.nextAvailableDate }} ›</text>
          <text v-else class="item-desc">未来 30 天暂无可售，请换日期</text>
          <text class="item-link">查看场次 ›</text>
        </view>
      </view>
    </view>

    <view class="card">
      <view class="row">
        <text class="section-title">我的订单与电子票</text>
        <text v-if="viewer" class="pill ok">{{ viewer.username }}</text>
        <text v-else class="link" @tap="openOrders">登录 / 注册</text>
        <text v-if="viewer" class="link" @tap="signOut">退出登录</text>
      </view>
      <text class="muted">
        已支付订单在这里恢复：输入订单号可查看支付记录与逐张电子票。{{ latestOrderNo ? '最近订单已带入下方输入框。' : '' }}
      </text>
      <input v-model="lookupOrderNo" class="field" maxlength="64" placeholder="订单号（TB-…）" />
      <view class="btn-row">
        <button class="btn" :class="{ disabled: !canLookup }" :disabled="!canLookup" @tap="openOrder">查询订单</button>
        <button class="btn" @tap="openTickets">电子票列表</button>
      </view>
      <text v-if="latestOrderNo" class="hint">最近订单 {{ latestOrderNo }}</text>
      <view v-if="latestOrder" class="latest-state" :class="{ closed: latestOrder.status === 'CLOSED' }">
        <text class="latest-status">最近订单状态：{{ latestStatusText }}</text>
        <text v-if="latestOrder.status === 'CLOSED'" class="latest-detail">
          关闭原因：{{ closeReasonText(latestOrder.closeReason) }}
        </text>
        <text v-if="latestOrder.status === 'CLOSED'" class="latest-detail">
          关闭时间：{{ dateTime(latestOrder.closedAt) }} · 北京时间
        </text>
      </view>
    </view>

    <view v-if="debug" class="card demo-entry" @tap="openDemoSession">
      <view class="row">
        <text class="demo-title">场次票额演示页</text>
        <text class="demo-link">M1.1 下单流程 ›</text>
      </view>
      <text class="muted">保留原有场次票额、登录、选票、下单与待支付恢复流程。</text>
    </view>
  </view>
</template>

<script>
import { fetchAvailability } from '../../api/attractions.js'
import { fetchOrder, logout } from '../../api/booking.js'
import { fetchMessages } from '../../api/messages.js'
import { validMessagePage } from '../../../../shared/messages.mjs'
import { beijingToday, offer, mediaUrl, validDate } from '../../services/availability.js'
import { loadSession, clearSession } from '../../services/session-store.js'
import { beijingDateTime, orderStorageKeys, validOrder } from '../../services/booking.js'
import { SESSION_CODE } from '../../config/index.js'
import StateCard from '../../components/StateCard.vue'

export default {
  components: { StateCard },
  data() {
    return {
      debug: typeof process !== 'undefined' && process.env.NODE_ENV === 'development',
      keyword: '', date: '', today: beijingToday(), availableOnly: false, serial: 0,
      sortIndex: 0, sortLabels: ['默认排序', '起价从低到高', '起价从高到低'],
      attractions: [],
      status: 'loading',
      error: '',
      busy: false,
      loaded: false,
      viewer: null,
      unreadMessages: 0,
      messageSerial: 0,
      latestOrderNo: '',
      latestOrder: null,
      latestBusy: false,
      lookupOrderNo: '',
    }
  },
  computed: {
    canLookup() {
      return /^\S{4,64}$/.test(this.lookupOrderNo.trim())
    },
    latestStatusText() {
      if (!this.latestOrder) return ''
      const labels = {
        PENDING_PAYMENT: '待支付', PAID: '已支付', CLOSED: '已关闭',
        CANCELLED: '已取消', EXPIRED: '已过期', REFUNDED: '已退款',
        REFUND_REVIEWING: '退票审核中', REFUNDING: '退款中',
      }
      return labels[this.latestOrder.status] || this.latestOrder.status || ''
    },
  },
  onLoad() {
    this.refreshViewer()
    this.load()
  },
  onShow() {
    this.refreshViewer()
    // 从详情页返回或后台改动配置后，重新拉取景点列表，不读本地缓存。
    if (this.loaded && !this.busy) this.load(true)
  },
  onHide() { this.messageSerial++; this.unreadMessages=0 },
  onUnload() { this.messageSerial++; this.unreadMessages=0 },
  onPullDownRefresh() {
    this.refreshMessages()
    this.load(true).finally(() => uni.stopPullDownRefresh())
  },
  methods: {
    async signOut() {
      const viewer = this.viewer
      if (!viewer) return
      clearSession()
      this.refreshViewer()
      try { await logout(viewer.token) } catch {
        uni.showToast({title:'本机已退出，请检查网络',icon:'none'})
      }
    },
    myTickets() {
      uni.navigateTo({ url: '/pages/orders/orders?tickets=1' })
    },
    openOrders() {
      uni.navigateTo({ url: '/pages/orders/orders' })
    },
    openMessages() {
      uni.navigateTo({ url: '/pages/messages/messages' })
    },
    async refreshMessages() {
      const run=++this.messageSerial, token=this.viewer?.token
      this.unreadMessages=0
      if (!token) return
      try {
        const response=await fetchMessages(token,null,1)
        if (run!==this.messageSerial || loadSession()?.token!==token) return
        if (response.statusCode===200 && validMessagePage(response.data)) this.unreadMessages=response.data.unreadCount
      } catch { /* The home page remains usable when the message service is unavailable. */ }
    },
    refreshViewer() {
      const previous = this.viewer
      this.viewer = loadSession()
      this.refreshMessages()
      if (previous?.token !== this.viewer?.token) {
        this.lookupOrderNo = ''
        this.latestOrder = null
      }
      if (!this.viewer) {
        this.latestOrderNo = ''
        this.latestOrder = null
        return
      }
      try {
        this.latestOrderNo = uni.getStorageSync(orderStorageKeys(this.viewer).latest) || ''
      } catch (e) {
        this.latestOrderNo = ''
      }
      if (this.latestOrderNo && !this.lookupOrderNo) this.lookupOrderNo = this.latestOrderNo
      this.loadLatestOrder()
    },
    // 首页恢复入口：显示最近订单的当前状态（含已关闭订单的原因与关闭时间）。
    async loadLatestOrder() {
      if (!this.viewer || !this.latestOrderNo || this.latestBusy) return
      this.latestBusy = true
      try {
        const token = this.viewer.token
        const res = await fetchOrder(this.latestOrderNo, token)
        if (this.viewer?.token !== token || loadSession()?.token !== token) return
        if (res.statusCode === 200 && validOrder(res.data) &&
            res.data.orderNo.toUpperCase() === this.latestOrderNo.toUpperCase()) {
          this.latestOrder = res.data
        }
      } catch (e) {
        // 首页的最近订单是辅助信息，失败时不打断景点列表。
      } finally {
        this.latestBusy = false
      }
    },
    dateTime: beijingDateTime,
    closeReasonText(reason) {
      const labels = {
        CANCELLED_BY_TOURIST: '游客主动取消',
        PAYMENT_TIMEOUT: '超时未支付自动关闭',
      }
      return labels[reason] || reason || '未提供关闭原因'
    },
    coverFailed(code, url) {
      const item = this.attractions.find(row => row.code === code && row.cover === url)
      if (item) item.cover = ''
    },
    changeDate(event) {
      if (!validDate(event.detail.value) || event.detail.value < this.today) return
      this.date = event.detail.value
      return this.load()
    },
    changeSort(event) {
      this.sortIndex = Number(event.detail.value)
      return this.load()
    },
    toggleOpen() {
      this.availableOnly = !this.availableOnly
      return this.load()
    },
    async load() {
      const serial = ++this.serial
      this.busy = true
      this.status = 'loading'
      this.error = ''
      try {
        const res = await fetchAvailability({
          keyword: this.keyword, date: this.date, availableOnly: this.availableOnly,
          sort: ['CODE_ASC', 'PRICE_ASC', 'PRICE_DESC'][this.sortIndex],
        })
        if (serial !== this.serial) return
        if (validDate(res.data?.today)) this.today = res.data.today
        if (this.date && (this.date < this.today || (res.statusCode === 400 && this.date === this.today))) {
          this.date = ''
          return this.load()
        }
        if (res.statusCode !== 200) {
          this.status = 'error'
          this.error = res.statusCode === 404
            ? '暂时无法查询景点，请稍后重试。'
            : `服务返回 ${res.statusCode}${res.data && res.data.detail ? '：' + res.data.detail : ''}`
          return
        }
        if (!Array.isArray(res.data?.items) || !validDate(res.data.date)) {
          this.status = 'error'
          this.error = '景点列表数据格式异常，请稍后重试。'
          return
        }
        this.date = res.data.date
        this.attractions = res.data.items.map(item => ({ ...offer(item), cover: mediaUrl(item.coverUrl) }))
        this.status = this.attractions.length ? 'ready' : 'empty'
      } catch (err) {
        if (serial !== this.serial) return
        this.status = 'error'
        this.error = '无法连接景点服务（' + ((err && err.errMsg) || '网络错误') + '），请检查后端地址与网络。'
      } finally {
        if (serial === this.serial) {
          this.busy = false
          this.loaded = true
        }
      }
    },
    refresh() {
      this.refreshMessages()
      this.load(true)
    },
    search() {
      this.load()
    },
    reset() {
      this.keyword = ''
      this.availableOnly = false
      this.sortIndex = 0
      this.load()
    },
    openDetail(code, date = this.date) {
      uni.navigateTo({ url: '/pages/attraction/attraction?code=' + encodeURIComponent(code) + '&date=' + date })
    },
    openOrder() {
      const orderNo = this.lookupOrderNo.trim()
      if (!orderNo) {
        uni.showToast({ title: '请先输入订单号', icon: 'none' })
        return
      }
      uni.navigateTo({ url: '/pages/order/order?orderNo=' + encodeURIComponent(orderNo) })
    },
    openTickets() {
      const orderNo = this.lookupOrderNo.trim() || this.latestOrderNo
      const target = orderNo
        ? '/pages/tickets/tickets?orderNo=' + encodeURIComponent(orderNo)
        : '/pages/tickets/tickets'
      uni.navigateTo({ url: target })
    },
    openDemoSession() {
      uni.navigateTo({ url: '/pages/index/index?code=' + encodeURIComponent(SESSION_CODE) })
    },
  },
}
</script>

<style>
.hero { background: linear-gradient(155deg,#e7f3ff,#fff 65%); }
.date-picker { margin: 24rpx 0 16rpx; background: #fff; border-radius: 16rpx; padding: 24rpx; font-size: 26rpx; color: #184991; }
.filters { font-size: 26rpx; margin-top: 22rpx; }
.only-open { padding: 12rpx 20rpx; background: #f1f4fa; border-radius: 30rpx; }
.only-open.active { background: #1f5fd8; color: white; }
.result { display: flex; gap: 24rpx; align-items: center; }
.cover { width: 172rpx; height: 164rpx; border-radius: 16rpx; flex-shrink: 0; }
.placeholder { background: linear-gradient(145deg,#cde1ff,#e1faf4); color: #477b95; font-size: 68rpx; line-height: 164rpx; text-align: center; }
.result-copy { flex: 1; min-width: 0; }
.day-price { font-size: 30rpx; font-weight: bold; color: #b64c19; }
.day-price.unavailable { color: #55677d; font-size: 26rpx; }
.hero-title {
  display: block;
  font-size: 44rpx;
  font-weight: 700;
  color: #12305e;
}

.search-row {
  display: flex;
  align-items: center;
  gap: 16rpx;
  margin-top: 8rpx;
}

.search-field {
  flex: 1;
  margin-top: 0;
}

.search-btn {
  flex: 0 0 auto;
  padding: 0 28rpx;
  height: 86rpx;
  line-height: 86rpx;
  margin-top: 0;
}

.meta-row {
  margin-top: 16rpx;
}

.hint.left {
  margin-top: 0;
  text-align: left;
}

.meta-links {
  display: flex;
  align-items: center;
  gap: 24rpx;
}

.link {
  font-size: 24rpx;
  color: #1f5fd8;
}

.item {
  padding: 26rpx 28rpx;
}

.item-name {
  font-size: 34rpx;
  font-weight: 650;
}

.item-desc {
  display: block;
  margin-top: 12rpx;
  font-size: 25rpx;
  color: #526075;
  line-height: 1.55;
}

.item-foot {
  margin-top: 16rpx;
}

.item-link {
  font-size: 24rpx;
  color: #1f5fd8;
}

.btn-row {
  display: flex;
  gap: 16rpx;
  margin-top: 18rpx;
}

.btn-row .btn {
  flex: 1;
}

.demo-entry {
  border-left: 7rpx solid #c7d6ef;
}

.demo-title {
  font-size: 30rpx;
  font-weight: 600;
}

.demo-link {
  font-size: 24rpx;
  color: #1f5fd8;
}

.latest-state {
  margin-top: 14rpx;
  padding: 14rpx 18rpx;
  border-radius: 12rpx;
  background: #f6f8fc;
}

.latest-state.closed {
  background: #f3f4f6;
  border-left: 6rpx solid #8a919c;
}

.latest-status {
  display: block;
  font-size: 26rpx;
  font-weight: 600;
}

.latest-detail {
  display: block;
  margin-top: 6rpx;
  font-size: 23rpx;
  color: #526075;
}
</style>
