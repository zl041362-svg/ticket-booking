<script setup>
import { onMounted, reactive, ref, watch } from 'vue'
import AdminAccount from '../components/AdminAccount.vue'
import SessionBatch from '../components/SessionBatch.vue'
import AdminError from '../components/AdminError.vue'
import { adminSession } from '../services/admin-session.js'
import { adjustQuota, createSession, fetchAttractions, fetchSessionQuota } from '../api/admin-api.js'
import { formatDateTime, formatMoney, formatSigned } from '../utils/admin-format.js'
import {
  beijingIsoFromLocal, isCode, isNonBlank, isRequestId, newRequestId, parseCount, parseYuanFen,
} from '../utils/admin-validate.js'

const attractions = ref([])
const attractionCode = ref('')
const attractionError = ref('')

const createForm = reactive({
  sessionCode: '', startsAt: '', endsAt: '', salesCutoffAt: '', capacity: '', reason: '',
})
let ticketRowId = 0
const newTicket = (code = '', name = '') => ({ id: ++ticketRowId, code, name, price: '', policy: 'FULL_REFUND_BEFORE_START' })
const initialTickets = ref([newTicket('ADULT', '普通票')])
const createRequestId = ref(newRequestId('m21-session'))
const creating = ref(false)
const createError = ref('')
const createResult = ref(null)

const lookupCode = ref('')
const current = ref(null)
const lookupLoading = ref(false)
const lookupError = ref('')
const adjustForm = reactive({ newCapacity: '', reason: '' })
const adjustRequestId = ref(newRequestId('m21-adjust'))
const adjusting = ref(false)
const adjustError = ref('')
const adjustResult = ref(null)

const minCapacity = () => (current.value ? current.value.quota.reserved + current.value.quota.sold : 0)

async function loadAttractions() {
  attractionError.value = ''
  try {
    attractions.value = await fetchAttractions()
    if (!attractions.value.some((item) => item.code === attractionCode.value)) {
      attractionCode.value = attractions.value[0]?.code ?? ''
    }
  } catch (error) {
    attractionError.value = error
  }
}

function createProblem() {
  if (!attractionCode.value) return '请选择所属景点。'
  if (!isCode(createForm.sessionCode)) {
    return '场次编号需以大写字母或数字开头，只含大写字母、数字、连字符，最长 32 位。'
  }
  if (!createForm.startsAt || !createForm.endsAt || !createForm.salesCutoffAt) {
    return '请填写开始、结束与停售时间（北京时间）。'
  }
  const startsAt = beijingIsoFromLocal(createForm.startsAt)
  const endsAt = beijingIsoFromLocal(createForm.endsAt)
  const salesCutoffAt = beijingIsoFromLocal(createForm.salesCutoffAt)
  if (!startsAt || !endsAt || !salesCutoffAt) return '时间格式无效，请重新选择。'
  if (Date.parse(salesCutoffAt) > Date.parse(startsAt)) return '停售时间不能晚于开始时间。'
  if (Date.parse(startsAt) >= Date.parse(endsAt)) return '开始时间必须早于结束时间。'
  if (parseCount(createForm.capacity, 0, 2_147_483_647) === null) {
    return '票额上限需为 0–2147483647 的整数。'
  }
  const codes = new Set()
  for (const ticket of initialTickets.value) {
    const code = ticket.code.trim().toUpperCase()
    if (!isCode(code)) return '请为每个票种填写有效编号。'
    if (codes.has(code)) return '同一场次的票种编号不能重复。'
    codes.add(code)
    if (!isNonBlank(ticket.name, 1, 80)) return '请填写票种名称。'
    if (parseYuanFen(ticket.price) === null) return '每个票种必须填写有效单价（元，最多两位小数）。'
    if (!['FULL_REFUND_BEFORE_START', 'NO_REFUND'].includes(ticket.policy)) return '请选择每个票种的退票策略。'
  }
  if (!isNonBlank(createForm.reason, 1, 255)) return '建场原因必填，最多 255 个字符。'
  if (!isRequestId(createRequestId.value.trim())) {
    return '请求标识需为 1–64 位字母、数字、下划线或连字符。'
  }
  return ''
}

