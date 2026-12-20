<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import AdminAccount from '../components/AdminAccount.vue'
import AdminError from '../components/AdminError.vue'
import AttractionGallery from '../components/AttractionGallery.vue'
import AttractionReferencePoint from '../components/AttractionReferencePoint.vue'
import { adminSession } from '../services/admin-session.js'
import { createAttraction, fetchAttractions, updateAttraction } from '../api/admin-api.js'
import { formatDateTime } from '../utils/admin-format.js'
import {
  isCode, isNonBlank, isRequestId, isTextWithin, newRequestId, textLength,
} from '../utils/admin-validate.js'

const attractions = ref([])
const selectedCode = ref('')
const form = ref({ name: '', region: '', description: '', openingHours: '', notice: '', refundRule: '' })
const requestId = ref(newRequestId('m21-attr'))
const loading = ref(false)
const loadError = ref('')
const saving = ref(false)
const saveError = ref('')
const saved = ref(null)
const savedAt = ref(null)

const createForm = ref({
  code: '', name: '', region: '', description: '', openingHours: '', notice: '', refundRule: '',
})
const createRequestId = ref(freshCreateRequestId())
const creating = ref(false)
const createError = ref('')
const created = ref(null)
const createdAt = ref(null)
const copyState = ref('')

const selected = computed(() => attractions.value.find((item) => item.code === selectedCode.value))
const sessions = computed(() => Array.isArray(selected.value?.sessions) ? selected.value.sessions : [])

function freshCreateRequestId() {
  const stamp = new Date().toISOString().replace(/\D/g, '').slice(0, 14)
  return `m21-new-${stamp}-${Math.random().toString(36).slice(2, 6)}`.slice(0, 64)
}

function fill(attraction) {
  selectedCode.value = attraction.code
  form.value = {
    name: attraction.name ?? '',
    region: attraction.region ?? '',
    description: attraction.description ?? '',
    openingHours: attraction.openingHours ?? '',
    notice: attraction.notice ?? '',
    refundRule: attraction.refundRule ?? '',
  }
  saveError.value = ''
  saved.value = null
}

function mergeAttraction(attraction) {
  return [...attractions.value.filter((item) => item.code !== attraction.code), attraction]
    .sort((left, right) => left.code.localeCompare(right.code))
}

async function load() {
  if (loading.value) return
  loading.value = true
  loadError.value = ''
  try {
    const list = await fetchAttractions()
    attractions.value = list
    const keep = list.find((item) => item.code === selectedCode.value)
    if (keep) fill(keep)
    else if (list.length) fill(list[0])
    else {
      selectedCode.value = ''
      form.value = { name: '', region: '', description: '', openingHours: '', notice: '', refundRule: '' }
    }
  } catch (error) {
    loadError.value = error
  } finally {
    loading.value = false
  }
}

function validate() {
  if (!selectedCode.value) return '请先选择要维护的景点。'
  if (!isNonBlank(form.value.name, 1, 120)) return '景点名称必填，最多 120 个字符。'
  if (!isTextWithin(form.value.region, 120)) return '所在地区最多 120 个字符。'
  if (!isTextWithin(form.value.description, 1500)) return '景点简介最多 1500 个字符。'
  if (!isNonBlank(form.value.openingHours, 1, 255)) return '开放时间必填，最多 255 个字符。'
  if (!isTextWithin(form.value.notice, 1000)) return '公告最多 1000 个字符。'
  if (!isTextWithin(form.value.refundRule, 255)) return '退票条件最多 255 个字符。'
  if (!isRequestId(requestId.value.trim())) {
    return '请求标识需为 1–64 位字母、数字、下划线或连字符。'
  }
  return ''
}

