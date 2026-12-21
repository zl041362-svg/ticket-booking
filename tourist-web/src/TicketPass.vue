<script setup>
import { computed, ref } from 'vue'
import { encodeQr } from '../../shared/qr.mjs'
import { ticketStatusText } from '../../shared/contracts.mjs'
import { parseInstant } from '../../shared/time.mjs'
import { now, serverNow, viewer, when, copy } from './client.js'
const props=defineProps({tickets:Array, usable:Boolean, validUntil:Number, localUntil:Number, frozen:Boolean, ordinal:Number, interactionDisabled:Boolean})
const emit=defineEmits(['refresh','select'])
const remembered=props.tickets.findIndex(t=>t.ordinal===props.ordinal)
const active=ref(remembered>=0?remembered:Math.max(0,props.tickets.findIndex(t=>t.status==='UNUSED' && t.canDisplayCode)))
const changing=ref(false)
const sessionToken=viewer.value?.token
const ticket=computed(()=>props.tickets[active.value])
const allowed=t=>!!t && props.usable && !changing.value && !!sessionToken && viewer.value?.token===sessionToken &&
  !document.hidden && navigator.onLine!==false && performance.now()<props.localUntil &&
  t.status==='UNUSED' && t.canDisplayCode===true && /^ET-[0-9A-F]{32}$/.test(t.ticketCode) &&
  Math.max(now.value,serverNow())<Math.min(props.validUntil,parseInstant(t.endsAt),
    parseInstant(t.nextBoundaryAt)||Infinity,parseInstant(viewer.value.expiresAt))
const reason=computed(()=>{
  const t=ticket.value
  if(t.status!=='UNUSED')return ticketStatusText(t.status)
  if(props.frozen)return '退票冻结'
  if(t.redeemReason==='TEMPORARY_CLOSURE')return '临时闭园'
  if(now.value>=parseInstant(t.endsAt))return '已过期'
  if(!allowed(t))return '请刷新核对入园状态'
  return t.canRedeem?'可入园':'未到入园时段'
})
const qr=computed(()=>{
  if(!allowed(ticket.value))return null
  const {size,modules}=encodeQr(ticket.value.ticketCode,{ecLevel:'M'})
  const cells=[]
  modules.forEach((row,y)=>row.forEach((on,x)=>{if(on)cells.push('M'+x+' '+y+'h1v1h-1Z')}))
  return {path:cells.join(''),box:'-4 -4 '+(size+8)+' '+(size+8)}
})
const tip=ref('')
function select(index){
  if(props.interactionDisabled || changing.value)return
  tip.value=''
  changing.value=true
  emit('select',props.tickets[index].ordinal)
}
function next(){
  const n=props.tickets.length
  for(let i=1;i<n;i++){
    const index=(active.value+i)%n
    if(allowed(props.tickets[index]))return select(index)
  }
  tip.value='没有其他可出示的票'
}
async function copyCode(){
  if(allowed(ticket.value))tip.value=await copy(ticket.value.ticketCode)
}
</script>
<template>
  <section class="card stack pass">
    <div class="line"><h2>电子票</h2><button @click="emit('refresh')">刷新票面</button></div>
    <div class="tabs"><button v-for="(t,i) in tickets" :key="t.ordinal" :aria-pressed="active===i" :disabled="interactionDisabled || changing" @click="select(i)">
      第 {{t.ordinal}} 张 · {{ticketStatusText(t.status)}}</button></div>
    <b>{{ticket.attractionName}} · 第 {{ticket.ordinal}} / {{tickets.length}} 张</b>
    <p>{{when(ticket.startsAt)}} 至 {{when(ticket.endsAt)}}</p>
    <strong class="pill">{{reason}}</strong>
    <div v-for="(restriction,i) in ticket.restrictions||[]" :key="i" class="notice">
      <b>{{restriction.kind==='SALES_PAUSE'?'暂停销售':'临时闭园'}} {{when(restriction.start)}} 至 {{when(restriction.end)}}</b>
      <p>{{restriction.reason}} · {{restriction.notice}}</p>
    </div>
    <p v-if="ticket.closureStartsAt && !ticket.restrictions?.length">临时闭园 {{when(ticket.closureStartsAt)}} 至 {{when(ticket.closureEndsAt)}}</p>
    <template v-if="qr">
      <svg class="qr" :viewBox="qr.box" shape-rendering="crispEdges" role="img" aria-label="入园二维码">
        <rect x="-4" y="-4" width="100%" height="100%" fill="white"/><path :d="qr.path"/>
      </svg>
      <code>{{ticket.ticketCode}}</code>
      <button class="outline" @click="copyCode">复制票码</button>
    </template>
    <button v-if="tickets.length>1 && usable" :disabled="interactionDisabled || changing" @click="next">下一张未用票 →</button>
    <p role="status">{{tip}}</p>
  </section>
</template>
