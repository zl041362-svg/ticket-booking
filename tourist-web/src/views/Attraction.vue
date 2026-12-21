<script setup>
import { ref,computed,reactive,onScopeDispose,watch } from 'vue'
import { go,viewer,stored,save,accountKey,useApi,requestId,notify,now,time,when,money } from '../client.js'
import { validAttractionDetail } from '../../../shared/contracts.mjs'
import { matchesRequest } from '../../../shared/booking.mjs'
import { beijingToday,calendarDays,validDate,monthStep } from '../../../shared/availability.mjs'
import Photo from '../Photo.vue'
import NearbyPanel from '../NearbyPanel.vue'
const props=defineProps({route:Object})
const confirm=props.route.name==='confirm'
const initial=stored('selection')
const code=confirm?initial?.code:props.route.id
const date=confirm?initial?.date:props.route.query.date
const form=reactive({code,date:validDate(date)?date:beijingToday(),ticket:'',slot:'',qty:1})
if (initial?.code===code && initial.date===form.date) Object.assign(form,initial)
watch(form,()=>save('selection',form),{flush:'post'})
const site=ref(null), days=ref([]), today=ref(beijingToday()), slide=ref(0)
const error=ref(''), notice=ref(''), busy=ref(false), sending=ref(false)
const month=ref(form.date.slice(0,7))
const offset=computed(()=>(new Date(month.value+'-01T00:00:00Z').getUTCDay()+6)%7)
const day=computed(()=>days.value.find(d=>d.date===form.date))
const slot=computed(()=>day.value?.sessions.find(s=>s.sessionCode===form.slot))
const ticket=computed(()=>slot.value?.ticketTypes.find(t=>t.code===form.ticket))
const total=computed(()=>ticket.value?.unitPriceFen*form.qty)
const validQty=computed(()=>Number.isInteger(form.qty) && form.qty>0 && Number.isSafeInteger(total.value))
const enough=computed(()=>validQty.value && slot.value?.open && form.qty<=slot.value.available && form.date>=today.value)
const alternatives=computed(()=>day.value?.sessions.filter(s=>s.open && s.available>=form.qty &&
  s.sessionCode!==form.slot && s.ticketTypes.some(t=>t.code===form.ticket)) || [])
