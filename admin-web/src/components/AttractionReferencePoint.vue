<script setup>
import { onMounted, onUnmounted, ref } from 'vue'
import { adminSession } from '../services/admin-session.js'
import { fetchReferencePoint, updateReferencePoint } from '../api/admin-api.js'
import AdminError from './AdminError.vue'

const props = defineProps({ code: String, name: String })
const busy = ref(false), error = ref(null), saved = ref('')
const point = ref(null)
const longitude = ref(''), latitude = ref(''), source = ref('')
let generation = 0

function fill(value) {
  if (!value || !Number.isSafeInteger(value.version) || typeof value.enabled !== 'boolean')
    throw new Error('参考点响应无效')
  point.value = value
  longitude.value = value.longitude == null ? '' : String(value.longitude)
  latitude.value = value.latitude == null ? '' : String(value.latitude)
  source.value = value.source || ''
}

async function perform(action, success = '') {
  if (busy.value || !adminSession.token) return
  const token = adminSession.token, run = ++generation
  busy.value = true
  error.value = null
  saved.value = ''
  try {
    const value = await action(token)
    if (run !== generation || token !== adminSession.token) return
    fill(value)
    saved.value = success
  } catch (e) {
    if (run === generation && token === adminSession.token) error.value = e
  } finally {
    if (run === generation) busy.value = false
  }
}

function load() { return perform(token => fetchReferencePoint(props.code, token)) }
function save(enabled = true) {
  if (!point.value || busy.value) return
  const body = { enabled, version: point.value.version }
  if (enabled) {
    const valid = (s, max) => /^-?\d+(\.\d{1,6})?$/.test(s.trim()) && Math.abs(Number(s)) <= max
    if (!valid(longitude.value, 180) || !valid(latitude.value, 90) ||
      !source.value.trim() || source.value.trim().length > 255) {
      error.value = new Error('请填写六位小数内的有效经纬度与参考点来源。')
      return
    }
    Object.assign(body, { longitude:Number(longitude.value), latitude:Number(latitude.value),
      coordinateSystem:'GCJ-02', source:source.value.trim() })
  }
  return perform(token => updateReferencePoint(props.code, body, token),
    enabled ? '参考点已保存并启用' : '周边查询参考点已停用')
}
onMounted(load)
onUnmounted(() => ++generation)
</script>

<template>
  <section class="panel" aria-labelledby="reference-heading">
    <div class="panel-head">
      <div><h2 id="reference-heading">周边查询参考点</h2><p>{{ name }}（{{ code }}） · GCJ-02 高德坐标</p></div>
      <button type="button" class="secondary" :disabled="busy" @click="load">重新读取</button>
    </div>
    <p v-if="busy" role="status">正在处理…</p>
    <AdminError v-if="error" title="参考点操作失败" :error="error" />
    <p v-if="saved && !error" class="notice" role="status">{{ saved }}</p>
    <template v-if="point">
      <p>当前状态 · {{ point.enabled ? '已启用' : '未启用' }}。请输入已确认可以使用的景点坐标，虚构景点可保持未启用。</p>
      <form class="reference-form" @submit.prevent="save(true)">
        <label>经度（-180 至 180）<input v-model="longitude" inputmode="decimal" required :disabled="busy"></label>
        <label>纬度（-90 至 90）<input v-model="latitude" inputmode="decimal" required :disabled="busy"></label>
        <label class="reference-source">参考点来源<input v-model="source" maxlength="255" required :disabled="busy" placeholder="来源、许可或内部样本说明"></label>
        <div class="form-actions">
          <button type="submit" :disabled="busy">保存并启用</button>
          <button type="button" class="secondary" :disabled="busy || !point.enabled" @click="save(false)">停用查询</button>
        </div>
      </form>
    </template>
  </section>
</template>

<style scoped>
.reference-form { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:14px; margin-top:14px; }
.reference-form label { display:grid; gap:6px; }
.reference-source, .reference-form .form-actions { grid-column:1/-1; }
@media(max-width:640px){.reference-form{grid-template-columns:1fr;}}
</style>
