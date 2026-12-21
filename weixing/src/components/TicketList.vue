<template>
  <view class="ticket-block">
    <view v-if="issuance.payment" class="pay-box">
      <view class="kv">
        <text class="kv-key">支付号</text>
        <text class="kv-val mono">{{ issuance.payment.paymentNo }}</text>
      </view>
      <view class="kv">
        <text class="kv-key">支付时间</text>
        <text class="kv-val">{{ dateTimeFull(issuance.payment.paidAt) }}</text>
      </view>
      <view class="kv">
        <text class="kv-key">实付金额</text>
        <text class="kv-val price">{{ money(issuance.payment.amountFen) }}</text>
      </view>
    </view>
    <view v-else class="notice">该订单尚未支付，暂无支付记录。</view>

    <view v-if="frozen" class="notice warn">退票办理中，票码已冻结，不可出示、不可入园。</view>
    <view v-else-if="refunded" class="notice">退款已完成，全部票码已作废。</view>
    <view v-else-if="!usable" class="notice">票码状态暂未确认，暂不可出示；请返回订单页刷新。</view>
    <view v-else-if="usedCount > 0" class="notice">
      本单已核销 {{ usedCount }}/{{ ticketCount }} 张；已核销票码不可重复出示。
    </view>
    <view v-for="(restriction,i) in (sortedTickets[0]?.restrictions || [])" :key="i" class="notice">
      <text>{{ restriction.kind === 'SALES_PAUSE' ? '暂停销售' : '临时闭园' }} {{ dateTime(restriction.start) }} 至 {{ dateTime(restriction.end) }}</text>
      <text>{{ restriction.reason }} · {{ restriction.notice }}</text>
    </view>

    <view class="row issued-row">
      <text class="issued-title">电子票</text>
      <text v-if="ticketCount && usable" class="pill" :class="usedCount ? 'warn' : 'gray'">
        已核销 {{ usedCount }}/{{ ticketCount }}
      </text>
      <text class="pill" :class="issuance.issuedTicketCount > 0 ? 'ok' : 'gray'">
        已出票 {{ issuance.issuedTicketCount }} 张
      </text>
    </view>

    <text v-if="!issuance.tickets.length" class="muted">暂无出票。支付成功后这里会出现每张票的二维码入口。</text>

    <view v-for="ticket in sortedTickets" :key="ticket.ordinal" class="ticket-item" @tap="selectTicket(ticket)">
      <view class="row">
        <text class="ticket-ordinal">第 {{ ticket.ordinal }} 张</text>
        <text class="pill" :class="statusClass(ticket.status)">{{ statusText(ticket.status) }}</text>
      </view>
      <text class="ticket-name">{{ ticket.attractionName }}</text>
      <text class="ticket-time">{{ dateTime(ticket.startsAt) }} 至 {{ dateTime(ticket.endsAt) }} · 北京时间</text>
      <text v-if="canShowQr(ticket)" class="ticket-link">查看二维码 ›</text>
      <text v-else class="ticket-link disabled">{{ linkText(ticket) }}</text>
    </view>
  </view>
</template>

<script>
import { beijingDateTime, beijingDateTimeFull, money } from '../services/booking.js'
import { ticketStatusText } from '../services/contracts.js'

export default {
  name: 'TicketList',
  props: {
    issuance: { type: Object, required: true },
    // 订单派生状态：只有 USABLE 才允许进入二维码页；空值表示尚未确认，失败关闭。
    useState: { type: String, default: '' },
  },
  emits: ['select'],
  computed: {
    sortedTickets() {
      return [...(this.issuance.tickets || [])].sort((a, b) => a.ordinal - b.ordinal)
    },
    ticketCount() {
      return (this.issuance.tickets || []).length
    },
    usedCount() {
      return (this.issuance.tickets || []).filter((ticket) => ticket.status === 'USED').length
    },
    usable() {
      return this.useState === 'USABLE'
    },
    frozen() {
      return this.useState === 'REFUND_FROZEN'
    },
    refunded() {
      return this.useState === 'REFUNDED'
    },
  },
  methods: {
    dateTime: beijingDateTime,
    dateTimeFull: beijingDateTimeFull,
    money,
    statusText: ticketStatusText,
    statusClass(status) {
      if (!this.usable) return 'gray'
      if (status === 'UNUSED') return 'ok'
      if (status === 'USED') return 'gray'
      if (status === 'VOID') return 'gray'
      return 'warn'
    },
    // 逐票门禁：订单可用且该票仍未使用，才给二维码入口。
    canShowQr(ticket) {
      // 列表入口依据服务端快照，进入单票页面后重新校验时间与订单归属。
      return this.usable && ticket.status === 'UNUSED' && ticket.canDisplayCode === true
    },
    linkText(ticket) {
      if (ticket.redeemReason === 'TEMPORARY_CLOSURE') return '临时闭园，预计 ' + this.dateTime(ticket.closureEndsAt) + ' 后重查'
      if (ticket.redeemReason === 'SESSION_ENDED') return '场次已结束'
      if (ticket.status === 'USED') return '已核销，票码失效'
      if (ticket.status === 'VOID') return '已作废'
      if (this.frozen) return '退票中，暂停使用'
      if (this.refunded) return '已作废'
      return '暂不可出示'
    },
    selectTicket(ticket) {
      if (this.canShowQr(ticket)) {
        this.$emit('select', ticket)
        return
      }
      let title = '票码状态待确认'
      if (ticket.status === 'USED') title = '该票已核销，不可重复出示'
      else if (ticket.status === 'VOID') title = '该票已作废'
      else if (this.frozen) title = '退票办理中，票码已冻结'
      else if (this.refunded) title = '票码已作废'
      uni.showToast({ title, icon: 'none' })
    },
  },
}
</script>

<style scoped>
.pay-box {
  padding: 20rpx 22rpx;
  border-radius: 14rpx;
  background: #f6f8fc;
}

.kv {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 20rpx;
  padding: 8rpx 0;
}

.kv-key {
  flex: 0 0 auto;
  font-size: 24rpx;
  color: #8a919c;
}

.kv-val {
  flex: 1;
  text-align: right;
  font-size: 24rpx;
  word-break: break-all;
}

.price {
  color: #184991;
  font-weight: 650;
}

.issued-row {
  margin-top: 24rpx;
}

.issued-title {
  font-size: 30rpx;
  font-weight: 650;
}

.ticket-item {
  margin-top: 18rpx;
  padding: 22rpx;
  border: 2rpx solid #e3e9f2;
  border-radius: 16rpx;
  background: #ffffff;
}

.ticket-ordinal {
  font-size: 28rpx;
  font-weight: 600;
}

.ticket-name {
  display: block;
  margin-top: 12rpx;
  font-size: 30rpx;
  font-weight: 600;
}

.ticket-time {
  display: block;
  margin-top: 6rpx;
  font-size: 24rpx;
  color: #526075;
}

.ticket-code {
  display: block;
  margin-top: 10rpx;
  color: #3c4a61;
}

.ticket-link {
  display: block;
  margin-top: 12rpx;
  font-size: 24rpx;
  color: #1f5fd8;
  text-align: right;
}

.ticket-link.disabled {
  color: #8a919c;
}

.notice {
  padding: 18rpx 22rpx;
  border-radius: 14rpx;
  background: #fff7e8;
}

.notice.warn {
  background: #fff1f0;
  color: #b3261e;
}
</style>