async function submitCreate() {
  if (!adminSession.token || creating.value) return
  createError.value = ''
  createResult.value = null
  const problem = createProblem()
  if (problem) {
    createError.value = problem
    return
  }
  creating.value = true
  try {
    const result = await createSession({
      requestId: createRequestId.value.trim(),
      sessionCode: createForm.sessionCode.trim().toUpperCase(),
      attractionCode: attractionCode.value,
      startsAt: beijingIsoFromLocal(createForm.startsAt),
      endsAt: beijingIsoFromLocal(createForm.endsAt),
      salesCutoffAt: beijingIsoFromLocal(createForm.salesCutoffAt),
      capacity: parseCount(createForm.capacity, 0, 2_147_483_647),
      reason: createForm.reason.trim(),
      ticketTypes: initialTickets.value.map(ticket => ({
        code: ticket.code.trim().toUpperCase(),
        name: ticket.name.trim(),
        unitPriceFen: parseYuanFen(ticket.price),
        refundPolicyCode: ticket.policy,
      })),
    }, adminSession.token)
    createResult.value = result
    createRequestId.value = newRequestId('m21-session')
    lookupCode.value = result.sessionCode
    createForm.sessionCode = ''
    createForm.capacity = ''
    createForm.reason = ''
    await querySession(result.sessionCode)
  } catch (error) {
    createError.value = error
  } finally {
    creating.value = false
  }
}

async function querySession(requested = lookupCode.value) {
  if (lookupLoading.value) return
  const code = String(requested).trim().toUpperCase()
  lookupCode.value = code
  if (!isCode(code)) {
    current.value = null
    lookupError.value = '场次编号需以大写字母或数字开头，只含大写字母、数字、连字符，最长 32 位。'
    return
  }
  lookupLoading.value = true
  lookupError.value = ''
  try {
    current.value = await fetchSessionQuota(code)
    adjustForm.newCapacity = ''
    adjustForm.reason = ''
    adjustError.value = ''
    adjustResult.value = null
  } catch (error) {
    current.value = null
    lookupError.value = error
  } finally {
    lookupLoading.value = false
  }
}

function adjustProblem() {
  if (!current.value) return '请先查询场次。'
  if (parseCount(adjustForm.newCapacity, 0, 2_147_483_647) === null) {
    return '新上限需为 0–2147483647 的整数。'
  }
  if (!isNonBlank(adjustForm.reason, 1, 255)) return '调额原因必填，最多 255 个字符。'
  if (!isRequestId(adjustRequestId.value.trim())) {
    return '请求标识需为 1–64 位字母、数字、下划线或连字符。'
  }
  return ''
}

async function submitAdjust() {
  if (!adminSession.token || adjusting.value || !current.value) return
  adjustError.value = ''
  adjustResult.value = null
  const problem = adjustProblem()
  if (problem) {
    adjustError.value = problem
    return
  }
  adjusting.value = true
  try {
    const result = await adjustQuota(current.value.code, {
      requestId: adjustRequestId.value.trim(),
      newCapacity: parseCount(adjustForm.newCapacity, 0, 2_147_483_647),
      reason: adjustForm.reason.trim(),
    }, adminSession.token)
    adjustResult.value = result
    try {
      current.value = await fetchSessionQuota(current.value.code)
    } catch {
      current.value = { ...current.value, quota: result.quotaAfter }
    }
  } catch (error) {
    adjustError.value = error
  } finally {
    adjusting.value = false
  }
}

watch(() => adminSession.token, (token) => {
  if (!token) return
  loadAttractions()
  if (isCode(lookupCode.value)) querySession(lookupCode.value)
})

onMounted(() => {
  if (adminSession.token) loadAttractions()
})
</script>

