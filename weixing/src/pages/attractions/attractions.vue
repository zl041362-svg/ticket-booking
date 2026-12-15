<template>
  <view class="page">
    <view class="card hero">
      <text class="hero-title">找景点 · 订门票</text>
      <button class="btn primary" @tap="openOrders">我的订单</button>
      <text class="section-sub">按景点名称或地区搜索，场次、余票与票价直接从后端读取。</text>
      <view class="search-row">
        <input
          v-model="keyword"
          class="field search-field"
          confirm-type="search"
          maxlength="120"
          placeholder="景点名称或地区，例如：青岚山 / 福州"
          :disabled="busy"
          @confirm="search"
        />
        <button class="btn primary search-btn" :class="{ disabled: busy }" :disabled="busy" @tap="search">
          {{ busy ? '查询中…' : '搜索' }}
        </button>
      </view>
      <view class="row meta-row">
        <text class="hint left">共 {{ attractions.length }} 个景点{{ keyword ? ' · 关键词“' + keyword + '”' : '' }}</text>
        <view class="meta-links">
          <text class="link" @tap="refresh">刷新</text>
          <text v-if="keyword" class="link" @tap="reset">查看全部</text>
        </view>
      </view>
    </view>

    <StateCard
      v-if="status === 'loading'"
      kind="loading"
      title="正在读取景点…"
      :message="'GET /api/v1/attractions'"
    />
    <StateCard
      v-else-if="status === 'error'"
      kind="error"
      title="景点服务暂不可用"
      :message="error"
      retry-text="重新加载"
      :busy="busy"
      @retry="load"
    />
    <StateCard
      v-else-if="status === 'empty'"
      kind="empty"
      title="没有找到匹配的景点"
      :message="'没有名称或地区包含“' + keyword + '”的景点，换个关键词试试。'"
      retry-text="查看全部景点"
      :busy="busy"
      @retry="reset"
    />

    <view v-else class="list">
      <view v-for="item in attractions" :key="item.code" class="card item" @tap="openDetail(item.code)">
        <view class="row">
          <text class="item-name">{{ item.name }}</text>
          <text class="pill">{{ item.region || '未标注地区' }}</text>
        </view>
        <text class="item-desc">{{ summary(item.description) }}</text>
        <view class="row item-foot">
          <text class="item-code mono">{{ item.code }}</text>
          <text class="item-link">查看场次 ›</text>
        </view>
      </view>
    </view>

    <view class="card">
      <view class="row">
        <text class="section-title">我的订单与电子票</text>
        <text v-if="viewer" class="pill ok">{{ viewer.username }}</text>
        <text v-else class="pill gray">未登录</text>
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

    <view class="card demo-entry" @tap="openDemoSession">
      <view class="row">
        <text class="demo-title">场次票额演示页</text>
        <text class="demo-link">M1.1 下单流程 ›</text>
      </view>
      <text class="muted">保留原有场次票额、登录、选票、下单与待支付恢复流程。</text>
    </view>
  </view>
</template>

<script>
import { fetchAttractions } from '../../api/attractions.js'
import { fetchOrder } from '../../api/booking.js'
import { validAttractionList } from '../../services/contracts.js'
import { loadSession } from '../../services/session-store.js'
import { beijingDateTime, orderStorageKeys, validOrder } from '../../services/booking.js'
import { SESSION_CODE } from '../../config/index.js'
import StateCard from '../../components/StateCard.vue'

export default {
  components: { StateCard },
  data() {
    return {
      keyword: '',
      attractions: [],
      status: 'loading',
      error: '',
      busy: false,
      loaded: false,
      viewer: null,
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
  onPullDownRefresh() {
    this.load(true).finally(() => uni.stopPullDownRefresh())
  },
  methods: {
    openOrders() {
      uni.navigateTo({ url: '/pages/orders/orders' })
    },
    refreshViewer() {
      const previous = this.viewer
      this.viewer = loadSession()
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
    summary(description) {
      const text = (description || '').trim()
      if (!text) return '暂无简介。'
      return text.length > 60 ? text.slice(0, 60) + '…' : text
    },
    async load(silent = false) {
      if (this.busy) return
      this.busy = true
      if (!silent) this.status = 'loading'
      this.error = ''
      try {
        const res = await fetchAttractions(this.keyword)
        if (res.statusCode !== 200) {
          this.status = 'error'
          this.error = res.statusCode === 404
            ? '景点接口尚未上线（404），请稍后重试。'
            : `服务返回 ${res.statusCode}${res.data && res.data.detail ? '：' + res.data.detail : ''}`
          return
        }
        if (!validAttractionList(res.data)) {
          this.status = 'error'
          this.error = '景点列表数据格式异常，请稍后重试。'
          return
        }
        this.attractions = res.data
        this.status = res.data.length ? 'ready' : 'empty'
      } catch (err) {
        this.status = 'error'
        this.error = '无法连接景点服务（' + ((err && err.errMsg) || '网络错误') + '），请检查后端地址与网络。'
      } finally {
        this.busy = false
        this.loaded = true
      }
    },
    refresh() {
      this.load(true)
    },
    search() {
      this.load()
    },
    reset() {
      this.keyword = ''
      this.load()
    },
    openDetail(code) {
      uni.navigateTo({ url: '/pages/attraction/attraction?code=' + encodeURIComponent(code) })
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

.item-code {
  color: #8a919c;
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