async function save() {
  if (!adminSession.token || saving.value) return
  saveError.value = ''
  saved.value = null
  const problem = validate()
  if (problem) {
    saveError.value = problem
    return
  }
  saving.value = true
  try {
    const { attraction: result, replayed } = await updateAttraction(selectedCode.value, {
      requestId: requestId.value.trim(),
      name: form.value.name.trim(),
      region: form.value.region.trim(),
      description: form.value.description.trim(),
      openingHours: form.value.openingHours.trim(),
      notice: form.value.notice.trim(),
      refundRule: form.value.refundRule.trim(),
    }, adminSession.token)
    if (replayed) {
      selectedCode.value = result.code
      await load()
      saved.value = { ...result, replayed: true }
    } else {
      attractions.value = mergeAttraction(result)
      fill(result)
      saved.value = result
      requestId.value = newRequestId('m21-attr')
    }
    savedAt.value = new Date()
  } catch (error) {
    saveError.value = error
  } finally {
    saving.value = false
  }
}

function createProblem() {
  if (!isCode(createForm.value.code.trim().toUpperCase())) {
    return '景点编号需以大写字母或数字开头，只含大写字母、数字、连字符，最长 32 位。'
  }
  if (!isNonBlank(createForm.value.name, 1, 120)) return '景点名称必填，最多 120 个字符。'
  if (!isTextWithin(createForm.value.region, 120)) return '所在地区最多 120 个字符。'
  if (!isTextWithin(createForm.value.description, 1500)) return '景点简介最多 1500 个字符。'
  if (!isNonBlank(createForm.value.openingHours, 1, 255)) return '开放时间必填，最多 255 个字符。'
  if (!isTextWithin(createForm.value.notice, 1000)) return '公告最多 1000 个字符。'
  if (!isTextWithin(createForm.value.refundRule, 255)) return '退票条件最多 255 个字符。'
  if (!isRequestId(createRequestId.value.trim())) {
    return '请求标识需为 1–64 位字母、数字、下划线或连字符。'
  }
  return ''
}

async function submitCreate() {
  if (!adminSession.token || creating.value) return
  createError.value = ''
  created.value = null
  const problem = createProblem()
  if (problem) {
    createError.value = problem
    return
  }
  creating.value = true
  try {
    const code = createForm.value.code.trim().toUpperCase()
    createForm.value.code = code
    const { attraction, replayed } = await createAttraction({
      requestId: createRequestId.value.trim(),
      code,
      name: createForm.value.name.trim(),
      region: createForm.value.region.trim(),
      description: createForm.value.description.trim(),
      openingHours: createForm.value.openingHours.trim(),
      notice: createForm.value.notice.trim(),
      refundRule: createForm.value.refundRule.trim(),
    }, adminSession.token)
    if (replayed) {
      selectedCode.value = attraction.code
      await load()
      created.value = { ...attraction, replayed: true }
    } else {
      attractions.value = mergeAttraction(attraction)
      fill(attraction)
      created.value = attraction
    }
    createdAt.value = new Date()
  } catch (error) {
    createError.value = error
  } finally {
    creating.value = false
  }
}

async function copyCreateRequestId() {
  try {
    await navigator.clipboard.writeText(createRequestId.value)
    copyState.value = '已复制'
  } catch {
    copyState.value = '复制失败，请手动选择输入框内容'
  }
  setTimeout(() => { copyState.value = '' }, 2500)
}

function resetCreateRequestId() {
  createRequestId.value = freshCreateRequestId()
  copyState.value = ''
}

function resetRequestId() {
  requestId.value = newRequestId('m21-attr')
}

watch(() => adminSession.token, (token) => {
  if (token) load()
})

onMounted(() => {
  if (adminSession.token) load()
})
</script>