<template>
  <section aria-labelledby="session-admin-title">
    <header class="page-header">
      <div>
        <h1 id="session-admin-title">场次与票额</h1>
        <p>新建场次、按场次查询票额并调整上限；所有写操作都会记录操作者与原因。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <AdminAccount hint="新建场次与调额需要管理员登录；操作者取自当前登录账号。" />

    <template v-if="adminSession.token">
      <SessionBatch :key="adminSession.token" :attractions="attractions" />
      <form class="panel" @submit.prevent="submitCreate">
        <div class="panel-head">
          <div>
            <h2>新建场次</h2>
            <p>新场次初始预留、已售为 0，票额以填写上限为准。</p>
          </div>
        </div>

        <AdminError v-if="attractionError" title="景点列表读取失败" :error="attractionError">
          <button class="secondary" type="button" @click="loadAttractions">重试</button>
        </AdminError>

        <div class="form-grid">
          <div class="field">
            <label for="session-attraction">所属景点</label>
            <select id="session-attraction" v-model="attractionCode" :disabled="creating || !attractions.length" required>
              <option value="" disabled>请选择景点</option>
              <option v-for="item in attractions" :key="item.code" :value="item.code">
                {{ item.name }}（{{ item.code }}）
              </option>
            </select>
          </div>
          <div class="field">
            <label for="new-session-code">场次编号</label>
            <input id="new-session-code" v-model="createForm.sessionCode" maxlength="32"
              spellcheck="false" autocomplete="off" placeholder="如 M21-QL-PM-004" :disabled="creating" required />
            <span class="form-hint">格式 [A-Z0-9][A-Z0-9-]{0,31}。</span>
          </div>
          <div class="field">
            <label for="new-session-starts">开始时间</label>
            <input id="new-session-starts" v-model="createForm.startsAt" type="datetime-local"
              :disabled="creating" required />
          </div>
          <div class="field">
            <label for="new-session-ends">结束时间</label>
            <input id="new-session-ends" v-model="createForm.endsAt" type="datetime-local"
              :disabled="creating" required />
          </div>
          <div class="field">
            <label for="new-session-cutoff">停售时间</label>
            <input id="new-session-cutoff" v-model="createForm.salesCutoffAt" type="datetime-local"
              :disabled="creating" required />
            <span class="form-hint">须不晚于开始时间。</span>
          </div>
          <div class="field">
            <label for="new-session-capacity">票额上限</label>
            <input id="new-session-capacity" v-model="createForm.capacity" inputmode="numeric"
              autocomplete="off" placeholder="如 5" :disabled="creating" required />
            <span class="form-hint">0–2147483647 的整数。</span>
          </div>
          <section class="form-wide initial-tickets" aria-labelledby="initial-tickets-title">
            <div class="section-head">
              <div><h3 id="initial-tickets-title">初始票种与价格</h3><p class="form-hint">至少设置一种票，所有票种共享场次票额。</p></div>
              <button class="secondary" type="button" :disabled="creating" @click="initialTickets.push(newTicket())">新增票种</button>
            </div>
            <div v-for="(ticket, index) in initialTickets" :key="ticket.id" class="ticket-row">
              <div class="field">
                <label :for="'initial-ticket-code-' + ticket.id">票种编号</label>
                <input :id="'initial-ticket-code-' + ticket.id" v-model="ticket.code" maxlength="32" placeholder="如 ADULT" :disabled="creating" required />
              </div>
              <div class="field">
                <label :for="'initial-ticket-name-' + ticket.id">票种名称</label>
                <input :id="'initial-ticket-name-' + ticket.id" v-model="ticket.name" maxlength="80" placeholder="如 普通票" :disabled="creating" required />
              </div>
              <div class="field">
                <label :for="'initial-ticket-price-' + ticket.id">单价（元）</label>
                <input :id="'initial-ticket-price-' + ticket.id" v-model="ticket.price" inputmode="decimal" placeholder="如 80.00" :disabled="creating" required />
              </div>
              <div class="field">
                <label :for="'initial-ticket-policy-' + ticket.id">退票策略</label>
                <select :id="'initial-ticket-policy-' + ticket.id" v-model="ticket.policy" :disabled="creating" required>
                  <option value="FULL_REFUND_BEFORE_START">开场前可整单退票</option>
                  <option value="NO_REFUND">不可退</option>
                </select>
              </div>
              <button v-if="initialTickets.length > 1" class="secondary ticket-remove" type="button" :disabled="creating" @click="initialTickets.splice(index, 1)">移除</button>
            </div>
          </section>
          <div class="field form-wide">
            <label for="new-session-reason">建场原因</label>
            <input id="new-session-reason" v-model="createForm.reason" maxlength="255"
              placeholder="如 M2.1 验收：新建备用场次" :disabled="creating" required />
            <span class="form-hint">必填，1–255 个字符，写入操作日志。</span>
          </div>
          <div class="field form-wide">
            <label for="new-session-request-id">请求标识</label>
            <div class="field-inline">
              <input id="new-session-request-id" v-model="createRequestId" maxlength="64"
                spellcheck="false" autocomplete="off" :disabled="creating" required />
              <button class="secondary" type="button" :disabled="creating"
                @click="createRequestId = newRequestId('m21-session')">换新标识</button>
            </div>
            <span class="form-hint">格式 [A-Za-z0-9_-]{1,64}；成功后自动换新标识。</span>
          </div>
        </div>

        <AdminError v-if="createError" title="新建失败" :error="createError" />

        <div v-if="createResult" class="notice success" role="status">
          <strong>{{ createResult.replayed ? '重放结果' : '场次及票种已创建' }}</strong>
          <p v-if="createResult.replayed">
            这是首次结果，不反映之后的变更；本次没有重复创建场次，当前场次票额以查询区为准。
          </p>
          <dl class="result-grid">
            <div><dt>场次编号</dt><dd><code>{{ createResult.sessionCode }}</code></dd></div>
            <div><dt>景点编号</dt><dd>{{ createResult.attractionCode }}</dd></div>
            <div><dt>上限</dt><dd>{{ createResult.quota.capacity }} 张</dd></div>
            <div><dt>可用 / 预留 / 已售</dt><dd>{{ createResult.quota.available }} / {{ createResult.quota.reserved }} / {{ createResult.quota.sold }}</dd></div>
            <div><dt>创建时间</dt><dd>{{ formatDateTime(createResult.createdAt) }}</dd></div>
            <div v-for="ticket in createResult.ticketTypes" :key="ticket.code"><dt>{{ ticket.name }}（{{ ticket.code }}）</dt><dd>{{ formatMoney(ticket.unitPriceFen) }}</dd></div>
          </dl>
        </div>

        <div class="form-actions">
          <button type="submit" :disabled="creating">{{ creating ? '创建中…' : '创建场次及票种' }}</button>
        </div>
      </form>

      <form class="panel" @submit.prevent="submitAdjust">
        <div class="panel-head">
          <div>
            <h2>查询票额与调额</h2>
            <p>调额只修改上限，不改变预留与已售；成功后会展示调前、调后上限与差额。</p>
          </div>
        </div>

        <div class="lookup-row">
          <div class="field">
            <label for="quota-session-code">场次编号</label>
            <input id="quota-session-code" v-model="lookupCode" maxlength="32" spellcheck="false"
              autocomplete="off" placeholder="如 M21-QL-PM-002" :disabled="lookupLoading" @keyup.enter="querySession()" />
          </div>
          <button type="button" :disabled="lookupLoading" @click="querySession()">
            {{ lookupLoading ? '查询中…' : '查询场次' }}
          </button>
        </div>

        <AdminError v-if="lookupError" title="无法读取场次" :error="lookupError" />

        <section v-if="current" class="quota-section" aria-labelledby="quota-current-title">
          <div class="section-head">
            <h3 id="quota-current-title">{{ current.attractionName }} · {{ current.code }}</h3>
            <button class="secondary" type="button" :disabled="lookupLoading" @click="querySession(current.code)">刷新票额</button>
          </div>
          <p class="quota-times">
            {{ formatDateTime(current.startsAt) }} 至 {{ formatDateTime(current.endsAt) }}
            <span>停售 {{ formatDateTime(current.salesCutoffAt) }}</span>
          </p>
          <dl class="metrics">
            <div class="metric available"><dt>可用余票</dt><dd>{{ current.quota.available }}<span>张</span></dd></div>
            <div class="metric reserved"><dt>预留</dt><dd>{{ current.quota.reserved }}<span>张</span></dd></div>
            <div class="metric sold"><dt>已售</dt><dd>{{ current.quota.sold }}<span>张</span></dd></div>
            <div class="metric capacity"><dt>场次总票额</dt><dd>{{ current.quota.capacity }}<span>张</span></dd></div>
          </dl>

          <div class="adjust-block">
            <h3>调整上限</h3>
            <div class="form-grid">
              <div class="field">
                <label for="quota-operator">操作者（只读）</label>
                <input id="quota-operator" :value="adminSession.username" readonly />
                <span class="form-hint">由服务端从当前登录会话解析，页面不可修改。</span>
              </div>
              <div class="field">
                <label for="quota-new-capacity">新上限</label>
                <input id="quota-new-capacity" v-model="adjustForm.newCapacity" inputmode="numeric"
                  autocomplete="off" placeholder="整数" :disabled="adjusting" required />
                <span class="form-hint">
                  不得低于预留 {{ current.quota.reserved }} 与已售 {{ current.quota.sold }} 之和（{{ minCapacity() }}），
                  等于当前上限会返回 QUOTA_UNCHANGED。
                </span>
              </div>
              <div class="field form-wide">
                <label for="quota-reason">调额原因</label>
                <input id="quota-reason" v-model="adjustForm.reason" maxlength="255"
                  placeholder="如 M2.1 验收：降到预留与已售之和" :disabled="adjusting" required />
                <span class="form-hint">必填，1–255 个字符，写入操作日志。</span>
              </div>
              <div class="field form-wide">
                <label for="quota-request-id">请求标识</label>
                <div class="field-inline">
                  <input id="quota-request-id" v-model="adjustRequestId" maxlength="64"
                    spellcheck="false" autocomplete="off" :disabled="adjusting" required />
                  <button class="secondary" type="button" :disabled="adjusting"
                    @click="adjustRequestId = newRequestId('m21-adjust')">换新标识</button>
                </div>
                <span class="form-hint">成功后会保留标识；原样再次提交即可显示「重放结果」。</span>
              </div>
            </div>

            <AdminError v-if="adjustError" title="调额未生效" :error="adjustError" />

            <div v-if="adjustResult" class="notice success" role="status">
              <strong>{{ adjustResult.replayed ? '重放结果' : '调额成功' }}</strong>
              <p v-if="adjustResult.replayed">
                这是首次结果，不反映之后的变更；服务端返回首次调额的数据，本次没有新增票额事件。
              </p>
              <dl class="result-grid">
                <div><dt>调前上限</dt><dd>{{ adjustResult.capacityBefore }} 张</dd></div>
                <div><dt>调后上限</dt><dd>{{ adjustResult.capacityAfter }} 张</dd></div>
                <div><dt>差额</dt><dd>{{ formatSigned(adjustResult.delta) }} 张</dd></div>
                <div><dt>调额时间</dt><dd>{{ formatDateTime(adjustResult.adjustedAt) }}</dd></div>
                <div><dt>调后上限 / 可用</dt><dd>{{ adjustResult.quotaAfter.capacity }} / {{ adjustResult.quotaAfter.available }}</dd></div>
                <div><dt>调后预留 / 已售</dt><dd>{{ adjustResult.quotaAfter.reserved }} / {{ adjustResult.quotaAfter.sold }}</dd></div>
                <div><dt>服务端记录的操作者</dt><dd>{{ adjustResult.operator.username }}</dd></div>
                <div><dt>请求标识</dt><dd><code>{{ adjustResult.requestId }}</code></dd></div>
              </dl>
            </div>

            <div class="form-actions">
              <button type="submit" :disabled="adjusting">{{ adjusting ? '提交中…' : '提交调额' }}</button>
            </div>
          </div>
        </section>
      </form>
    </template>
  </section>
