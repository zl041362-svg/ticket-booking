<script setup>
import { reactive, ref, watch } from 'vue'
import AdminAccount from '../components/AdminAccount.vue'
import AdminError from '../components/AdminError.vue'
import { adminSession } from '../services/admin-session.js'
import { createTicketType, fetchTicketTypes, updateTicketType } from '../api/admin-api.js'
import { formatDateTime, formatMoney } from '../utils/admin-format.js'
import {
  fenToYuanInput, isCode, isNonBlank, isRequestId, newRequestId, parseYuanFen,
} from '../utils/admin-validate.js'

const sessionCode = ref('')
const data = ref(null)
const loading = ref(false)
const loadError = ref('')

const selectedCode = ref('')
const createForm = reactive({ code: '', name: '', price: '', policy: '' })
const createRequestId = ref(newRequestId('m21-tt'))
const creating = ref(false)
const createError = ref('')
const createResult = ref(null)

const editForm = reactive({ name: '', price: '', policy: '' })
const editRequestId = ref('')
const editing = ref(false)
const editError = ref('')
const editResult = ref(null)

const selectedType = () => data.value?.ticketTypes.find((type) => type.code === selectedCode.value)

async function load(requested = sessionCode.value) {
  if (loading.value) return
  const code = String(requested).trim().toUpperCase()
  sessionCode.value = code
  if (!isCode(code)) {
    data.value = null
    loadError.value = '场次编号需以大写字母或数字开头，只含大写字母、数字、连字符，最长 32 位。'
    return
  }
  loading.value = true
  loadError.value = ''
  try {
    data.value = await fetchTicketTypes(code)
    if (!selectedType()) {
      selectedCode.value = ''
      editForm.name = ''
      editForm.price = ''
      editForm.policy = ''
      editResult.value = null
    }
  } catch (error) {
    data.value = null
    loadError.value = error
  } finally {
    loading.value = false
  }
}

function selectType(type, keepResult = false) {
  selectedCode.value = type.code
  editForm.name = type.name
  editForm.price = fenToYuanInput(type.unitPriceFen)
  editForm.policy = ['FULL_REFUND_BEFORE_START', 'NO_REFUND'].includes(type.refundPolicyCode) ? type.refundPolicyCode : ''
  editRequestId.value = newRequestId('m21-tt-edit')
  if (!keepResult) {
    editError.value = ''
    editResult.value = null
  }
}

function createProblem() {
  if (!data.value) return '请先加载场次票种。'
  if (!isCode(createForm.code.trim().toUpperCase())) {
    return '票种编号需以大写字母或数字开头，只含大写字母、数字、连字符，最长 32 位。'
  }
  if (!isNonBlank(createForm.name, 1, 80)) return '票种名称必填，最多 80 个字符。'
  if (parseYuanFen(createForm.price) === null) {
    return '单价需为整数分（最多两位小数，不超过 21474836.47 元）。'
  }
  if (!isNonBlank(createForm.policy, 1, 255)) return '请选择退票策略。'
  if (!isRequestId(createRequestId.value.trim())) {
    return '请求标识需为 1–64 位字母、数字、下划线或连字符。'
  }
  return ''
}

async function submitCreate() {
  if (!adminSession.token || creating.value || !data.value) return
  createError.value = ''
  createResult.value = null
  const problem = createProblem()
  if (problem) {
    createError.value = problem
    return
  }
  creating.value = true
  try {
    const result = await createTicketType(data.value.sessionCode, {
      requestId: createRequestId.value.trim(),
      code: createForm.code.trim().toUpperCase(),
      name: createForm.name.trim(),
      unitPriceFen: parseYuanFen(createForm.price),
      refundPolicyCode: createForm.policy,
    }, adminSession.token)
    createResult.value = result
    createRequestId.value = newRequestId('m21-tt')
    createForm.code = ''
    createForm.name = ''
    createForm.price = ''
    await load(data.value.sessionCode)
  } catch (error) {
    createError.value = error
  } finally {
    creating.value = false
  }
}

function editProblem() {
  if (!selectedType()) return '请先选择要修改的票种。'
  if (!isNonBlank(editForm.name, 1, 80)) return '票种名称必填，最多 80 个字符。'
  if (parseYuanFen(editForm.price) === null) {
    return '单价需为整数分（最多两位小数，不超过 21474836.47 元）。'
  }
  if (!isNonBlank(editForm.policy, 1, 255)) return '请选择退票策略。'
  if (!isRequestId(editRequestId.value.trim())) {
    return '请求标识需为 1–64 位字母、数字、下划线或连字符。'
  }
  return ''
}

