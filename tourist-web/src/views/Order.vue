<script setup>
import { ref,computed,onScopeDispose,watch } from 'vue'
import { useApi,now,serverNow,when,time,money,copy,accountKey,save,stored,notify,requestId,go,states } from '../client.js'
import { validOrder } from '../../../shared/booking.mjs'
import { validIssuance,validRefundProgress,refundStatusText } from '../../../shared/contracts.mjs'
import { parseInstant } from '../../../shared/time.mjs'
import TicketPass from '../TicketPass.vue'
import NearbyPanel from '../NearbyPanel.vue'
const props=defineProps({route:Object})
const no=props.route.id
const base='/orders/'+no
const key=accountKey(no)
const api=useApi()
const order=ref(null), issue=ref(null), refund=ref(null), until=ref(0)
const localUntil=ref(0)
const nearbySession=ref('')
const busy=ref(false), loading=ref(false), error=ref(''), tip=ref(''), reason=ref('')
const pending=ref(stored(key))
const unpaid=computed(()=>order.value?.status==='PENDING_PAYMENT')
const ordinal=ref(0)
const paid=computed(()=>order.value?.status==='PAID' && order.value.useState==='USABLE')
const used=computed(()=>issue.value?.tickets.filter(t=>t.status==='USED').length||0)
const left=computed(()=>Math.max(0,Math.ceil((Date.parse(order.value?.payDeadlineAt)-now.value)/1000)))
const pad=n=>String(n).padStart(2,'0')
const eligible=computed(()=>paid.value && order.value.refundPolicy?.code==='FULL_REFUND_BEFORE_START' &&
  now.value<Date.parse(order.value.startsAt) && !used.value)