const picture=computed(()=>site.value?.images?.[slide.value])
const api=useApi()
const key=viewer.value?accountKey('booking'):''
const pending=ref(key && stored(key))
let serial=0
onScopeDispose(()=>++serial)
function select(s, preserve=false) {
  form.slot=s?.sessionCode || ''
  if (!preserve || !s?.ticketTypes.some(t=>t.code===form.ticket)) form.ticket=s?.ticketTypes[0]?.code || ''
}
function choose(d) {
  form.date=d.date
  notice.value=''
  select(d.sessions.find(s=>s.open),true)
}
async function load(target=month.value) {
  const run=++serial
  const old=ticket.value
  busy.value=true
  error.value=''
  month.value=target
  try {
    const [detail,calendar]=await Promise.all([
      api('/attractions/'+code,null,false),
      api('/attractions/'+code+'/calendar?month='+target,null,false)
    ])
    if(run!==serial)return
    if(!validAttractionDetail(detail,code))throw new Error('景点资料异常')
    today.value=calendar.today
    site.value=detail
    if(slide.value>=detail.images.length)slide.value=0
    days.value=calendarDays(calendar,target)
    if(!day.value || form.date<today.value) {
      if(confirm){notice.value='原日期已过，请重新选票';return}
      const next=days.value.find(d=>d.date>=today.value)
      if(next)choose(next)
    } else if(!slot.value && !confirm) select(day.value.sessions.find(s=>s.open),true)
    if(old && ticket.value && (old.unitPriceFen!==ticket.value.unitPriceFen || old.refundPolicyCode!==ticket.value.refundPolicyCode)) {
      notice.value='票价或退票政策有变化，请核对最新条件后重新确认'
    }
  } catch(e) {if(run===serial)error.value=e.message}
  finally {if(run===serial)busy.value=false}
}
function nearest() {form.date=day.value.nextAvailableDate;form.slot='';load(form.date.slice(0,7))}
function next() {
  save('selection',form)
  go(viewer.value?'/confirm':'/login?to=confirm')
}
const back=computed(()=>'/attraction/'+code+'?date='+form.date)
const boundaries=computed(()=>(day.value?.sessions||[]).flatMap(s=>[
  ...(s.open?[s.salesCutoffAt]:[]),...(s.restrictions||[]).flatMap(r=>[r.start,r.end])
]).map(Date.parse).filter(Number.isFinite))
watch(now,(value,prev)=>{if(boundaries.value.some(boundary=>prev<boundary&&value>=boundary)&&!busy.value&&!sending.value)load()})
function finish(order,body){
  if(!matchesRequest(order,body))throw new Error('返回订单与请求不一致，请回查')
  save(key,null)
  pending.value=null
  notify('update')
  go('/order/'+order.orderNo,true)
}
async function submit(mode='create'){
  if(sending.value || busy.value || (mode==='create' && (!enough.value || pending.value)))return
  const body=pending.value || {requestId:requestId(),sessionCode:form.slot,ticketTypeCode:form.ticket,quantity:form.qty,
    expectedUnitPriceFen:ticket.value.unitPriceFen,expectedPolicyCode:ticket.value.refundPolicyCode}
  sending.value=true
  notice.value=''
  try{
    save(key,body)
    pending.value=body
    const order=mode==='lookup'?await api('/orders/by-request/'+body.requestId):await api('/orders',body)
    finish(order,body)
  }catch(e){
    if(mode==='lookup') notice.value=e.status===404?'暂未查到订单，可使用原请求重试':e.message
    else if(!e.status || e.status>=500) notice.value='结果待确认，请先查询原订单'
    else if(e.status!==401){
      pending.value=null
      save(key,null)
      notice.value=e.message+'，请重新核对。'
      await load()
    }
  }finally{sending.value=false}
}
if(!code || !/^[A-Z0-9-]{1,32}$/.test(code))go('/',true)
else load()
</script>
<template>
  <div class="crumb"><a href="#/">景点门票</a> / <a v-if="confirm" :href="'#'+back">重新选票 / </a>{{confirm?'确认订单':site?.name}}</div>
  <p v-if="error" role="alert">{{error}} <button @click="load()">重试</button></p>
  <p v-else-if="!site" class="empty">正在查询场次…</p>
  <div v-else class="columns">
    <section class="stack">
      <div v-if="!confirm" class="album">
        <Photo :src="picture?.url" :alt="picture?.alt || site.name"/>
        <div class="pager" v-if="site.images.length>1">
          <button aria-label="上一张" @click="slide=(slide+site.images.length-1)%site.images.length">‹</button>
          {{slide+1}} / {{site.images.length}}
          <button aria-label="下一张" @click="slide=(slide+1)%site.images.length">›</button>
        </div>
      </div>
      <div class="card stack">
        <h1>{{confirm?'确认订单':site.name}}</h1>
        <h2 v-if="confirm">{{site.name}}</h2>
        <p v-if="site.description">{{site.description}}</p>
        <p>开放时间 · {{site.openingHours || '以当日场次为准'}}</p>
        <p v-if="site.notice" class="notice">公告与入园须知 · {{site.notice}}</p>
        <div v-for="(restriction,i) in site.restrictions||[]" :key="i" class="notice">
          <b>{{restriction.kind==='SALES_PAUSE'?'暂停销售':'临时闭园'}} · {{when(restriction.start)}} 至 {{when(restriction.end)}}</b>
          <p>{{restriction.reason}} · {{restriction.notice}}</p>
        </div>
        <p v-if="site.refundRule">退票说明 · {{site.refundRule}}</p>
        <template v-if="confirm && slot">
          <strong>{{form.date}}　{{time(slot.startsAt)}} – {{time(slot.endsAt)}}</strong>
          <p>停售时间 {{when(slot.salesCutoffAt)}} · 北京时间</p>
          <a :href="'#'+back">返回修改日期或场次</a>
        </template>
      </div>
      <div class="card stack" v-if="!confirm">
        <div class="line"><h2>游玩日期</h2><div class="inline">
          <button :disabled="month<=today.slice(0,7)" @click="load(monthStep(month,-1))">上月</button>
          <b>{{month}}</b><button @click="load(monthStep(month,1))">下月</button></div></div>
        <div class="calendar" v-if="!busy">
          <small v-for="s in '一二三四五六日'" :key="s">{{s}}</small>
          <i v-for="n in offset" :key="n"></i>
          <button v-for="d in days" :key="d.date" :data-date="d.date" :disabled="d.date<today" :aria-pressed="form.date===d.date"
            :class="{open:d.open}" @click="choose(d)">
            <b>{{d.number}}</b><small>{{d.date<today?'已过':d.compact}}</small><small v-if="d.open && d.date>=today">余{{d.available}}</small>
          </button>
        </div>
        <p v-else>正在加载日历…</p>
        <p>日历显示当日起价和余票，按北京时间计算。</p>
      </div>
      <NearbyPanel v-if="!confirm" :code="code" />
    </section>
    <aside class="card stack">
      <h2>{{confirm?'核对票种与金额':'选择场次'}}</h2>
      <div class="notice" v-if="notice" role="alert">{{notice}}</div>
      <div v-if="pending" class="notice stack">
        <b>上一次下单结果待确认</b>{{pending.sessionCode}} · {{pending.ticketTypeCode}} × {{pending.quantity}}
        <button :disabled="sending" @click="submit('lookup')">查询原订单</button>
        <button :disabled="sending" @click="submit('retry')">按原请求重试</button>
      </div>
      <template v-if="day && !busy">
        <p>{{day.date}} · {{day.price}} <span v-if="day.open">· 当日余 {{day.available}} 张</span></p>
        <template v-if="!confirm">
          <button v-if="day.nextAvailableDate" class="outline" @click="nearest">查看最近可售日 {{day.nextAvailableDate}}</button>
          <p v-else-if="!day.open">未来 30 天暂无可售，请更换日期</p>
          <button v-for="s in day.sessions" :key="s.sessionCode" class="option" :aria-pressed="form.slot===s.sessionCode" :disabled="!s.open" @click="select(s,true)">
            <b>{{time(s.startsAt)}} – {{time(s.endsAt)}}</b>　{{s.price}} {{s.open?'· 余 '+s.available+' 张':''}}
            <small>停售 {{when(s.salesCutoffAt)}}</small>
            <small v-for="(restriction,i) in s.restrictions||[]" :key="i">{{restriction.kind==='SALES_PAUSE'?'暂停销售':'临时闭园'}} {{when(restriction.start)}} 至 {{when(restriction.end)}} · {{restriction.reason}}</small>
          </button>
        </template>
        <template v-if="slot">
          <h3>票种</h3>
          <button v-for="t in slot.ticketTypes" :key="t.code" class="option line" :disabled="sending" :aria-pressed="form.ticket===t.code" @click="form.ticket=t.code">
            <b>{{t.name}}</b><span>{{money(t.unitPriceFen)}}</span>
          </button>
          <template v-if="ticket">
            <p>{{ticket.refundRule}}</p>
            <div class="line"><b>购买数量</b><div class="stepper">
              <button aria-label="减少一张" :disabled="sending || form.qty<=1" @click="form.qty--">−</button>
              <input v-model.number="form.qty" type="number" min="1" :disabled="sending" aria-label="张数">
              <button aria-label="增加一张" :disabled="sending" @click="form.qty++">+</button>
            </div></div>
            <p v-if="!validQty" role="alert">请输入有效张数</p>
            <div v-else-if="!enough" class="notice">
              本场不可购买 {{form.qty}} 张，不能跨场合并。
              <button v-for="s in alternatives" :key="s.sessionCode" @click="select(s,true);save('selection',form)">
                换至 {{time(s.startsAt)}} · {{ticket.name}} {{money(s.ticketTypes.find(t=>t.code===form.ticket).unitPriceFen)}} · 余 {{s.available}} 张</button>
              <span v-if="!alternatives.length">请减少数量或更换日期。</span>
            </div>
            <div class="line total"><b>合计</b><strong class="price">{{validQty?money(total):'—'}}</strong></div>
            <button v-if="confirm" class="primary" :disabled="!enough || sending || !!pending" @click="submit()">{{sending?'正在提交…':'提交订单'}}</button>
            <button v-else class="primary" :disabled="!enough" @click="next">立即预订</button>
          </template>
        </template>
        <a v-if="confirm && !ticket" :href="'#'+back">原场次或票种已变化，请重新选择</a>
      </template>
      <button :disabled="busy || sending" @click="load()">刷新余票与票价</button>
    </aside>
  </div>
</template>
