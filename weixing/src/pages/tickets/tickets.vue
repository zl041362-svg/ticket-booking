<template>
  <view class="page">
    <LoginForm
      v-if="needsLogin"
      title="登录后查看电子票"
      @logged-in="onLoggedIn"
    />

    <template v-else>
      <view class="card">
        <view class="row">
          <text class="section-title">电子票</text>
          <text v-if="viewer" class="pill ok">{{ viewer.username }}</text>
        </view>
        <text class="muted">
          可按订单号查询支付记录与逐张电子票。请妥善保管入园凭证。
        </text>
        <input v-model="inputOrderNo" class="field" maxlength="64" placeholder="订单号（TB-…）" />
        <view class="btn-row">
          <button class="btn primary" :class="{ disabled: busy }" :disabled="busy" @tap="queryEntered">
            {{ busy ? '查询中…' : '查询电子票' }}
          </button>
          <button class="btn" :disabled="busy || !orderNo" @tap="refresh">刷新</button>
        </view>
        <text v-if="error" class="notice">{{ error }}</text>
      </view>

      <StateCard
        v-if="status === 'loading'"
        kind="loading"
        title="正在读取出票结果…"
        message="正在核对电子票状态"
      />
      <StateCard
        v-else-if="status === 'idle'"
        kind="empty"
        title="还没有查询订单"
        message="在上方输入订单号，或从首页「我的订单与电子票」进入。"
      />
      <StateCard
        v-else-if="status === 'error'"
        kind="error"
        title="出票结果读取失败"
        :message="error"
        retry-text="重新查询"
        :busy="busy"
        @retry="load"
      />

      <template v-else-if="status === 'ready' && issuance">
        <view class="card">
          <view class="row">
            <text class="section-title">订单 {{ issuance.orderNo }}</text>
            <text class="pill" :class="statusPillClass">{{ statusPillText }}</text>
          </view>
          <text class="muted tight">
            {{ paid ? '支付完成后已按订单明细逐张出票。' : '当前没有电子票，请打开订单详情确认是否待支付或已关闭。' }}
          </text>
          <text class="mono order-no" selectable>{{ issuance.orderNo }}</text>
          <view v-if="order" class="snapshot">
            <view class="kv">
              <text class="kv-key">成交价（订单快照）</text>
              <text class="kv-val">{{ order.ticketTypeName }} · {{ money(order.unitPriceFen) }} × {{ order.quantity }} 张</text>
            </view>
            <view class="kv">
              <text class="kv-key">成交总额</text>
              <text class="kv-val price">{{ money(order.totalPriceFen) }}</text>
            </view>
            <text class="muted">成交价按下单时的订单快照记录，不随票种现价变化。</text>
          </view>
          <button v-if="!paid" class="btn primary block mt" @tap="goOrder">查看订单详情</button>
        </view>

        <view class="card">
          <TicketList :issuance="issuance" :use-state="useState" @select="openTicket" />
        </view>
        <NearbyPanel v-if="order && paid && useState === 'USABLE'" :session-code="order.sessionCode" />

        <text class="hint">每张票独立核销，请按入园人数逐张出示。</text>
      </template>
    </template>
  </view>
</template>

<script>
import { fetchIssuance, fetchOrder } from '../../api/booking.js'
import { orderUseState, validIssuance } from '../../services/contracts.js'
import { money, orderStorageKeys, validOrder } from '../../services/booking.js'
import { clearSession, loadSession } from '../../services/session-store.js'
import StateCard from '../../components/StateCard.vue'
import TicketList from '../../components/TicketList.vue'
import LoginForm from '../../components/LoginForm.vue'
import NearbyPanel from '../../components/NearbyPanel.vue'

