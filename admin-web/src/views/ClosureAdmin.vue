<script setup>
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import AdminAccount from '../components/AdminAccount.vue'
import { adminSession } from '../services/admin-session.js'
import { closureRequest, fetchAttractions } from '../api/admin-api.js'
import { newRequestId } from '../utils/admin-validate.js'
import { formatDateTime } from '../utils/admin-format.js'

const emit = defineEmits(['open-order'])
const sites=ref([]), rows=ref([]), result=ref(null), selected=ref(null), followups=ref([]), cursor=ref(null)
const busy=ref(false), error=ref(''), feedback=ref(''), pending=ref(null), filter=ref('ALL')
const form=reactive({attractionCode:'',kind:'TEMPORARY_CLOSURE',startsAt:'',endsAt:'',reason:'',notice:''})
const releaseReason=ref(''), editing=ref(null), handling=reactive({assignee:'',opinion:'',state:'IN_PROGRESS'})
const kindLabel={TEMPORARY_CLOSURE:'临时闭园',SALES_PAUSE:'暂停销售'}
const stateLabel={ACTIVE:'生效中',SCHEDULED:'已发布 · 待开始',ENDED:'自然结束',REOPENED:'已解除',
  QUEUED:'待生成',PENDING:'待处理',IN_PROGRESS:'处理中',DONE:'已完成',NO_ACTION:'无需处理',ALL:'全部'}
const actionLabel={WAIT_PAYMENT:'待付，可取消或等待恢复',REFUND_AVAILABLE:'符合原单退票条件',ASSISTANCE:'未用票需人工协助',
  REFUND_PROCESSING:'现有退款流程办理中',NO_ACTION:'当前无需处理'}
