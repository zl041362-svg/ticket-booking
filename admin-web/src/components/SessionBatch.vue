<script setup>
import { reactive, ref, watch, onUnmounted } from 'vue'
import { adminSession } from '../services/admin-session.js'
import { newRequestId } from '../utils/admin-validate.js'
import { fetchSessionQuota, fetchTicketTypes, sessionBatch } from '../api/admin-api.js'

const props = defineProps({ attractions: Array })
const token = adminSession.token
const key = 'schedule:' + adminSession.username
const days = [1,2,3,4,5,6,7]
const ticket = () => ({ code:'ADULT', name:'普通票', unitPriceFen:8000, refundPolicyCode:'FULL_REFUND_BEFORE_START' })
const slot = () => ({ start:'09:00', end:'11:00', capacity:100, cutoffMinutes:30, tickets:[ticket()] })
const form = reactive({ attractionCode:'', from:'', to:'', weekdays:[...days], excludedDates:[], slots:[slot()] })
const code = ref(''), exclude = ref(''), id = ref(''), selected = ref([])
const result = ref(null), busy = ref(false), error = ref(''), saved = ref(null)
const progress = ref(null)
const labels = { EXISTING:'已有相同时段', OVERLAP:'与已有场次交叠', BATCH_DUPLICATE:'批内重复',
  BATCH_OVERLAP:'批内交叠', SALES_PAUSED:'暂停销售', TEMPORARY_CLOSURE:'临时闭园',
  SALES_CLOSED:'已过停售时间', INVALID_TIME:'时间无效', INVALID_CAPACITY:'票额无效',
  NO_TICKET_TYPE:'未配票种', INVALID_TICKET:'票种无效或编号重复', DESELECTED:'人工取消勾选',
  WRITE_FAILED:'写入失败，可按原请求重试', PENDING:'待处理', READY:'可创建', CREATED:'已创建' }
let disposed = false
onUnmounted(() => { disposed = true })
try { saved.value = JSON.parse(sessionStorage.getItem(key)) } catch { /* 可按批次号查询 */ }
id.value = saved.value?.batchId || ''
watch(() => props.attractions, list => { if (!form.attractionCode) form.attractionCode = list[0]?.code || '' }, { immediate:true })
watch(form, () => { result.value = null; error.value = '' }, { flush:'sync' })
const clone = value => JSON.parse(JSON.stringify(value))
function remember(value) {
  saved.value = value
  try { sessionStorage.setItem(key, JSON.stringify(value)) } catch { /* 仍可在当前页面恢复 */ }
}
async function run(action) {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try { await action() }
  catch (e) { error.value = e.detail || e.message }
  finally { busy.value = false }
}
function copySlot() {
  run(async () => {
    const [s,t] = await Promise.all([fetchSessionQuota(code.value),fetchTicketTypes(code.value)])
    if (s.attractionCode !== form.attractionCode) throw Error('请复制同一景点的场次')
    const clock = value => new Date(Date.parse(value)+28800000).toISOString().slice(11,16)
    form.slots = [{ start:clock(s.startsAt),end:clock(s.endsAt),capacity:s.quota.capacity,
      cutoffMinutes:(Date.parse(s.startsAt)-Date.parse(s.salesCutoffAt))/60000,
      tickets:t.ticketTypes.map(({code,name,unitPriceFen,refundPolicyCode})=>({code,name,unitPriceFen,refundPolicyCode})) }]
  })
}
function preview() {
  run(async () => {
    result.value = null
    const data = await sessionBatch(token,'/preview',form)
    result.value = data
    selected.value = [...data.selected]
  })
}
function display(data) {
  if (disposed || token !== adminSession.token) return
  Object.assign(form,clone(data.input))
  selected.value = [...data.selected]
  id.value = data.batchId
  result.value = data
  remember({batchId:data.batchId, command:{requestId:data.requestId,input:data.input,selected:data.selected,digest:data.digest}})
}
function submit(retry) {
  run(async () => {
    const command = retry ? saved.value.command : clone({ input:result.value.input, digest:result.value.digest,
      selected:selected.value, requestId:newRequestId('batch') })
    remember({command})
    result.value = null
    const active = { running:true }
    progress.value = null
    async function poll() {
      if (disposed || !active.running) return
      try {
        const data = await sessionBatch(token,'/by-request/'+command.requestId)
        if (active.running && !disposed) {
          progress.value = data
          id.value = data.batchId
        }
      } catch { /* 批次主记录可能尚未提交 */ }
      if (active.running && !disposed) setTimeout(poll,1000)
    }
    setTimeout(poll,500)
    try {
      display(await sessionBatch(token,'',command))
    } finally {
      active.running = false
      progress.value = null
    }
  })
}
function lookup() {
  run(async () => display(await sessionBatch(token,'/'+encodeURIComponent(id.value))))
}
function addExclude() {
  if (exclude.value && !form.excludedDates.includes(exclude.value)) form.excludedDates.push(exclude.value)
  exclude.value = ''
}
</script>

