<template>
  <view class="page">
    <StateCard
      v-if="verifying"
      kind="loading"
      title="正在核对电子票"
    />
    <StateCard
      v-else-if="error"
      kind="error"
      title="无法显示电子票"
      :message="error"
      :retry-text="orderNo && ordinal ? '重新核对' : ''"
      @retry="verifyWithServer"
    />

    <template v-else>
      <view class="card">
        <view class="row">
          <text class="section-title">本单电子票</text>
          <text class="pill ok">已核销 {{ usedCount }}/{{ ticketCount }}</text>
        </view>
        <view class="ticket-tabs">
          <button v-for="item in ticketChoices" :key="item.ordinal" class="btn ticket-tab"
            :class="item.ordinal === ordinal ? 'primary' : ''" @tap="switchTicket(item.ordinal)">
            第 {{ item.ordinal }} 张 · {{ ticketLabel(item.status) }}
          </button>
        </view>
        <button v-if="nextOrdinal" class="btn primary block mt" @tap="switchTicket(nextOrdinal)">下一张未用票 · 第 {{ nextOrdinal }} 张</button>
      </view>
      <view v-for="(restriction,i) in restrictions" :key="i" class="card">
        <text class="section-title">{{ restriction.kind === 'SALES_PAUSE' ? '暂停销售' : '临时闭园' }}</text>
        <text class="notice">{{ dateTime(restriction.start) }} 至 {{ dateTime(restriction.end) }}</text>
        <text class="muted">{{ restriction.reason }} · {{ restriction.notice }}</text>
      </view>
      <view v-if="blocked" class="card blocked-card">
        <view class="row">
          <text class="section-title">{{ blockedTitle }}</text>
          <text class="pill warn">{{ blockedShort }}</text>
        </view>
        <text class="notice">{{ blockedMessage }}</text>
        <view class="kv">
          <text class="kv-key">景点</text>
          <text class="kv-val">{{ attractionName }}</text>
        </view>
        <view class="kv">
          <text class="kv-key">时段</text>
          <text class="kv-val">{{ dateTime(startsAt) }} 至 {{ dateTime(endsAt) }}</text>
        </view>
        <view class="kv">
          <text class="kv-key">票序号</text>
          <text class="kv-val">第 {{ ordinal }} 张</text>
        </view>
        <view class="kv">
          <text class="kv-key">订单号</text>
          <text class="kv-val mono">{{ orderNo || '—' }}</text>
        </view>
        <text class="muted">{{ verifyNote }}</text>
        <button class="btn block mt" @tap="verifyWithServer">重新核对</button>
      </view>

      <template v-else>
        <view class="card qr-card">
          <view class="row">
            <text class="section-title">入园二维码</text>
            <text class="pill" :class="status === 'UNUSED' ? 'ok' : 'gray'">{{ statusText }}</text>
          </view>
          <view class="qr-holder">
            <canvas id="qr" canvas-id="qr" type="2d" class="qr-canvas"></canvas>
          </view>
          <button class="btn block mt" :disabled="!matrix" @tap="renderQr(0)">重新绘制二维码</button>
        </view>

        <view class="card">
          <view class="row">
            <text class="section-title">票码</text>
            <text class="hint inline">第 {{ ordinal }} 张</text>
          </view>
          <text class="ticket-code mono" selectable>{{ ticketCode }}</text>
          <button class="btn block mt" @tap="copyCode">复制票码</button>
          <view class="divider"></view>
          <view class="kv">
            <text class="kv-key">景点</text>
            <text class="kv-val">{{ attractionName }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">时段</text>
            <text class="kv-val">{{ dateTime(startsAt) }} 至 {{ dateTime(endsAt) }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">订单号</text>
            <text class="kv-val mono">{{ orderNo || '—' }}</text>
          </view>
          <view class="kv">
            <text class="kv-key">时区</text>
            <text class="kv-val">北京时间 UTC+8</text>
          </view>
          <text class="muted">{{ verifyNote }}</text>
        </view>

        <text class="hint">入园时向工作人员出示此二维码；也可手输票码核对。</text>
      </template>
    </template>
  </view>
</template>

<script>
import { encodeQr } from '../../utils/qr.js'
import { fetchIssuance, fetchOrder } from '../../api/booking.js'
import { orderUseState, ticketStatusText, validIssuance } from '../../services/contracts.js'
import { beijingDateTime, validOrder } from '../../services/booking.js'
import { parseInstant } from '../../utils/time.js'
import { loadSession } from '../../services/session-store.js'
import StateCard from '../../components/StateCard.vue'

export default {
  components: { StateCard },
  data() {
    return {
      orderNo: '',
      ticketCode: '',
      attractionName: '',
      startsAt: '',
      endsAt: '',
      ordinal: 1, nextOrdinal: 0,
      ticketChoices: [],
      ticketCount: 0,
      usedCount: 0,
      status: 'UNUSED',
      matrix: null,
      error: '',
      verifying: true,
      verifyNote: '',
      restrictions: [],
      useState: '',
      blocked: false,
      blockedTitle: '',
      blockedShort: '',
      blockedMessage: '',
      loadedOnce: false,
      visible: true,
      networkAvailable: true,
      validUntil: 0,
      verifiedToken: '',
    }
  },
  computed: {
    statusText() {
      return ticketStatusText(this.status)
    },
  },
  onLoad(query) {
    const params = query || {}
    this.ordinal = Number(params.ordinal) || 0
    this.orderNo = typeof params.orderNo === 'string' ? params.orderNo : ''
  },
  onHide() {
    this.visible = false
    this.stopNetworkWatch()
    this.invalidate()
  },
  onUnload() {
    this.visible = false
    this.stopNetworkWatch()
    this.invalidate()
  },
  onReady() {
    this.verifyWithServer()
  },
  onShow() {
    this.visible = true
    this.networkAvailable = true
    this.startNetworkWatch()
    // 契约 §2.5：回到前台必须按服务端真实状态重查，不能沿用内存里的二维码。
    if (this.loadedOnce) this.verifyWithServer()
  },
  methods: {
    dateTime: beijingDateTime,
    ticketLabel: ticketStatusText,
    startNetworkWatch() {
      if (this.networkListener || typeof uni.onNetworkStatusChange !== 'function') return
      this.networkListener = ({ isConnected }) => {
        if (!this.visible) return
        this.networkAvailable = isConnected !== false
        if (!this.networkAvailable) {
          this.invalidate()
          this.error = '网络已断开，恢复连接后重新核对电子票。'
          this.verifying = false
        } else this.verifyWithServer()
      }
      uni.onNetworkStatusChange(this.networkListener)
    },
    stopNetworkWatch() {
      if (this.networkListener && typeof uni.offNetworkStatusChange === 'function') {
        uni.offNetworkStatusChange(this.networkListener)
        this.networkListener = null
      }
    },
    switchTicket(ordinal = this.nextOrdinal) {
      if (!ordinal || this.verifying || !this.ticketChoices.some(t => t.ordinal === ordinal)) return
      this.ordinal = ordinal
      this.verifyWithServer()
    },
    invalidate() {
      clearTimeout(this.refreshTimer)
      clearTimeout(this.renderTimer)
      clearInterval(this.sessionTimer)
      this.ticketCode = ''
      this.verifyNote = ''
      this.restrictions = []
      this.validUntil = 0
      this.verifiedToken = ''
      this.nextOrdinal = 0
      this.ticketChoices = []
      this.ticketCount = 0
      this.usedCount = 0
      this.sequence = (this.sequence || 0) + 1
      this.matrix = null
      this.verifying = true
      this.loadedOnce = true
    },
    async verifyWithServer() {
      if (!this.visible) return
      this.invalidate()
      const seq = this.sequence
      const startedAt = Date.now()
      let refreshAt = startedAt + 30000
      let refresh = true
      this.verifying = true
      this.error = ''
      this.matrix = null
      this.blocked = false
      try {
        if (!this.networkAvailable) {
          this.error = '网络已断开，恢复连接后重新核对电子票。'
          return
        }
        const viewer = loadSession()
        if (!viewer) {
          this.error = '请返回订单页登录后再查看电子票。'
          refresh = false
          return
        }
        if (!Number.isInteger(this.ordinal) || this.ordinal < 1 || !this.orderNo) {
          this.error = '请从电子票列表打开单张票。'
          refresh = false
          return
        }
        // 出票与订单并行读取：订单只用于冻结/退款判定，读不到就失败关闭。
        const [res, orderRes] = await Promise.all([
          fetchIssuance(this.orderNo, viewer.token),
          fetchOrder(this.orderNo, viewer.token).catch(() => null),
        ])
        if (seq !== this.sequence || viewer.token !== loadSession()?.token) {
          if (seq === this.sequence) this.error = '登录已变化，请重新核对。'
          return
        }
        if (res.statusCode === 401 || (orderRes && orderRes.statusCode === 401)) {
          this.error = '登录已失效，请返回订单页重新登录。'
          refresh = false
          return
        }
        if (res.statusCode !== 200 || !validIssuance(res.data, this.orderNo)) {
          this.error = '暂时无法核对这张票，请返回电子票列表或重试。'
          return
        }
        const ticket = res.data.tickets.find((item) => item.ordinal === this.ordinal)
        if (!res.data.payment || !ticket) {
          this.error = '订单中没有这张电子票。请返回电子票列表。'
          return
        }
        this.attractionName = ticket.attractionName
        this.startsAt = ticket.startsAt
        this.endsAt = ticket.endsAt
        this.ordinal = ticket.ordinal
        this.status = ticket.status
        this.restrictions = Array.isArray(ticket.restrictions) ? ticket.restrictions : []
        const order = orderRes && orderRes.statusCode === 200 && validOrder(orderRes.data) &&
          orderRes.data.orderNo.toUpperCase() === this.orderNo.toUpperCase() ? orderRes.data : null
        if (!order || res.data.tickets.length !== order.quantity ||
          res.data.payment.amountFen !== order.totalPriceFen ||
          new Set(res.data.tickets.map(t => t.ordinal)).size !== res.data.tickets.length) {
          this.error = '订单状态尚未核对一致，请重新核对。'
          return
        }
        this.useState = orderUseState(order)
        this.ticketChoices = res.data.tickets.map(t => ({ ordinal: t.ordinal, status: t.status }))
          .sort((a, b) => a.ordinal - b.ordinal)
        this.ticketCount = this.ticketChoices.length
        this.usedCount = this.ticketChoices.filter(t => t.status === 'USED').length
        const receivedAt = Date.now()
        const stamps = [res.serverTime, orderRes?.serverTime].filter(Number.isFinite)
        // Date 响应头精度为秒，保守计入本次请求耗时，避免慢响应把旧票码重新显示。
        const serverTime = stamps.length ? Math.max(...stamps) + 1000 + (receivedAt - startedAt) : receivedAt
        const boundary = parseInstant(ticket.nextBoundaryAt)
        const end = parseInstant(ticket.endsAt)
        const starts = parseInstant(ticket.startsAt)
        const earlier = [boundary, end, starts, parseInstant(order.nextBoundaryAt)]
          .filter(t => Number.isFinite(t) && t > serverTime)
        refreshAt = Math.min(refreshAt, ...earlier.map(t => receivedAt + t - serverTime))
        // 若服务端返回的下一边界在响应途中已到，立即重新核对。
        if (Number.isFinite(boundary) && boundary <= serverTime) refreshAt = receivedAt + 1000
        this.validUntil = Math.min(refreshAt, receivedAt + end - serverTime,
          Number.isFinite(boundary) ? receivedAt + boundary - serverTime : Infinity,
          parseInstant(viewer.expiresAt) - 15000 || Infinity)
        this.verifiedToken = viewer.token
        const others = res.data.tickets.filter(t => order.status === 'PAID' && this.useState === 'USABLE' &&
          t.ordinal !== this.ordinal && t.status === 'UNUSED' && t.canDisplayCode === true && parseInstant(t.endsAt) > serverTime)
          .sort((a, b) => a.ordinal - b.ordinal)
        this.nextOrdinal = (others.find(t => t.ordinal > this.ordinal) || others[0])?.ordinal || 0
        // 只有 USABLE 且该票未使用才展示可核验票码；已核销、冻结、已退款、状态未知一律失败关闭。
        if (order.status !== 'PAID' || this.useState !== 'USABLE' || ticket.status !== 'UNUSED') {
          this.applyBlocked(this.useState, ticket.status)
          return
        }
        if (ticket.canDisplayCode !== true || !/^ET-[0-9A-F]{32}$/.test(ticket.ticketCode) ||
          !(this.validUntil > receivedAt)) {
          this.blocked = true
          this.blockedTitle = '暂不可出示'
          if (ticket.redeemReason === 'TEMPORARY_CLOSURE') {
            this.blockedShort = '临时闭园'
            this.blockedMessage = '预计 ' + this.dateTime(ticket.closureEndsAt) + ' 后重新核对。'
          } else if (ticket.redeemReason === 'SESSION_ENDED' || end <= serverTime) {
            this.blockedShort = '已过期'
            this.blockedMessage = '场次已结束，不能入园。'
          } else {
            this.blockedShort = '状态待确认'
            this.blockedMessage = '票码状态正在变化，请重新核对。'
          }
          return
        }
        this.ticketCode = ticket.ticketCode
        this.matrix = encodeQr(ticket.ticketCode, { ecLevel: 'M' })
        this.verifyNote = ticket.closureStartsAt ? '临时闭园时段 ' + this.dateTime(ticket.closureStartsAt) + ' 至 ' + this.dateTime(ticket.closureEndsAt) :
          (ticket.canRedeem === false ? '尚未开场，请在入园时段使用。' : '票码已与服务端出票记录核对一致。')
      } catch (err) {
        if (seq === this.sequence) this.error = '暂时无法核对电子票，请检查网络后重试。'
      } finally {
        if (seq !== this.sequence) return
        this.verifying = false
        this.loadedOnce = true
        if (this.matrix) this.$nextTick(() => this.renderQr(0))
        if (this.visible && refresh) {
          const deadline = this.matrix ? this.validUntil : refreshAt
          this.refreshTimer = setTimeout(() => this.verifyWithServer(), Math.max(0, deadline - Date.now()))
          this.sessionTimer = setInterval(() => {
            if (this.verifiedToken && loadSession()?.token !== this.verifiedToken) {
              this.verifyWithServer()
            }
          }, 500)
        }
      }
    },
    applyBlocked(state, ticketStatus) {
      this.blocked = true
      this.matrix = null
      // 三种阻断文案必须可区分：已核销 / 退票办理中 / 已退款作废。
      if (ticketStatus === 'USED') {
        this.blockedShort = '已核销'
        this.blockedTitle = '该票已核销，票码不可再用'
        this.blockedMessage = '该票已完成入园核销，二维码已失效，不能重复入园。'
        this.verifyNote = '服务端票状态为已核销（USED），本页不展示票码。'
        return
      }
      if (ticketStatus === 'VOID' || state === 'REFUNDED') {
        this.blockedShort = '已退款'
        this.blockedTitle = '票码已作废'
        this.blockedMessage = '该订单退款已完成，全部票码已作废，不能入园。'
        this.verifyNote = '服务端票状态为已作废（VOID），本页不展示票码。'
        return
      }
      if (state === 'REFUND_FROZEN') {
        this.blockedShort = '退票办理中'
        this.blockedTitle = '退票办理中，票码暂停使用'
        this.blockedMessage = '该订单正在退票审核或退款处理中，整单已冻结，暂不可出示或入园。'
        this.verifyNote = '退票办理期间不展示票码；若退票被驳回或失败，订单恢复为已支付后票码可正常使用。'
        return
      }
      this.blockedShort = '状态待确认'
      this.blockedTitle = '票码状态待确认'
      this.blockedMessage = '暂时无法确认订单是否被冻结，出于安全暂不展示票码，请稍后重新核对。'
      this.verifyNote = '未取到订单的可用状态，请返回订单页刷新后再试。'
    },
    measureCanvas() {
      return new Promise((resolve) => {
        const run = (scoped) => {
          try {
            const query = uni.createSelectorQuery()
            const target = scoped ? query.in(this) : query
            target.select('#qr').fields({ node: true, size: true }).exec((res) => {
              if (res && res[0] && res[0].width) resolve(res[0])
              else if (!scoped) run(true)
              else resolve(null)
            })
          } catch (e) {
            if (!scoped) run(true)
            else resolve(null)
          }
        }
        run(false)
      })
    },
    async renderQr(attempt) {
      if (!this.canPresent()) return
      const seq = this.sequence
      const info = await this.measureCanvas()
      if (seq !== this.sequence || !this.canPresent()) return
      if ((!info || !info.width) && attempt < 3) {
        this.renderTimer = setTimeout(() => {
          if (seq === this.sequence) this.renderQr(attempt + 1)
        }, 150)
        return
      }
      const width = info && info.width ? info.width : uni.upx2px(600)
      const canvas = info && info.node
      if (canvas && typeof canvas.getContext === 'function') {
        const dpr = (uni.getSystemInfoSync().pixelRatio || 2)
        canvas.width = Math.round(width * dpr)
        canvas.height = Math.round(width * dpr)
        const ctx = canvas.getContext('2d')
        ctx.scale(dpr, dpr)
        this.paint(ctx, width)
        return
      }
      // 2d canvas 不可用时退回旧版 canvas-id 绘制。
      const ctx = uni.createCanvasContext('qr', this)
      this.paint(ctx, width)
      if (ctx.draw) ctx.draw()
    },
    paint(ctx, width) {
      const { size, modules } = this.matrix
      const quiet = 4
      const module = Math.max(2, Math.min(8, Math.floor(width / (size + quiet * 2))))
      const qrSize = module * size
      const offset = Math.floor((width - qrSize) / 2)

      const fill = (color) => {
        if (typeof ctx.setFillStyle === 'function') ctx.setFillStyle(color)
        else ctx.fillStyle = color
      }

      fill('#ffffff')
      ctx.fillRect(0, 0, width, width)
      fill('#000000')
      for (let row = 0; row < size; row += 1) {
        for (let col = 0; col < size; col += 1) {
          if (modules[row][col]) ctx.fillRect(offset + col * module, offset + row * module, module, module)
        }
      }
    },
    copyCode() {
      if (!this.canPresent()) {
        if (this.visible && !this.verifying) this.verifyWithServer()
        return
      }
      uni.setClipboardData({ data: this.ticketCode })
    },
    canPresent() {
      return this.visible && this.networkAvailable && this.matrix && !this.verifying && !this.blocked &&
        this.verifiedToken && this.verifiedToken === loadSession()?.token && Date.now() < this.validUntil
    },
  },
}
</script>

<style>
.qr-card {
  text-align: center;
}
.ticket-tabs { display: flex; flex-wrap: wrap; gap: 12rpx; margin-top: 16rpx; }
.ticket-tab { margin: 0; flex: 1 1 180rpx; font-size: 25rpx; }

.qr-holder {
  display: flex;
  justify-content: center;
  margin-top: 20rpx;
}

.qr-canvas {
  width: 600rpx;
  height: 600rpx;
  background: #ffffff;
}

.ticket-code {
  display: block;
  margin-top: 14rpx;
  padding: 18rpx;
  border-radius: 12rpx;
  background: #f6f8fc;
  font-size: 30rpx;
  letter-spacing: 1rpx;
  word-break: break-all;
  text-align: center;
}

.hint.inline {
  margin-top: 0;
}

.blocked-card {
  border-left: 7rpx solid #c37223;
}

.notice {
  display: block;
  margin: 18rpx 0;
  padding: 18rpx 22rpx;
  border-radius: 14rpx;
  background: #fff7e8;
  font-size: 26rpx;
  line-height: 1.5;
}

.kv {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 20rpx;
  padding: 10rpx 0;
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
</style>