const orderLabels={PENDING_PAYMENT:'待支付',PAID:'已支付',REFUND_REVIEWING:'退票审核中',REFUNDING:'退款中',REFUNDED:'已退款',CLOSED:'已关闭'}
const counts=[['pendingPayment','待支付'],['paidUnused','已付全未用'],['partiallyUsed','部分已用'],['refundProcessing','退款办理中'],['historical','历史订单']]
let disposed=false, serial=0
onUnmounted(()=>{disposed=true;serial++})
const dateTime=value=>value?formatDateTime(value):'—'
const active=computed(()=>selected.value&&['ACTIVE','SCHEDULED'].includes(selected.value.state))
const token=()=>adminSession.token
const storageKey=()=>`closure-request:${adminSession.username}`
const current=(run,session)=>!disposed&&run===serial&&session===token()
function remember(value) {
  pending.value=value
  try { if(value) sessionStorage.setItem(storageKey(),JSON.stringify(value));else sessionStorage.removeItem(storageKey()) } catch { /* 当前页面仍可重试 */ }
}
function resetPrivate() {
  serial++;rows.value=[];result.value=null;selected.value=null;followups.value=[];cursor.value=null
  editing.value=null;pending.value=null;error.value='';feedback.value='';busy.value=false
}
async function run(action) {
  if(busy.value||!token()) return
  const session=token(), id=++serial
  busy.value=true;error.value='';feedback.value=''
  try { await action(session,id) }
  catch(e) { if(current(id,session)) error.value=e.detail||e.message }
  finally { if(current(id,session)) busy.value=false }
}
async function refreshList(session,id) {
  if(!form.attractionCode) return
  const list=await closureRequest(session,'',{query:{attractionCode:form.attractionCode}})
  if(!current(id,session)) return
  if(!Array.isArray(list)) throw Error('公告列表格式异常')
  rows.value=list
  selected.value=list.find(row=>row.id===selected.value?.id)||null
}
async function refreshOrders(session,id,append=false) {
  const announcement=selected.value?.id
  if(!announcement) return
  const response=await closureRequest(session,`/${announcement}/orders`,{query:{state:filter.value,cursor:append?cursor.value:null,limit:20}})
  if(!current(id,session)||selected.value?.id!==announcement) return
  if(!Array.isArray(response.items)) throw Error('受影响订单列表格式异常')
  followups.value=append?[...followups.value,...response.items]:response.items
  cursor.value=response.nextCursor
}
function load() { run(async(session,id)=>{await refreshList(session,id);await refreshOrders(session,id)}) }
watch(()=>form.attractionCode,()=>{if(busy.value)return;result.value=null;selected.value=null;followups.value=[];cursor.value=null;editing.value=null;load()})
watch(()=>[form.kind,form.startsAt,form.endsAt,form.reason,form.notice],()=>{result.value=null})
watch(()=>adminSession.token,()=>{
  resetPrivate()
  if(token()) {
    try { pending.value=JSON.parse(sessionStorage.getItem(storageKey())) } catch { pending.value=null }
    load()
  }
},{immediate:true})
onMounted(async()=>{
  try {
    const list=await fetchAttractions()
    if(disposed)return
    sites.value=list
    if(!form.attractionCode)form.attractionCode=list[0]?.code||''
  } catch(e) { if(!disposed)error.value=e.message }
})
function input() {
  const timestamp=value=>value.length===16?value+':00+08:00':value+'+08:00'
  if(!form.attractionCode||!form.startsAt||!form.endsAt||!form.reason.trim()||!form.notice.trim())throw Error('请填写景点、限制起止、原因和公告')
  return {...form,startsAt:timestamp(form.startsAt),endsAt:timestamp(form.endsAt),reason:form.reason.trim(),notice:form.notice.trim()}
}
function preview() {
  run(async(session,id)=>{
    result.value=null
    const value=await closureRequest(session,'/preview',{method:'POST',body:input()})
    if(current(id,session))result.value=value
  })
}
function submit(command) {
  run(async(session,id)=>{
    remember(command)
    try {
      const response=await closureRequest(session,command.path,{method:command.method,body:command.body})
      if(!current(id,session))return
      remember(null);result.value=null;editing.value=null;releaseReason.value=''
      if(response.announcement) {
        selected.value=response.announcement
        if(form.attractionCode!==response.announcement.attractionCode) form.attractionCode=response.announcement.attractionCode
      }
      await refreshList(session,id);await refreshOrders(session,id)
      if(current(id,session))feedback.value=response.replayed?'已核对原操作结果':'操作已保存'
    } catch(problem) {
      if(!current(id,session))return
      if(problem.status>=400&&problem.status<500) {
        remember(null)
        if(problem.code==='CLOSURE_PREVIEW_CHANGED'&&problem.latestPreview) {
          result.value=problem.latestPreview
          error.value='影响范围已变化。请核对下方最新预览后重新确认发布。'
          return
        }
        if(['CLOSURE_VERSION_CHANGED','HANDLING_VERSION_CHANGED','HANDLING_NO_ACTION'].includes(problem.code)) {
          await refreshList(session,id);await refreshOrders(session,id)
          editing.value=null
        }
      }
      throw problem
    }
  })
}
function publish() {
  if(!result.value||pending.value)return
  const {input,version,digest}=result.value
  submit({path:'',method:'POST',body:{input,version,digest,requestId:newRequestId('closure')}})
}
function select(row) {
  if(busy.value)return
  selected.value=row;followups.value=[];cursor.value=null;editing.value=null;releaseReason.value='';filter.value='ALL'
  run(refreshOrders)
}
function reopen() {
  if(!active.value||!releaseReason.value.trim()||pending.value)return
  submit({path:`/${selected.value.id}/reopen`,method:'POST',body:{version:selected.value.controlVersion,
    reason:releaseReason.value.trim(),requestId:newRequestId('reopen')}})
}
function edit(row) {
  editing.value=row;handling.assignee=row.assignee||adminSession.username;handling.opinion=row.opinion||''
  handling.state=row.state==='DONE'?'DONE':'IN_PROGRESS'
}
function saveHandling(retry=false) {
  if(!editing.value||pending.value)return
  const row=editing.value
  submit({path:`/${selected.value.id}/orders/${encodeURIComponent(row.orderNo)}/handling`,method:'PUT',body:{
    version:row.version,state:retry?'RETRY':handling.state,assignee:handling.assignee.trim(),opinion:handling.opinion.trim(),
    requestId:newRequestId('handling')}})
}
</script>