<template>
  <details class="panel batch">
    <summary>批量排期</summary>
    <p>按北京时间排期，每批最多 31 天、100 场。先预览再确认，仅新建场次。</p>
    <fieldset :disabled="busy">
      <div class="fields">
        <label>排期景点<select v-model="form.attractionCode"><option v-for="a in attractions" :key="a.code" :value="a.code">{{a.name}} · {{a.code}}</option></select></label>
        <label>开始日期<input v-model="form.from" type="date"></label>
        <label>结束日期<input v-model="form.to" type="date"></label>
      </div>
      <div class="line">
        <label v-for="n in days" :key="n"><input v-model="form.weekdays" type="checkbox" :value="n">周{{'一二三四五六日'[n-1]}}</label>
        <button @click="form.weekdays=days.slice(0,5)">工作日</button>
        <button @click="form.weekdays=[6,7]">周末</button>
        <button @click="form.weekdays=[...days]">每天</button>
      </div>
      <div class="line">
        <label>排除日期 <input v-model="exclude" type="date"></label>
        <button @click="addExclude">添加排除</button>
        <button v-for="d in form.excludedDates" :key="d" @click="form.excludedDates.splice(form.excludedDates.indexOf(d),1)">{{d}} ×</button>
      </div>
      <div class="line">
        <label>模板场次编号 <input v-model.trim="code" placeholder="同一景点的场次编号"></label>
        <button :disabled="!code" @click="copySlot">复制为模板</button>
        <small>替换下方时段，预留和已售从零开始</small>
      </div>
      <article v-for="(s,i) in form.slots" :key="i">
        <div class="line"><b>时段 {{i+1}}</b>
          <button @click="form.slots.push(clone(s))">复制时段</button>
          <button :disabled="form.slots.length===1" @click="form.slots.splice(i,1)">移除时段</button>
        </div>
        <div class="fields">
          <label>开始时间<input v-model="s.start" type="time"></label>
          <label>结束时间<input v-model="s.end" type="time"></label>
          <label>提前停售（分钟）<input v-model="s.cutoffMinutes" type="number" min="0"></label>
          <label>票额上限<input v-model="s.capacity" type="number" min="0"></label>
        </div>
        <div class="fields" v-for="(t,j) in s.tickets" :key="j">
          <label>票种编号<input v-model.trim="t.code" maxlength="32"></label>
          <label>票种名称<input v-model.trim="t.name" maxlength="80"></label>
          <label>单价（分）<input v-model="t.unitPriceFen" type="number" min="0"></label>
          <label>退票策略<select v-model="t.refundPolicyCode">
            <option value="FULL_REFUND_BEFORE_START">开场前未核销整单退</option>
            <option value="NO_REFUND">不可退</option>
          </select></label>
          <button @click="s.tickets.splice(j,1)">移除票种</button>
        </div>
        <button @click="s.tickets.push({...ticket(),code:'',name:''})">添加票种</button>
      </article>
      <div class="line">
        <button @click="form.slots.push(slot())">添加时段</button>
        <button class="main" @click="preview">预览排期</button>
      </div>
      <div class="line">
        <label>批次号 <input v-model.trim="id" placeholder="输入批次号"></label>
        <button :disabled="!id" @click="lookup">查询批次</button>
        <button v-if="saved" @click="submit(true)">按原请求恢复</button>
        <small v-if="saved">最近请求 {{saved.command.requestId}}</small>
      </div>
      <p role="status" v-if="progress">批次 {{progress.batchId}} · 待处理 {{progress.pending}} / {{progress.total}}</p>
      <p role="status" v-else-if="busy">正在处理，请稍候…</p>
      <p role="alert" v-if="error">{{error}}</p>
      <template v-if="result">
        <b>{{result.input.attractionCode}} · 共 {{result.total}} 项</b>
        <p v-if="result.batchId">批次 {{result.batchId}} · 新建 {{result.created}} · 跳过 {{result.skipped}} · 失败 {{result.failed}} · 待处理 {{result.pending}}</p>
        <div v-else class="line">
          <span>已选 {{selected.length}} 项，冲突及无效项 {{result.skipped}} 项</span>
          <button class="main" :disabled="!selected.length" @click="submit(false)">确认创建</button>
        </div>
        <div class="scroll"><table>
          <thead><tr><th>序号</th><th>日期与时段</th><th>上限 / 提前停售</th><th>票种与单价</th><th>判定</th><th>场次编号</th></tr></thead>
          <tbody><tr v-for="r in result.items" :key="r.id">
            <td><label><input v-if="r.status==='READY'" type="checkbox" v-model="selected" :value="r.id">{{r.id}}</label></td>
            <td>{{r.date}}<br>{{r.start}} – {{r.end}}</td>
            <td>{{r.slot.capacity}} 张 / {{r.slot.cutoffMinutes}} 分钟</td>
            <td><div v-for="(t,k) in r.slot.tickets" :key="k">{{t.name}} ¥{{(t.unitPriceFen/100).toFixed(2)}} · {{t.refundPolicyCode==='NO_REFUND'?'不可退':'开场前未核销整单退'}}</div></td>
            <td>{{labels[r.reason || r.status] || r.reason}}</td><td>{{r.sessionCode || '—'}}</td>
          </tr></tbody>
        </table></div>
      </template>
    </fieldset>
  </details>
</template>

<style scoped>
.batch summary{font-size:19px;font-weight:700;cursor:pointer}
.batch fieldset{border:0;padding:0;margin:0;min-width:0}
.batch article{background:#f5f9f7;padding:16px;border:1px solid #d7e4de;border-radius:12px;margin-block:16px}
.fields{display:grid;grid-template-columns:repeat(auto-fit,minmax(145px,1fr));gap:12px;align-items:end;margin-bottom:14px}
.fields label{display:grid;gap:6px;min-width:0}
.line{display:flex;align-items:center;gap:12px;flex-wrap:wrap;margin-block:16px}
.batch input,.batch select,.batch button{border:1px solid #bbcfc6;border-radius:7px;padding:9px;background:white;color:#21473b;min-width:0;max-width:100%}
.batch input[type=checkbox]{width:auto;margin-right:6px}
.batch button{cursor:pointer}
.batch button.main{background:#16654f;color:white}
.batch button:disabled{opacity:.5;cursor:default}
.batch [role=alert]{color:#a12924}
.scroll{overflow:auto}
.batch td,.batch th{padding:10px;text-align:left;border-bottom:1px solid #dae5de;white-space:nowrap}
</style>