export default {
  components: { StateCard, TicketList, LoginForm, NearbyPanel },
  data() {
    return {
      orderNo: '',
      inputOrderNo: '',
      viewer: null,
      needsLogin: false,
      status: 'idle',
      error: '',
      busy: false,
      loaded: false,
      issuance: null, version: 0,
      order: null,
    }
  },
  computed: {
    paid() {
      return !!(this.issuance && this.issuance.payment)
    },
    // 冻结/退款以订单派生状态为准；订单没读到时留空，TicketList 会失败关闭、不放出二维码入口。
    useState() {
      return orderUseState(this.order)
    },
    statusPillText() {
      if (this.useState === 'REFUND_FROZEN') return '退票办理中'
      if (this.useState === 'REFUNDED') return '已退款'
      return this.paid ? '已支付' : '暂无出票'
    },
    statusPillClass() {
      if (this.useState === 'REFUND_FROZEN') return 'warn'
      if (this.useState === 'REFUNDED') return 'gray'
      return this.paid ? 'ok' : 'warn'
    },
  },
  onLoad(query) {
    const param = (query && typeof query.orderNo === 'string') ? query.orderNo.trim() : ''
    this.orderNo = param
    this.inputOrderNo = param
    this.viewer = loadSession()
    if (!this.viewer) {
      this.needsLogin = true
      return
    }
    if (!this.orderNo) this.orderNo = this.latestOrderNo()
    this.inputOrderNo = this.orderNo
    if (this.orderNo) this.load()
  },
  onShow() {
    const current = loadSession()
    if (this.viewer?.token !== current?.token) {
      this.viewer = current
      this.needsLogin = !current
      this.inputOrderNo = this.orderNo = ''
      this.status = 'idle'
      this.issuance = this.order = null
      return
    }
    // 从二维码页返回时重新查询，票状态与订单快照价都取最新值。
    if (this.loaded && this.orderNo && !this.busy) this.load(true)
  },
  onHide() {
    this.version++
    this.issuance = this.order = null
    this.busy = false
    this.loaded = true
    this.status = 'idle'
  },
  onUnload() { this.version++ },
  onPullDownRefresh() {
    if (!this.orderNo) {
      uni.stopPullDownRefresh()
      return
    }
    this.load(true).finally(() => uni.stopPullDownRefresh())
  },
  methods: {
    money,
    refresh() {
      this.load(true)
    },
    latestOrderNo() {
      if (!this.viewer) return ''
      try {
        const value = uni.getStorageSync(orderStorageKeys(this.viewer).latest)
        return typeof value === 'string' ? value : ''
      } catch (e) {
        return ''
      }
    },
    onLoggedIn(viewer) {
      this.viewer = viewer
      this.needsLogin = false
      this.error = ''
      if (!this.orderNo) this.orderNo = this.latestOrderNo()
      if (!this.inputOrderNo) this.inputOrderNo = this.orderNo
      if (this.orderNo) this.load()
    },
    queryEntered() {
      const value = this.inputOrderNo.trim()
      if (!value) {
        this.error = '请先输入订单号。'
        return
      }
      this.orderNo = value
      this.load()
    },
    async load(silent = false) {
      if (this.busy || !this.orderNo) return
      const viewer = this.viewer
      if (!viewer) {
        this.needsLogin = true
        return
      }
      this.busy = true
      const version = ++this.version
      if (!silent) this.status = 'loading'
      this.error = ''
      try {
        // 出票结果与订单快照并行读取；订单只用于展示成交价，读不到不影响电子票。
        const [res, orderRes] = await Promise.all([
          fetchIssuance(this.orderNo, viewer.token),
          fetchOrder(this.orderNo, viewer.token).catch(() => null),
        ])
        if (version !== this.version || loadSession()?.token !== viewer.token) return
        if (res.statusCode === 401) {
          clearSession()
          this.viewer = null
          this.needsLogin = true
          this.issuance = null
          this.order = null
          this.status = 'idle'
          this.error = '登录已失效，请重新登录后查询。'
          return
        }
        if (res.statusCode === 200 && validIssuance(res.data, this.orderNo)) {
          this.issuance = res.data
          this.status = 'ready'
          this.order = orderRes && orderRes.statusCode === 200 && validOrder(orderRes.data) &&
            orderRes.data.orderNo.toUpperCase() === this.orderNo.toUpperCase() ? orderRes.data : null
          this.saveLatest(res.data.orderNo)
          return
        }
        this.issuance = null
        this.order = null
        this.status = 'error'
        if (res.statusCode === 404) {
          this.error = '未查到该订单（404）。订单号仅能由下单账户本人查询。'
        } else if (res.statusCode === 200) {
          this.error = '出票数据格式异常，请稍后重试。'
        } else {
          this.error = (res.data && res.data.detail) || `出票查询失败（${res.statusCode}），请稍后重试。`
        }
      } catch (err) {
        this.status = 'error'
        this.error = '无法连接出票服务（' + ((err && err.errMsg) || '网络错误') + '），请稍后重试。'
      } finally {
        if (version === this.version) {
          this.busy = false
          this.loaded = true
        }
      }
    },
    saveLatest(orderNo) {
      if (!this.viewer) return
      try {
        uni.setStorageSync(orderStorageKeys(this.viewer).latest, orderNo)
      } catch (e) {
        // 忽略：仅影响下次自动带入。
      }
    },
    goOrder() {
      uni.navigateTo({ url: '/pages/order/order?orderNo=' + encodeURIComponent(this.issuance.orderNo) })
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
.order-no {
  display: block;
  margin-top: 12rpx;
  font-size: 30rpx;
  font-weight: 650;
}

.tight {
  margin-top: 6rpx;
}

.btn-row {
  display: flex;
  gap: 16rpx;
  margin-top: 18rpx;
}

.btn-row .btn {
  flex: 1;
}

.snapshot {
  margin-top: 18rpx;
  padding-top: 6rpx;
  border-top: 1rpx solid #eef1f5;
}

.snapshot .kv {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 20rpx;
  padding: 8rpx 0;
}

.snapshot .kv-key {
  flex: 0 0 auto;
  font-size: 24rpx;
  color: #8a919c;
}

.snapshot .kv-val {
  flex: 1;
  text-align: right;
  font-size: 26rpx;
  word-break: break-all;
}

.snapshot .price {
  color: #184991;
  font-weight: 650;
}
</style>
