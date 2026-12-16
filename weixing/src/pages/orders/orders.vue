<template>
  <view class="page">
    <LoginForm v-if="!viewer" title="登录后查看我的订单" @logged-in="login" />
    <block v-else>
      <view class="card">
        <view class="row">
          <text class="section-title">{{ viewer.username }} 的{{ tickets ? '电子票' : '订单' }}</text>
          <text class="link" @tap="refresh">刷新</text>
        </view>
        <picker :range="labels" :value="filter" @change="select">
          <button class="btn">{{ labels[filter] }} ▾</button>
        </picker>
      </view>
      <view v-for="item in items" :key="item.orderNo" class="card">
        <view class="row"><text class="section-title">{{ item.attractionName }}</text>
          <text class="pill">{{ states[item.status] }}</text></view>
        <text class="line">{{ item.visit }} · {{ item.ticketTypeName }} × {{ item.quantity }}</text>
        <text class="line">{{ item.total }} · 已使用 {{ item.usedCount }}/{{ item.quantity }}</text>
        <button class="btn primary" @tap="open(item.orderNo)">{{ tickets ? '查看电子票' : '查看订单与电子票' }}</button>
      </view>
      <button v-if="cursor && !busy && !error" class="btn" @tap="more">加载更多</button>
      <text v-if="busy" class="line">正在查询订单…</text>
      <text v-else-if="!error && !items.length" class="line">没有符合条件的订单，请切换筛选或确认登录账号。</text>
    </block>
    <view v-if="error" class="card"><text>{{ error }}</text>
      <button v-if="viewer" class="btn" @tap="refresh">重新加载</button></view>
  </view>
</template>
<script>
import LoginForm from '../../components/LoginForm.vue'
import { loadSession, clearSession } from '../../services/session-store.js'
import { fetchOrders } from '../../api/booking.js'
import { money, beijingDateTime } from '../../services/booking.js'

const groups = ['ALL','PENDING_PAYMENT','PAID','REFUND_PROCESSING','REFUNDED','CLOSED']
const states = { PENDING_PAYMENT:'待支付', PAID:'已支付', REFUND_REVIEWING:'退票审核中',
  REFUNDING:'退款中', REFUNDED:'已退款', CLOSED:'已关闭' }

export default {
  components: { LoginForm },
  data() {
    return { labels:['全部','待支付','已支付','退票处理中','已退款','已关闭'], states,
      filter:0, tickets:false, items:[], cursor:null, busy:false, error:'', viewer:null, version:0 }
  },
  onLoad(query) {
    this.tickets = query?.tickets === '1'
    if (this.tickets) uni.setNavigationBarTitle({ title:'我的电子票' })
  },
  onShow() { this.login(loadSession()) },
  onHide() { this.invalidate() },
  onUnload() { this.invalidate() },
  onPullDownRefresh() { this.refresh().finally(() => uni.stopPullDownRefresh()) },
  methods: {
    invalidate() {
      this.version++
      this.items = []
      this.cursor = null
      this.busy = false
      this.viewer = null
    },
    login(viewer) {
      if (this.viewer?.username !== viewer?.username) this.filter = this.tickets ? 2 : 0
      this.viewer = viewer
      return this.refresh()
    },
    select(e) { this.filter = Number(e.detail.value); this.refresh() },
    refresh() { return this.load(false) },
    more() { if (!this.busy && this.cursor) this.load(true) },
    async load(append) {
      const version = ++this.version
      this.error = ''
      if (!append) { this.items = []; this.cursor = null }
      if (!this.viewer) return
      const token = this.viewer.token
      this.busy = true
      try {
        const {statusCode, data} = await fetchOrders(token, groups[this.filter], this.cursor)
        if (version !== this.version) return
        if (loadSession()?.token !== token || statusCode === 401) {
          if (loadSession()?.token === token) clearSession()
          this.invalidate()
          this.error = '登录状态已变化，请重新登录。'
          return
        }
        if (statusCode !== 200 || !Array.isArray(data?.items) ||
          !data.items.every(i => i.orderNo && states[i.status] && Number.isSafeInteger(i.totalPriceFen)
            && Number.isInteger(i.usedCount) && i.usedCount >= 0 && i.usedCount <= i.quantity)) {
          throw new Error('订单数据异常')
        }
        const rows = data.items.map(i => ({...i, visit:beijingDateTime(i.startsAt), total:money(i.totalPriceFen)}))
        this.items = this.items.concat(rows)
        this.cursor = data.nextCursor
      } catch {
        if (version === this.version) this.error = '暂时无法读取订单，请刷新后重试。'
      } finally {
        if (version === this.version) this.busy = false
      }
    },
    open(no) {
      if (loadSession()?.token !== this.viewer?.token) return this.login(loadSession())
      const path = this.tickets ? '/pages/tickets/tickets' : '/pages/order/order'
      uni.navigateTo({url:path + '?orderNo=' + encodeURIComponent(no)})
    }
  }
}
</script>
<style scoped>
.line { display:block; margin:20rpx 0; color:#506762 }
.btn { margin-top:20rpx }
</style>