let serial=0
let retryAt=0
let errorRetryAt=0
onScopeDispose(()=>++serial)
function clearAttempt(){pending.value=null;save(key,null)}
async function load(){
  const run=++serial
  const startedAt=now.value
  const startedLocal=performance.now()
  order.value=null
  issue.value=null
  refund.value=null
  loading.value=true
  error.value=''
  try{
    const data=await api(base)
    if(run!==serial)return
    if(!validOrder(data) || data.orderNo!==no || !states[data.status])throw new Error('订单数据异常')
    const hasTickets=!['PENDING_PAYMENT','CLOSED'].includes(data.status)
    if(hasTickets){
      const [issued,progress]=await Promise.all([api(base+'/issuance'),api(base+'/refund')])
      if(run!==serial)return
      if(!validIssuance(issued,no) || !validRefundProgress(progress,no) || progress.orderStatus!==data.status ||
        !issued.payment || issued.tickets.length!==data.quantity || issued.payment.amountFen!==data.totalPriceFen)
        throw new Error('订单状态正在变化，请刷新确认')
      issue.value=issued
      refund.value=progress
    }
    order.value=data
    nearbySession.value=data.status==='PAID' && issue.value?.payment ? data.sessionCode : ''
    const boundaries=[data.nextBoundaryAt,...(issue.value?.tickets||[]).flatMap(t=>[t.nextBoundaryAt,t.startsAt,t.endsAt])]
    until.value=Math.min(startedAt+30000,...boundaries.map(parseInstant).filter(t=>t>startedAt))
    const receivedLocal=performance.now()
    const upperServerTime=serverNow()+1000+(receivedLocal-startedLocal)
    localUntil.value=Math.min(startedLocal+30000,receivedLocal+until.value-upperServerTime)
    if (pending.value?.path==='refund-applications'){
      const id=pending.value.body.requestId
      try{
        const result=await api('/refund-applications/by-request/'+id)
        if(run===serial && result.orderNo===no)clearAttempt()
      }catch(e){if(e.status!==404)tip.value='退票提交结果待核对'}
    } else if(!unpaid.value)clearAttempt()
    retryAt=now.value+4000
  }catch(e){
    if(run===serial) {
      error.value=e.message
      nearbySession.value=''
      errorRetryAt=performance.now()+10000
    }
  }
  finally{if(run===serial)loading.value=false}
}
function selectTicket(value) {
  if (busy.value || loading.value || !issue.value?.tickets.some(t=>t.ordinal===value)) return
  ordinal.value=value
  load()
}
watch(now,t=>{
  if(busy.value || loading.value)return
  if(!order.value){
    if(props.route.name==='ticket' && error.value && performance.now()>=errorRetryAt)load()
    return
  }
  if((unpaid.value && !left.value && t>=retryAt) || (t>=until.value && unpaid.value) ||
    (props.route.name==='ticket' && (t>=until.value || performance.now()>=localUntil.value)))load()
})
async function act(path,fields={}){
  if(busy.value || loading.value || (pending.value && pending.value.path!==path))return
  if(path==='mock-payment' && (!left.value || !order.value.canPay))return
  const attempt=pending.value || {path,body:{requestId:requestId(),...fields}}
  busy.value=true
  tip.value=''
  try{
    save(key,attempt)
    pending.value=attempt
    await api(base+'/'+path,attempt.body)
    clearAttempt()
    reason.value=''
    notify('update')
    if(path==='mock-payment' && props.route.name!=='ticket'){go('/ticket/'+no,true);return}
    tip.value=path==='cancel'?'订单已取消':path==='mock-payment'?'模拟支付成功':'已提交退票申请'
  }catch(e){
    if(e.status && e.status<500 && e.status!==401){clearAttempt();tip.value=e.message}
    else tip.value='结果待确认，已尝试重新查询原单，请核对最新状态。'
  }finally{
    busy.value=false
  }
  await load()
}
load()
</script>
<template>
  <div class="crumb"><a href="#/orders">我的订单</a> / {{unpaid?'收银台':route.name==='ticket'?'电子票':'订单详情'}}</div>
  <div v-if="error" class="empty" role="alert">{{error}} <button @click="load">刷新订单</button></div>
  <div v-else-if="!order" class="empty">正在核对订单…</div>
  <div v-else class="columns">
    <section class="stack">
      <div class="card stack">
        <div class="line"><h1>{{unpaid?'收银台':states[order.status]}}</h1><button :disabled="busy" @click="load">刷新订单</button></div>
        <h2>{{order.attractionName}}</h2>
        <p>{{when(order.startsAt)}} – {{time(order.endsAt)}} · 北京时间</p>
        <p>{{order.ticketTypeName}}　{{money(order.unitPriceFen)}} × {{order.quantity}} 张</p>
        <p>{{order.refundRule}}</p>
        <div v-for="(restriction,i) in order.restrictions||[]" :key="i" class="notice">
          <b>{{restriction.kind==='SALES_PAUSE'?'暂停销售':'临时闭园'}} · {{when(restriction.start)}} 至 {{when(restriction.end)}}</b>
          <p>{{restriction.reason}} · {{restriction.notice}}</p>
          <p v-if="restriction.kind==='SALES_PAUSE'">原待付订单在原期限内可付款，原电子票按原时段使用。</p>
        </div>
        <div class="line total"><b>成交总额</b><strong class="price">{{money(order.totalPriceFen)}}</strong></div>
        <div class="line"><small>订单号 {{no}}</small><button @click="copy(no).then(s=>tip=s)">复制订单号</button></div>
        <small>下单时间 {{when(order.createdAt)}}</small>
        <p v-if="order.closedAt">{{order.closeReason==='PAYMENT_TIMEOUT'?'超时未支付自动关闭':'游客主动取消'}} · {{when(order.closedAt)}} · 票额已释放</p>
        <p v-if="tip" class="notice" role="status">{{tip}}</p>
        <div v-if="pending" class="notice stack">结果待确认，请核对订单后重试。
          <button :disabled="busy" @click="act(pending.path)">按原请求重试</button>
        </div>
      </div>
      <div v-if="issue" class="card stack">
        <h2>模拟支付记录</h2>
        <p>支付成功 · {{money(issue.payment.amountFen)}} · {{when(issue.payment.paidAt)}}</p>
        <small>支付流水 {{issue.payment.paymentNo}}</small>
        <strong>已核销 {{used}} / {{order.quantity}} 张</strong>
        <a class="button" v-if="route.name!=='ticket'" :href="'#/ticket/'+no">查看电子票</a>
      </div>
      <div class="card stack" v-if="refund">
        <h2>整单退票</h2>
        <div class="notice" v-if="refund.latest">
          {{refundStatusText(refund.latest.status)}} · {{when(refund.latest.appliedAt)}}
          <p class="refund-number">退票单号 {{refund.latest.refundNo}}</p>
          <p v-if="refund.latest.review?.reason">审核说明　{{refund.latest.review.reason}}</p>
          <p v-if="refund.latest.processing?.lastErrorCode">退款失败　{{refund.latest.processing.lastErrorCode}}</p>
          <p v-if="refund.latest.refund">已退 {{money(refund.latest.refund.amountFen)}} · {{when(refund.latest.refund.refundedAt)}}</p>
        </div>
        <div v-for="item in refund.history" :key="item.refundNo">
          第 {{item.attemptNo}} 次 · {{refundStatusText(item.status)}} · {{item.applyReason}}
          <p v-if="item.refundNo !== refund.latest?.refundNo" class="refund-number">退票单号 {{item.refundNo}}</p>
        </div>
        <form class="stack" v-if="eligible" @submit.prevent="act('refund-applications',{reason})">
          <label>退票原因<textarea maxlength="255" v-model.trim="reason" placeholder="请填写整单退票原因" required></textarea></label>
          <p>申请将冻结本单全部 {{order.quantity}} 张票，审核并退款成功后作废。</p>
          <button class="outline" :disabled="busy || !reason || !!pending">申请整单退票</button>
        </form>
        <p v-else>{{paid?'已开场、已核销或退票政策不允许，暂不可退。':order.status==='REFUNDED'?'本单电子票已作废。':'办理期间全部电子票已冻结。'}}</p>
      </div>
    </section>
    <aside class="card stack" v-if="unpaid">
      <h2>模拟支付</h2><p>仅作演示，不产生真实扣款</p>
      <strong class="price">剩余 {{pad(Math.floor(left/60))}}:{{pad(left%60)}}</strong>
      <p>支付截止 {{when(order.payDeadlineAt)}}</p>
      <p v-if="!left">已超时，等待系统确认关单。</p>
      <p v-else-if="!order.canPay">临时闭园或当前订单暂不可支付，请刷新核对。</p>
      <button class="primary" :disabled="!order.canPay || !left || busy || !!pending" @click="act('mock-payment',{amountFen:order.totalPriceFen})">模拟支付 {{money(order.totalPriceFen)}}</button>
      <button :disabled="busy || !!pending || !left" @click="act('cancel')">取消订单</button>
    </aside>
    <TicketPass v-else-if="issue && route.name==='ticket'" :tickets="issue.tickets" :usable="paid && !busy && !pending"
      :ordinal="ordinal" :interaction-disabled="busy || loading" @select="selectTicket"
      :valid-until="until" :local-until="localUntil" :frozen="order.useState==='REFUND_FROZEN'" @refresh="load"/>
    <aside v-else class="card stack"><h2>继续行程</h2><a href="#/orders">返回我的订单</a><a href="#/">重新选票</a></aside>
  </div>
  <NearbyPanel v-if="nearbySession" :session-code="nearbySession" />
</template>
<style scoped>
.refund-number { overflow-wrap: anywhere; font-variant-numeric: tabular-nums }
</style>