<template>
  <header class="page-header"><div><h1>闭园与跟进</h1><p>预览受影响场次与订单，发布或提前解除限制，处理游客协助事项。</p></div><span class="zone">北京时间 <small>UTC+8</small></span></header>
  <AdminAccount hint="登录后维护运营限制及受影响订单。" />
  <template v-if="adminSession.token">
    <p v-if="error" class="notice error" role="alert">{{ error }}</p>
    <p v-if="feedback" class="notice" role="status">{{ feedback }}</p>
    <section v-if="pending" class="closure-panel notice error">
      <strong>上一次操作结果待确认</strong><p>请求号 {{ pending.body.requestId }}。原请求重试会回查已提交结果。</p>
      <button :disabled="busy" @click="submit(pending)">按原请求重试</button>
    </section>
    <section class="closure-panel">
      <h2>发布运营限制</h2>
      <form class="closure-form" @submit.prevent="preview">
        <label class="field">景点<select v-model="form.attractionCode" :disabled="busy||!!pending"><option v-for="site in sites" :key="site.code" :value="site.code">{{site.name}} · {{site.code}}</option></select></label>
        <label class="field">限制类型<select v-model="form.kind" :disabled="busy||!!pending"><option v-for="(label,kind) in kindLabel" :key="kind" :value="kind">{{label}}</option></select></label>
        <label class="field">开始时间<input v-model="form.startsAt" type="datetime-local" required :disabled="busy||!!pending" /></label>
        <label class="field">结束时间<input v-model="form.endsAt" type="datetime-local" required :disabled="busy||!!pending" /></label>
        <label class="field wide">原因<input v-model="form.reason" maxlength="255" required :disabled="busy||!!pending" /></label>
        <label class="field wide">游客公告<textarea v-model="form.notice" rows="3" maxlength="1024" required :disabled="busy||!!pending" /></label>
        <p class="wide muted">暂停销售允许原待付订单付款和已购票正常入园。临时闭园立即限制相交场次的新购及付款，入园按实际闭园时段判断。</p>
        <button class="closure-button" :disabled="busy||!!pending">预览影响</button>
      </form>
      <div v-if="result" class="closure-preview">
        <h3>影响预览 · 版本 {{ result.version }}</h3>
        <div class="closure-counts"><div v-for="[key,label] in counts" :key="key"><small>{{label}}</small><b>{{result.counts[key]}}</b></div></div>
        <p>共 {{result.sessions.length}} 个场次、{{result.orderCount}} 笔历史及当前订单。</p>
        <div v-if="result.sessions.length" class="closure-table"><table><thead><tr><th>场次</th><th>入园时段</th><th>预留 / 已售 / 容量</th></tr></thead><tbody><tr v-for="s in result.sessions" :key="s.code"><td>{{s.code}}</td><td>{{dateTime(s.startsAt)}} – {{dateTime(s.endsAt)}}</td><td>{{s.reserved}} / {{s.sold}} / {{s.capacity}}</td></tr></tbody></table></div>
        <button :disabled="busy||!!pending" @click="publish">确认发布公告</button>
      </div>
    </section>
    <section class="closure-panel">
      <div class="closure-heading"><h2>景点公告记录</h2><button class="secondary" :disabled="busy" @click="load">刷新公告</button></div>
      <p v-if="!rows.length">暂无公告</p>
      <div v-else class="closure-table"><table><thead><tr><th>编号</th><th>类型和状态</th><th>限制时段与原因</th><th>订单</th><th>操作</th></tr></thead><tbody>
        <tr v-for="row in rows" :key="row.id" :class="{chosen:selected?.id===row.id}"><td>{{row.id}}</td><td>{{kindLabel[row.kind]}}<br>{{stateLabel[row.state]}}</td><td>{{dateTime(row.startsAt)}} – {{dateTime(row.endsAt)}}<br>{{row.reason}}</td><td>{{row.orderCount}}</td><td><button class="secondary" :disabled="busy" @click="select(row)">查看跟进</button></td></tr>
      </tbody></table></div>
    </section>
    <section v-if="selected" class="closure-panel">
      <div class="closure-heading"><h2>公告 {{selected.id}} · {{kindLabel[selected.kind]}}</h2><span class="badge">{{stateLabel[selected.state]}}</span></div>
      <p>{{selected.notice}}</p><p>发布 {{dateTime(selected.publishedAt)}}<span v-if="selected.reopenedAt"> · 解除 {{dateTime(selected.reopenedAt)}}</span></p>
      <form v-if="active" class="closure-form" @submit.prevent="reopen"><label class="field wide">提前解除原因<input v-model="releaseReason" required maxlength="255" :disabled="busy||!!pending" /></label><button class="secondary" :disabled="busy||!!pending">确认提前解除</button></form>
      <div class="closure-heading"><h3>逐单跟进</h3><label>处理状态 <select v-model="filter" :disabled="busy" @change="run(refreshOrders)"><option v-for="key in ['ALL','QUEUED','PENDING','IN_PROGRESS','DONE','NO_ACTION']" :key="key" :value="key">{{stateLabel[key]}}</option></select></label></div>
      <p v-if="!followups.length">暂无该状态订单</p>
      <div v-else class="closure-table"><table><thead><tr><th>订单及场次</th><th>发布时快照</th><th>当前状态及建议</th><th>跟进进度</th><th>操作</th></tr></thead><tbody>
        <tr v-for="row in followups" :key="row.id"><td><button class="secondary" @click="emit('open-order',row.orderNo)">{{row.orderNo}}</button><br>{{row.sessionCode}}</td><td>{{orderLabels[row.publishedStatus]||row.publishedStatus}}<br>已用 {{row.publishedUsed}} / {{row.publishedQuantity}}，未用 {{row.publishedUnused}}</td><td>{{orderLabels[row.currentStatus]||row.currentStatus}}<br>已用 {{row.currentUsed}}，未用 {{row.currentUnused}}<br>{{actionLabel[row.action]}}</td><td>{{stateLabel[row.state]}}<br>{{row.assignee||'未分配'}}<br>{{row.opinion}}<span v-if="row.lastError">重试次数 {{row.attempts}}</span></td><td><button class="secondary" :disabled="busy||!!pending" @click="edit(row)">填写跟进</button></td></tr>
      </tbody></table></div>
      <button v-if="cursor" class="secondary" :disabled="busy" @click="run((session,id)=>refreshOrders(session,id,true))">加载更多</button>
      <form v-if="editing" class="closure-form closure-preview" @submit.prevent="saveHandling()">
        <h3 class="wide">跟进 {{editing.orderNo}}</h3>
        <label class="field">负责人<input v-model="handling.assignee" maxlength="80" required /></label>
        <label class="field">处理进度<select v-model="handling.state"><option value="PENDING">待处理</option><option value="IN_PROGRESS">处理中</option><option value="DONE">已完成</option></select></label>
        <label class="field wide">处理意见<textarea v-model="handling.opinion" maxlength="255" :required="handling.state==='DONE'" rows="3" /></label>
        <button :disabled="busy||!!pending">保存跟进</button><button v-if="editing.state!=='DONE'" type="button" class="secondary" :disabled="busy||!!pending" @click="saveHandling(true)">重试未完成项</button>
        <button type="button" class="secondary" @click="editing=null">收起</button>
      </form>
    </section>
  </template>