</template>

<style scoped>
.panel + .panel { margin-top: 18px; }
.form-wide { grid-column: 1 / -1; }
.initial-tickets { border: 1px solid #e3ebe5; border-radius: 8px; padding: 16px; }
.initial-tickets h3 { margin: 0; font-size: 16px; }
.ticket-row { display: grid; grid-template-columns: 1fr 1fr minmax(100px, .75fr) 1.4fr auto; gap: 10px; align-items: end; margin-top: 12px; }
.ticket-remove { align-self: end; }
.field-inline { display: flex; gap: 10px; align-items: center; }
.field-inline input { flex: 1; }
.field-inline .secondary { margin: 0; }
.lookup-row { display: flex; gap: 12px; align-items: flex-end; }
.lookup-row .field { max-width: 430px; }
.notice + .form-grid { margin-top: 14px; }
.quota-section { margin-top: 20px; border-top: 1px solid #e3ebe5; padding-top: 18px; }
.quota-section h3 { margin: 0; font-size: 18px; }
.quota-section .section-head .secondary { margin: 0; }
.quota-times { margin-top: 8px; color: #4e6558; font-size: 14px; line-height: 1.6; }
.quota-times span { margin-left: 12px; }
.adjust-block { margin-top: 20px; padding-top: 18px; border-top: 1px dashed #dbe5dd; }
.adjust-block h3 { margin-bottom: 14px; font-size: 17px; }
@media (max-width: 640px) {
  .lookup-row { display: grid; }
  .ticket-row { grid-template-columns: 1fr 1fr; }
  .lookup-row .field { max-width: none; }
}
</style>