<template>
  <section aria-labelledby="attractions-title">
    <header class="page-header">
      <div>
        <h1 id="attractions-title">景点维护</h1>
        <p>编辑景点信息、相册与退票条件，或新建景点。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <AdminAccount hint="读取公开景点数据无需登录；保存修改需要管理员登录。" />

    <template v-if="adminSession.token">
      <div class="panel-heading-actions">
        <button class="secondary" type="button" :disabled="loading" @click="load">
          {{ loading ? '正在刷新…' : '刷新景点列表' }}
        </button>
      </div>

      <AdminError v-if="loadError" title="无法读取景点列表" :error="loadError">
        <button class="secondary" type="button" :disabled="loading" @click="load">重试</button>
      </AdminError>

      <p v-if="loading && !attractions.length" class="notice" role="status">正在读取景点列表…</p>

      <div v-if="attractions.length" class="split">
        <aside class="entity-panel" aria-label="景点列表">
          <h2 class="entity-panel-title">景点（{{ attractions.length }}）</h2>
          <ul class="entity-list">
            <li v-for="item in attractions" :key="item.code">
              <button type="button" :aria-current="item.code === selectedCode ? 'true' : undefined"
                :disabled="saving" @click="fill(item)">
                {{ item.name }}
                <small>{{ item.code }} · {{ item.region || '未填写地区' }}</small>
                <small>{{ item.openingHours || '未返回开放时间' }}</small>
              </button>
            </li>
          </ul>
        </aside>

        <form v-if="selected" class="panel" @submit.prevent="save">
          <div class="panel-head">
            <div>
              <h2>编辑 {{ selected.code }}</h2>
              <p>景点编号不可修改；保存后以下表单回显服务端返回值。</p>
            </div>
          </div>

          <p v-if="!('openingHours' in selected)" class="notice warn">
            当前景点数据没有 <code>openingHours</code> 字段，后端 V8 迁移可能尚未上线；请填写后一并提交。
          </p>

          <div class="form-grid">
            <div class="field">
              <label for="attraction-name">名称</label>
              <input id="attraction-name" v-model="form.name" maxlength="120" :disabled="saving" required />
              <span class="form-hint">必填，最多 120 个字符（当前 {{ textLength(form.name) }}）。</span>
            </div>
            <div class="field">
              <label for="attraction-region">所在地区</label>
              <input id="attraction-region" v-model="form.region" maxlength="120" :disabled="saving" />
              <span class="form-hint">最多 120 个字符（当前 {{ textLength(form.region) }}）。</span>
            </div>
            <div class="field form-wide">
              <label for="attraction-opening">开放时间</label>
              <input id="attraction-opening" v-model="form.openingHours" maxlength="255"
                :disabled="saving" placeholder="如 08:00-17:00" required />
              <span class="form-hint">必填，展示用文字，最多 255 个字符。</span>
            </div>
            <div class="field form-wide">
              <label for="attraction-description">简介</label>
              <textarea id="attraction-description" v-model="form.description" rows="3" maxlength="1500"
                :disabled="saving"></textarea>
              <span class="form-hint">最多 1500 个字符（当前 {{ textLength(form.description) }}）。</span>
            </div>
            <div class="field form-wide">
              <label for="attraction-notice">入园公告</label>
              <textarea id="attraction-notice" v-model="form.notice" rows="2" maxlength="1000"
                :disabled="saving"></textarea>
              <span class="form-hint">最多 1000 个字符（当前 {{ textLength(form.notice) }}）。</span>
            </div>
            <div class="field form-wide">
              <label for="attraction-refund">退票条件</label>
              <textarea id="attraction-refund" v-model="form.refundRule" rows="2" maxlength="255"
                :disabled="saving"></textarea>
              <span class="form-hint">最多 255 个字符（当前 {{ textLength(form.refundRule) }}）。</span>
            </div>
            <div class="field form-wide">
              <label for="attraction-request-id">请求标识</label>
              <div class="field-inline">
                <input id="attraction-request-id" v-model="requestId" maxlength="64"
                  spellcheck="false" autocomplete="off" :disabled="saving" required />
                <button class="secondary" type="button" :disabled="saving" @click="resetRequestId">换新标识</button>
              </div>
              <span class="form-hint">格式 [A-Za-z0-9_-]{1,64}；重放时保留标识，普通保存后换新。</span>
            </div>
          </div>

          <AdminError v-if="saveError" title="保存失败" :error="saveError" />

          <div v-if="saved" class="notice success" role="status">
            <strong>{{ saved.replayed ? '重放结果（首次快照）' : '已保存，以下为服务端返回的最新内容' }}</strong>
            <p v-if="saved.replayed">这是首次结果，不反映之后的变更；当前状态以左侧列表的最新数据为准。</p>
            <dl class="result-grid">
              <div><dt>编号</dt><dd>{{ saved.code }}</dd></div>
              <div><dt>名称</dt><dd>{{ saved.name }}</dd></div>
              <div><dt>地区</dt><dd>{{ saved.region || '—' }}</dd></div>
              <div><dt>开放时间</dt><dd>{{ saved.openingHours || '—' }}</dd></div>
              <div><dt>场次数</dt><dd>{{ Array.isArray(saved.sessions) ? saved.sessions.length : '—' }}</dd></div>
              <div><dt>本页回显时间</dt><dd>{{ savedAt ? formatDateTime(savedAt.toISOString()) : '—' }}</dd></div>
            </dl>
          </div>

          <div class="form-actions">
            <button type="submit" :disabled="saving">{{ saving ? '保存中…' : '保存景点' }}</button>
          </div>
        </form>
      </div>

      <AttractionGallery v-if="selected" :key="selectedCode" :code="selectedCode" :name="selected.name" />
      <AttractionReferencePoint v-if="selected" :key="'reference-' + selectedCode" :code="selectedCode" :name="selected.name" />

      <form class="panel create-panel" @submit.prevent="submitCreate">
        <div class="panel-head">
          <div>
            <h2>新建景点</h2>
            <p>编号创建后不可修改；创建成功后加入左侧列表。请求标识保留，同参数再次提交即验证重放。</p>
          </div>
        </div>

        <div class="form-grid">
          <div class="field">
            <label for="new-attraction-code">新景点编号</label>
            <input id="new-attraction-code" v-model="createForm.code" maxlength="32" spellcheck="false"
              autocomplete="off" placeholder="如 M21WEB-001" :disabled="creating" required />
            <span class="form-hint">格式 [A-Z0-9][A-Z0-9-]{0,31}，创建后不可修改。</span>
          </div>
          <div class="field">
            <label for="new-attraction-name">新景点名称</label>
            <input id="new-attraction-name" v-model="createForm.name" maxlength="120" :disabled="creating" required />
            <span class="form-hint">必填，最多 120 个字符（当前 {{ textLength(createForm.name) }}）。</span>
          </div>
          <div class="field">
            <label for="new-attraction-region">新景点所在地区</label>
            <input id="new-attraction-region" v-model="createForm.region" maxlength="120" :disabled="creating" />
            <span class="form-hint">最多 120 个字符（当前 {{ textLength(createForm.region) }}）。</span>
          </div>
          <div class="field">
            <label for="new-attraction-opening">新景点开放时间</label>
            <input id="new-attraction-opening" v-model="createForm.openingHours" maxlength="255"
              placeholder="如 08:30-17:30" :disabled="creating" required />
            <span class="form-hint">必填，最多 255 个字符。</span>
          </div>
          <div class="field form-wide">
            <label for="new-attraction-description">新景点简介</label>
            <textarea id="new-attraction-description" v-model="createForm.description" rows="2"
              maxlength="1500" :disabled="creating"></textarea>
            <span class="form-hint">最多 1500 个字符（当前 {{ textLength(createForm.description) }}）。</span>
          </div>
          <div class="field form-wide">
            <label for="new-attraction-notice">新景点入园公告</label>
            <textarea id="new-attraction-notice" v-model="createForm.notice" rows="2"
              maxlength="1000" :disabled="creating"></textarea>
            <span class="form-hint">最多 1000 个字符（当前 {{ textLength(createForm.notice) }}）。</span>
          </div>
          <div class="field form-wide">
            <label for="new-attraction-refund">新景点退票条件</label>
            <textarea id="new-attraction-refund" v-model="createForm.refundRule" rows="2"
              maxlength="255" :disabled="creating"></textarea>
            <span class="form-hint">最多 255 个字符（当前 {{ textLength(createForm.refundRule) }}）。</span>
          </div>
          <div class="field form-wide">
            <label for="new-attraction-request-id">新景点请求标识</label>
            <div class="field-inline">
              <input id="new-attraction-request-id" v-model="createRequestId" maxlength="64"
                spellcheck="false" autocomplete="off" :disabled="creating" required />
              <button class="secondary" type="button" :disabled="creating" @click="copyCreateRequestId">复制</button>
              <button class="secondary" type="button" :disabled="creating" @click="resetCreateRequestId">换新标识</button>
            </div>
            <span class="form-hint">格式 [A-Za-z0-9_-]{1,64}；创建成功后保留，同参数再次提交会显示“重放结果”。</span>
            <span v-if="copyState" class="form-hint" role="status">{{ copyState }}</span>
          </div>
        </div>

        <AdminError v-if="createError" title="创建失败" :error="createError" />

        <div v-if="created" class="notice success" role="status">
          <strong>{{ created.replayed ? '重放结果，未新增' : '景点已创建' }}</strong>
          <p v-if="created.replayed">这是首次结果，不反映之后的变更；当前状态以左侧列表的最新数据为准。</p>
          <dl class="result-grid">
            <div><dt>编号</dt><dd>{{ created.code }}</dd></div>
            <div><dt>名称</dt><dd>{{ created.name }}</dd></div>
            <div><dt>地区</dt><dd>{{ created.region || '—' }}</dd></div>
            <div><dt>开放时间</dt><dd>{{ created.openingHours || '—' }}</dd></div>
            <div><dt>场次数</dt><dd>{{ Array.isArray(created.sessions) ? created.sessions.length : '—' }}</dd></div>
            <div><dt>创建时间 / 回显</dt><dd>{{ created.createdAt ? formatDateTime(created.createdAt) : (createdAt ? formatDateTime(createdAt.toISOString()) : '—') }}</dd></div>
          </dl>
        </div>

        <div class="form-actions">
          <button type="submit" :disabled="creating">{{ creating ? '创建中…' : '新建景点' }}</button>
        </div>
      </form>

      <section v-if="selected" class="panel" aria-labelledby="attraction-sessions-title">
        <div class="panel-head">
          <div>
            <h2 id="attraction-sessions-title">该景点的场次与票额</h2>
            <p>只读；场次维护请到「场次与票额」。</p>
          </div>
        </div>
        <p v-if="!sessions.length" class="empty">该景点暂无场次。</p>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead>
              <tr><th>场次编号</th><th>入园时段</th><th>停售时间</th><th>上限</th><th>可用</th><th>预留</th><th>已售</th></tr>
            </thead>
            <tbody>
              <tr v-for="session in sessions" :key="session.sessionCode">
                <td><code>{{ session.sessionCode }}</code></td>
                <td>{{ formatDateTime(session.startsAt) }} 至 {{ formatDateTime(session.endsAt) }}</td>
                <td>{{ formatDateTime(session.salesCutoffAt) }}</td>
                <td>{{ session.quota?.capacity ?? '—' }}</td>
                <td>{{ session.quota?.available ?? '—' }}</td>
                <td>{{ session.quota?.reserved ?? '—' }}</td>
                <td>{{ session.quota?.sold ?? '—' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <p v-if="!loading && !attractions.length && !loadError" class="notice">
        当前没有景点数据。
      </p>
    </template>
  </section>
</template>

<style scoped>
.panel-heading-actions { display: flex; justify-content: flex-end; margin-top: 14px; }
.panel-heading-actions .secondary { margin: 0; }
.split { display: grid; grid-template-columns: 300px minmax(0, 1fr); gap: 18px; align-items: start; margin-top: 16px; }
.entity-panel { border: 1px solid #dce6df; border-radius: 15px; background: #fcfdfc; padding: 16px; }
.entity-panel-title { font-size: 15px; margin-bottom: 11px; }
.entity-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 7px; }
.entity-list button {
  width: 100%; text-align: left; white-space: normal; background: #fff; color: #1c3529;
  border-color: #dce6df; font-weight: 650; line-height: 1.4;
}
.entity-list button[aria-current="true"] { background: #eef5dc; border-color: #c9dba4; }
.entity-list button:hover:not(:disabled) { background: #f2f8ea; }
.entity-list small { display: block; margin-top: 3px; color: #4e6558; font-size: 12px; font-weight: 500; }
.panel + .panel { margin-top: 18px; }
.split + .panel { margin-top: 18px; }
.form-wide { grid-column: 1 / -1; }
.field-inline { display: flex; gap: 10px; align-items: center; }
.field-inline input { flex: 1; }
.field-inline .secondary { margin: 0; }
.notice + .form-grid { margin-top: 14px; }
@media (max-width: 820px) {
  .split { grid-template-columns: minmax(0, 1fr); }
}
</style>