async function submitEdit() {
  if (!adminSession.token || editing.value || !selectedType()) return
  editError.value = ''
  const problem = editProblem()
  if (problem) {
    editError.value = problem
    return
  }
  editing.value = true
  try {
    const result = await updateTicketType(data.value.sessionCode, selectedCode.value, {
      requestId: editRequestId.value.trim(),
      name: editForm.name.trim(),
      unitPriceFen: parseYuanFen(editForm.price),
      refundPolicyCode: editForm.policy,
    }, adminSession.token)
    editResult.value = result
    await load(data.value.sessionCode)
    const live = data.value?.ticketTypes.find((type) => type.code === selectedCode.value)
    if (live) selectType(live, true)
  } catch (error) {
    editError.value = error
  } finally {
    editing.value = false
  }
}

watch(() => adminSession.token, (token) => {
  if (token && isCode(sessionCode.value)) load()
})
</script>

<template>
  <section aria-labelledby="ticket-types-title">
    <header class="page-header">
      <div>
        <h1 id="ticket-types-title">票种与价格</h1>
        <p>按场次维护票种名称、单价与退票条件。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <AdminAccount hint="票种维护需要管理员登录；查票额与票种使用公开的场次票种接口。" />

    <template v-if="adminSession.token">
      <p class="notice warn" role="note">
        新价格只作用于后续订单；已成交订单以订单快照为准，支付也按快照金额校验。
      </p>

      <div class="lookup-row">
        <div class="field">
          <label for="tt-session-code">场次编号</label>
          <input id="tt-session-code" v-model="sessionCode" maxlength="32" spellcheck="false"
            autocomplete="off" placeholder="如 M21-QL-AM-001" :disabled="loading" @keyup.enter="load()" />
        </div>
        <button type="button" :disabled="loading" @click="load()">
          {{ loading ? '读取中…' : '加载票种' }}
        </button>
      </div>

      <AdminError v-if="loadError" title="无法读取票种" :error="loadError" />

      <template v-if="data">
        <section class="panel" aria-labelledby="tt-current-title">
          <div class="panel-head">
            <div>
              <h2 id="tt-current-title">{{ data.sessionCode }} 的票种</h2>
              <p>票种挂在场次下，同一场次内编号唯一。</p>
            </div>
            <button class="secondary" type="button" :disabled="loading" @click="load(data.sessionCode)">刷新</button>
          </div>
          <dl class="metrics">
            <div class="metric available"><dt>可用余票</dt><dd>{{ data.quota.available }}<span>张</span></dd></div>
            <div class="metric reserved"><dt>预留</dt><dd>{{ data.quota.reserved }}<span>张</span></dd></div>
            <div class="metric sold"><dt>已售</dt><dd>{{ data.quota.sold }}<span>张</span></dd></div>
            <div class="metric capacity"><dt>场次总票额</dt><dd>{{ data.quota.capacity }}<span>张</span></dd></div>
          </dl>

          <p v-if="!data.ticketTypes.length" class="empty">该场次暂无票种。</p>
          <div v-else class="table-wrap">
            <table class="data-table">
              <thead>
                <tr><th>编号</th><th>名称</th><th>单价</th><th>退票条件</th><th>操作</th></tr>
              </thead>
              <tbody>
                <tr v-for="type in data.ticketTypes" :key="type.code">
                  <td><code>{{ type.code }}</code></td>
                  <td>{{ type.name }}</td>
                  <td>{{ formatMoney(type.unitPriceFen) }}</td>
                  <td>{{ type.refundRule }}</td>
                  <td>
                    <button class="secondary small" type="button" :disabled="editing"
                      @click="selectType(type)">修改</button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>

        <form class="panel" @submit.prevent="submitCreate">
          <div class="panel-head">
            <div>
              <h2>新建票种</h2>
              <p>单价以元填写，提交时精确换算为整数分；0 元票允许。</p>
            </div>
          </div>
          <div class="form-grid">
            <div class="field">
              <label for="new-tt-code">票种编号</label>
              <input id="new-tt-code" v-model="createForm.code" maxlength="32" spellcheck="false"
                autocomplete="off" placeholder="如 CHILD" :disabled="creating" required />
              <span class="form-hint">格式 [A-Z0-9][A-Z0-9-]{0,31}。</span>
            </div>
            <div class="field">
              <label for="new-tt-name">名称</label>
              <input id="new-tt-name" v-model="createForm.name" maxlength="80" placeholder="如 儿童票"
                :disabled="creating" required />
            </div>
            <div class="field">
              <label for="new-tt-price">单价（元）</label>
              <input id="new-tt-price" v-model="createForm.price" inputmode="decimal"
                autocomplete="off" placeholder="如 80.00" :disabled="creating" required />
              <span class="form-hint">
                最多两位小数；当前 {{ parseYuanFen(createForm.price) ?? '—' }} 分，上限 2147483647 分。
              </span>
            </div>
            <div class="field form-wide">
              <label for="new-tt-refund">退票条件</label>
              <select id="new-tt-refund" v-model="createForm.policy" :disabled="creating" required>
                <option disabled value="">请选择退票策略</option>
                <option value="FULL_REFUND_BEFORE_START">开场前且全部未核销可整单全额退</option>
                <option value="NO_REFUND">不可退</option>
              </select>
            </div>
            <div class="field form-wide">
              <label for="new-tt-request-id">请求标识</label>
              <div class="field-inline">
                <input id="new-tt-request-id" v-model="createRequestId" maxlength="64"
                  spellcheck="false" autocomplete="off" :disabled="creating" required />
                <button class="secondary" type="button" :disabled="creating"
                  @click="createRequestId = newRequestId('m21-tt')">换新标识</button>
              </div>
              <span class="form-hint">格式 [A-Za-z0-9_-]{1,64}；成功后自动换新标识。</span>
            </div>
          </div>

          <AdminError v-if="createError" title="新建失败" :error="createError" />

          <div v-if="createResult" class="notice success" role="status">
            <strong>{{ createResult.replayed ? '重放结果' : '票种已创建' }}</strong>
            <p v-if="createResult.replayed">
              这是首次结果，不反映之后的变更；本次没有重复创建票种，当前列表已重新读取。
            </p>
            <dl class="result-grid">
              <div><dt>场次 / 编号</dt><dd>{{ createResult.sessionCode }} / {{ createResult.code }}</dd></div>
              <div><dt>名称</dt><dd>{{ createResult.name }}</dd></div>
              <div><dt>单价</dt><dd>{{ formatMoney(createResult.unitPriceFen) }}</dd></div>
            </dl>
          </div>

          <div class="form-actions">
            <button type="submit" :disabled="creating">{{ creating ? '创建中…' : '新建票种' }}</button>
          </div>
        </form>

        <form v-if="selectedType()" class="panel" @submit.prevent="submitEdit">
          <div class="panel-head">
            <div>
              <h2>修改票种 {{ selectedCode }}</h2>
              <p>票种编号不可修改；名称、价格、退票条件三项一起提交。</p>
            </div>
            <button class="secondary" type="button" :disabled="editing"
              @click="selectedCode = ''; editError = ''; editResult = null">取消修改</button>
          </div>
          <div class="form-grid">
            <div class="field">
              <label for="edit-tt-name">名称</label>
              <input id="edit-tt-name" v-model="editForm.name" maxlength="80" :disabled="editing" required />
            </div>
            <div class="field">
              <label for="edit-tt-price">单价（元）</label>
              <input id="edit-tt-price" v-model="editForm.price" inputmode="decimal"
                :disabled="editing" required />
              <span class="form-hint">
                改价只影响之后的新订单；当前 {{ parseYuanFen(editForm.price) ?? '—' }} 分。
              </span>
            </div>
            <div class="field form-wide">
              <label for="edit-tt-refund">退票条件</label>
              <select id="edit-tt-refund" v-model="editForm.policy" :disabled="editing" required>
                <option disabled value="">请选择退票策略</option>
                <option value="FULL_REFUND_BEFORE_START">开场前且全部未核销可整单全额退</option>
                <option value="NO_REFUND">不可退</option>
              </select>
            </div>
            <div class="field form-wide">
              <label for="edit-tt-request-id">请求标识</label>
              <div class="field-inline">
                <input id="edit-tt-request-id" v-model="editRequestId" maxlength="64"
                  spellcheck="false" autocomplete="off" :disabled="editing" required />
                <button class="secondary" type="button" :disabled="editing"
                  @click="editRequestId = newRequestId('m21-tt-edit')">换新标识</button>
              </div>
            </div>
          </div>

          <AdminError v-if="editError" title="保存失败" :error="editError" />

          <div v-if="editResult" class="notice success" role="status">
            <strong>{{ editResult.replayed ? '重放结果' : '票种已更新' }}</strong>
            <p v-if="editResult.replayed">
              这是首次结果，不反映之后的变更；本次没有重复写入，表单与列表已重新读取当前状态。
            </p>
            <dl class="result-grid">
              <div><dt>编号</dt><dd>{{ editResult.code }}</dd></div>
              <div><dt>名称</dt><dd>{{ editResult.name }}</dd></div>
              <div><dt>单价</dt><dd>{{ formatMoney(editResult.unitPriceFen) }}</dd></div>
              <div><dt>更新时间</dt><dd>{{ formatDateTime(editResult.updatedAt) }}</dd></div>
            </dl>
          </div>

          <div class="form-actions">
            <button type="submit" :disabled="editing">{{ editing ? '保存中…' : '保存票种' }}</button>
          </div>
        </form>
      </template>
    </template>
  </section>
</template>

<style scoped>
.panel { margin-top: 18px; }
.form-wide { grid-column: 1 / -1; }
.field-inline { display: flex; gap: 10px; align-items: center; }
.field-inline input { flex: 1; }
.field-inline .secondary { margin: 0; }
.lookup-row { display: flex; gap: 12px; align-items: flex-end; margin-top: 16px; }
.lookup-row .field { max-width: 430px; }
.notice.warn { margin-top: 16px; }
.metrics { margin-bottom: 18px; }
.panel-head .secondary { margin: 0; }
.data-table button { margin: 0; }
@media (max-width: 640px) {
  .lookup-row { display: grid; }
  .lookup-row .field { max-width: none; }
}
</style>