</template>

<style scoped>
.closure-panel{margin-top:20px;padding:clamp(16px,3vw,26px);background:#fff;border:1px solid #dce6df;border-radius:14px;display:grid;gap:15px;min-width:0}
.closure-panel h2{font-size:21px}.closure-panel h3{font-size:17px}.closure-heading{display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap}
.closure-form{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}.closure-form .wide{grid-column:1/-1}.closure-form .field{min-width:0}.closure-form button,.closure-panel>button{justify-self:start}
.closure-preview{border-top:1px solid #dce6df;padding-top:16px;display:grid;gap:14px}.closure-counts{display:grid;grid-template-columns:repeat(auto-fit,minmax(110px,1fr));gap:10px}.closure-counts>div{padding:12px;background:#f1f6f2;border-radius:9px;display:grid;gap:5px}.closure-counts b{font-size:24px;color:#24553d}
.closure-table{overflow-x:auto;max-width:100%;font-size:14px}.closure-table table{width:100%;border-collapse:collapse;min-width:640px}.closure-table th,.closure-table td{text-align:left;padding:10px;border-bottom:1px solid #e3eae4;overflow-wrap:anywhere}.closure-table th{background:#f2f6f3}.closure-table tr.chosen{background:#edf6ef}.closure-table button{white-space:normal}.closure-panel textarea{width:100%;resize:vertical}
@media(max-width:620px){.closure-form{grid-template-columns:1fr}.closure-counts{grid-template-columns:repeat(2,minmax(0,1fr))}}
</style>
