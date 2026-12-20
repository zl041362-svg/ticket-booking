<script setup>
import { ref, watch, onScopeDispose } from 'vue'
import { copy } from './client.js'
import { nearbyCategories, nearbyRadii, nearbySorts, nearbyMessages, nearbyDeadline,
  initialNearbyQuery, distanceLabel, loadNearby } from '../../shared/nearby.mjs'

const props = defineProps({ code: String, sessionCode: String })
const open = ref(false), query = ref(initialNearbyQuery()), result = ref(null)
const busy = ref(false), message = ref(''), copied = ref('')
let serial = 0, controller, timer

function cancel() {
  serial++
  clearTimeout(timer)
  controller?.abort()
  busy.value = false
}

async function search() {
  cancel()
  const run = serial, filters = { ...query.value }, target = { code:props.code, sessionCode:props.sessionCode }
  const active = () => run === serial
  controller = new AbortController()
  const signal = controller.signal
  result.value = null
  message.value = ''
  copied.value = ''
  busy.value = true
  timer = setTimeout(() => {
    if (!active()) return
    cancel()
    message.value = nearbyMessages.TIMEOUT
  }, nearbyDeadline)
  try {
    const data = await loadNearby(target, filters, async path => {
      const response = await fetch(path, { signal, cache:'no-store', credentials:'omit' })
      if (!response.ok) throw new Error('周边查询失败')
      return response.json()
    }, active)
    if (!active() || !data) return
    result.value = data
    message.value = nearbyMessages[data.status] || ''
  } catch {
    if (active()) message.value = nearbyMessages.UNAVAILABLE
  } finally {
    if (active()) { clearTimeout(timer); busy.value = false }
  }
}

function select(field, value) {
  query.value = { ...query.value, [field]:value, ...(field === 'page' ? {} : {page:1}) }
  search()
}
function toggle() {
  open.value = !open.value
  if (open.value) search()
  else { cancel(); result.value = null; message.value = '' }
}
async function copyAddress(item) {
  if (!result.value?.copyAllowed || !item.address || !result.value.items.includes(item)) return
  const run = serial
  const note = await copy(item.address)
  if (run === serial) copied.value = note
}
watch(() => [props.code, props.sessionCode], () => {
  cancel()
  query.value = initialNearbyQuery()
  result.value = null
  if (open.value) search()
})
onScopeDispose(cancel)
</script>

<template>
  <section class="card stack nearby-panel">
    <div class="line"><h2>周边餐饮与住宿</h2>
      <button type="button" class="outline" :aria-expanded="open" @click="toggle">{{open?'收起周边':'查看周边'}}</button>
    </div>
    <template v-if="open">
      <div class="tabs" aria-label="商户类别">
        <button v-for="c in nearbyCategories" :key="c.value" :aria-pressed="query.category===c.value"
          @click="select('category',c.value)">{{c.label}}</button>
      </div>
      <div class="nearby-filters">
        <label>查询范围<select :value="query.radius" @change="select('radius',Number($event.target.value))">
          <option v-for="r in nearbyRadii" :key="r" :value="r">{{r/1000}} 公里</option>
        </select></label>
        <label>排序<select :value="query.sort" @change="select('sort',$event.target.value)">
          <option v-for="s in nearbySorts" :key="s.value" :value="s.value">{{s.label}}</option>
        </select></label>
      </div>
      <p v-if="busy" role="status">正在查询周边商户…</p>
      <template v-else>
        <p v-if="result?.simulated" class="notice">固定模拟样例，非真实商户。</p>
        <p v-if="message" role="status">{{message}}</p>
        <template v-if="result?.status==='OK'">
          <p>数据来源 · {{result.source}}　距离以景点参考点为中心，仅供出行参考。</p>
          <article v-for="item in result.items" :key="item.id" class="nearby-item stack">
            <div class="line"><strong>{{item.name}}</strong><span class="pill">{{item.category}}</span></div>
            <p>{{item.address || '地址暂无'}}</p>
            <div class="line"><small>{{distanceLabel(item.distanceMeters)}}</small>
              <button v-if="result.copyAllowed && item.address" type="button" @click="copyAddress(item)">复制地址</button>
            </div>
          </article>
          <p v-if="copied" role="status">{{copied}}</p>
        </template>
        <div class="line" v-if="query.page>1 || result?.hasMore">
          <button :disabled="query.page===1" @click="select('page',query.page-1)">上一页</button>
          <span>第 {{query.page}} 页</span>
          <button :disabled="!result?.hasMore" @click="select('page',query.page+1)">下一页</button>
        </div>
        <button type="button" @click="search">重新查询</button>
      </template>
    </template>
  </section>
</template>

<style scoped>
.nearby-panel { min-width:0; }
.nearby-filters { display:grid; grid-template-columns:1fr 1fr; gap:12px; }
.nearby-item { margin:0; padding:12px; border:1px solid #dce6e0; border-radius:10px; overflow-wrap:anywhere; }
.nearby-filters label { min-width:0; }
.nearby-filters select { width:100%; }
</style>
