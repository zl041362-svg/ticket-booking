<script setup>
import { onMounted, reactive, ref, watch } from 'vue'
import AdminAccount from '../components/AdminAccount.vue'
import AdminError from '../components/AdminError.vue'
import { adminSession } from '../services/admin-session.js'
import { createChecker, fetchAttractions, fetchCheckers, replaceCheckerGrants } from '../api/admin-api.js'
import { formatDateTime } from '../utils/admin-format.js'
import {
  accountNamePattern, isRequestId, isTextWithin, newRequestId, textLength,
} from '../utils/admin-validate.js'

const attractions = ref([])
const attractionsError = ref('')
const checkers = ref([])
const checkersError = ref('')
const loading = ref(false)

const createForm = reactive({ username: '', password: '', grants: [] })
const createRequestId = ref(newRequestId('m21-checker'))
const creating = ref(false)
const createError = ref('')
const createResult = ref(null)

const grantUsername = ref('')
const grantSelection = ref([])
const grantReason = ref('')
const grantRequestId = ref(newRequestId('m21-grant'))
const granting = ref(false)
const grantError = ref('')
const grantResult = ref(null)

const nameOf = (code) => attractions.value.find((item) => item.code === code)?.name ?? code

function chooseChecker(username) {
  grantUsername.value = username
  const checker = checkers.value.find((item) => item.username === username)
  grantSelection.value = checker ? [...checker.attractionCodes] : []
  grantReason.value = ''
  grantRequestId.value = newRequestId('m21-grant')
  grantError.value = ''
  grantResult.value = null
}

async function load() {
  if (loading.value) return
  loading.value = true
  const [attractionResult, checkerResult] = await Promise.allSettled([fetchAttractions(), fetchCheckers(adminSession.token)])
  if (attractionResult.status === 'fulfilled') {
    attractions.value = attractionResult.value
    attractionsError.value = ''
  } else {
    attractionsError.value = attractionResult.reason
  }
  if (checkerResult.status === 'fulfilled') {
    checkers.value = checkerResult.value
    checkersError.value = ''
    const stillThere = checkers.value.some((item) => item.username === grantUsername.value)
    if (stillThere) {
      const checker = checkers.value.find((item) => item.username === grantUsername.value)
      grantSelection.value = [...checker.attractionCodes]
    } else if (checkers.value.length) {
      chooseChecker(checkers.value[0].username)
    } else {
      grantUsername.value = ''
      grantSelection.value = []
    }
  } else {
    checkersError.value = checkerResult.reason
  }
  loading.value = false
}

function createProblem() {
  const username = createForm.username.trim().toLowerCase()
  if (!accountNamePattern.test(username)) {
    return '用户名需为 4–24 位字母、数字或下划线（提交时转为小写）。'
  }
  if (textLength(createForm.password) < 8 || textLength(createForm.password) > 128) {
    return '口令长度需为 8–128 个字符。'
  }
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
    const result = await createChecker({
      requestId: createRequestId.value.trim(),
      username: createForm.username.trim().toLowerCase(),
      password: createForm.password,
      attractionCodes: [...createForm.grants],
    }, adminSession.token)
    createResult.value = result
    createForm.username = ''
    createForm.password = ''
    createForm.grants = []
    createRequestId.value = newRequestId('m21-checker')
    await load()
  } catch (error) {
    createError.value = error
  } finally {
    creating.value = false
  }
}

function grantProblem() {
  if (!grantUsername.value.trim()) return '请选择要替换授权的核销员。'
  if (!isTextWithin(grantReason.value, 255)) return '授权原因最多 255 个字符。'
  if (!isRequestId(grantRequestId.value.trim())) {
    return '请求标识需为 1–64 位字母、数字、下划线或连字符。'
  }
  return ''
}

async function submitGrant() {
  if (!adminSession.token || granting.value) return
  grantError.value = ''
  grantResult.value = null
  const problem = grantProblem()
  if (problem) {
    grantError.value = problem
    return
  }
  granting.value = true
  try {
    const payload = {
      requestId: grantRequestId.value.trim(),
      attractionCodes: [...grantSelection.value],
    }
    if (grantReason.value.trim()) payload.reason = grantReason.value.trim()
    const result = await replaceCheckerGrants(grantUsername.value.trim(), payload, adminSession.token)
    grantResult.value = result
    grantRequestId.value = newRequestId('m21-grant')
    await load()
  } catch (error) {
    grantError.value = error
  } finally {
    granting.value = false
  }
}

watch(() => adminSession.token, (token) => {
  if (token) load()
})

onMounted(() => {
  if (adminSession.token) load()
})
</script>

<template>
  <section aria-labelledby="checkers-title">
    <header class="page-header">
      <div>
        <h1 id="checkers-title">核销员管理</h1>
        <p>创建核销员账号并授权景点；授权集合以整组替换的方式保存。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <AdminAccount hint="核销员账号与授权维护需要管理员登录。" />

    <template v-if="adminSession.token">
      <div class="panel-actions">
        <button class="secondary" type="button" :disabled="loading" @click="load">
          {{ loading ? '正在刷新…' : '刷新数据' }}
        </button>
      </div>

      <AdminError v-if="attractionsError" title="景点列表读取失败" :error="attractionsError" />

      <form class="panel" @submit.prevent="submitCreate">
        <div class="panel-head">
          <div>
            <h2>创建核销员</h2>
            <p>账号、口令与景点授权在同一事务内提交；响应不包含口令。</p>
          </div>
        </div>

        <div class="form-grid">
          <div class="field">
            <label for="checker-username">核销员账号</label>
            <input id="checker-username" v-model="createForm.username" maxlength="24" spellcheck="false"
              autocomplete="off" autocapitalize="off" placeholder="4–24 位字母、数字、下划线"
              :disabled="creating" required />
            <span class="form-hint">提交时按小写账号创建。</span>
          </div>
          <div class="field">
            <label for="checker-password">口令</label>
            <input id="checker-password" v-model="createForm.password" type="password" maxlength="128"
              autocomplete="new-password" spellcheck="false" placeholder="8–128 个字符"
              :disabled="creating" required />
            <span class="form-hint">口令只随本次请求提交，不写入日志、不保存在浏览器。</span>
          </div>
          <div class="field form-wide">
            <span class="group-label">授权景点（可暂不授权）</span>
            <p v-if="!attractions.length" class="empty">暂无可选景点。</p>
            <div v-else class="check-grid">
              <label v-for="item in attractions" :key="item.code" class="check-option">
                <input v-model="createForm.grants" type="checkbox" :value="item.code" :disabled="creating" />
                <span>{{ item.name }} <code>{{ item.code }}</code></span>
              </label>
            </div>
          </div>
          <div class="field form-wide">
            <label for="checker-request-id">请求标识</label>
            <div class="field-inline">
              <input id="checker-request-id" v-model="createRequestId" maxlength="64"
                spellcheck="false" autocomplete="off" :disabled="creating" required />
              <button class="secondary" type="button" :disabled="creating"
                @click="createRequestId = newRequestId('m21-checker')">换新标识</button>
            </div>
            <span class="form-hint">格式 [A-Za-z0-9_-]{1,64}；成功后自动换新标识。</span>
          </div>
        </div>

        <AdminError v-if="createError" title="创建失败" :error="createError" />

        <div v-if="createResult" class="notice success" role="status">
          <strong>{{ createResult.replayed ? '重放结果' : '核销员已创建' }}</strong>
          <p v-if="createResult.replayed">
            这是首次结果，不反映之后的变更；本次没有重复创建账号或授权，列表已重新读取。
          </p>
          <dl class="result-grid">
            <div><dt>账号</dt><dd>{{ createResult.username }}</dd></div>
            <div><dt>角色</dt><dd>{{ createResult.role }}</dd></div>
            <div><dt>授权景点</dt><dd>{{ createResult.attractionCodes.length ? createResult.attractionCodes.join('、') : '未授权' }}</dd></div>
            <div><dt>创建时间</dt><dd>{{ formatDateTime(createResult.createdAt) }}</dd></div>
          </dl>
        </div>

        <div class="form-actions">
          <button type="submit" :disabled="creating">{{ creating ? '创建中…' : '创建核销员' }}</button>
        </div>
      </form>

      <section class="panel" aria-labelledby="checker-list-title">
        <div class="panel-head">
          <div>
            <h2 id="checker-list-title">核销员列表</h2>
            <p>按用户名升序，显示当前授权景点。</p>
          </div>
        </div>

        <AdminError v-if="checkersError" title="无法读取核销员列表" :error="checkersError">
          <button class="secondary" type="button" :disabled="loading" @click="load">重试</button>
        </AdminError>

        <p v-else-if="loading && !checkers.length" class="empty" role="status">正在读取核销员…</p>
        <p v-else-if="!checkers.length" class="empty">暂无核销员账号。</p>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead><tr><th>账号</th><th>授权景点</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="checker in checkers" :key="checker.username">
                <td><code>{{ checker.username }}</code></td>
                <td>
                  <span v-if="!checker.attractionCodes.length" class="muted">未授权</span>
                  <ul v-else class="tag-list">
                    <li v-for="code in checker.attractionCodes" :key="code" class="tag">
                      {{ nameOf(code) }} <code>{{ code }}</code>
                    </li>
                  </ul>
                </td>
                <td>
                  <button class="secondary small" type="button" :disabled="granting"
                    @click="chooseChecker(checker.username)">替换授权</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <form class="panel" @submit.prevent="submitGrant">
        <div class="panel-head">
          <div>
            <h2>替换授权景点</h2>
            <p>请求中的集合即最终授权集合；空集合表示撤销全部授权。</p>
          </div>
        </div>

        <div class="form-grid">
          <div class="field">
            <label for="grant-checker">核销员账号</label>
            <select id="grant-checker" v-model="grantUsername" :disabled="granting || !checkers.length"
              @change="chooseChecker(grantUsername)">
              <option value="" disabled>请选择核销员</option>
              <option v-for="checker in checkers" :key="checker.username" :value="checker.username">
                {{ checker.username }}
              </option>
            </select>
          </div>
          <div class="field">
            <label for="grant-reason">授权原因（可选）</label>
            <input id="grant-reason" v-model="grantReason" maxlength="255"
              placeholder="如 M2.1 验收：扩大授权范围" :disabled="granting" />
            <span class="form-hint">最多 255 个字符，写入操作日志。</span>
          </div>
          <div class="field form-wide">
            <span class="group-label">授权景点集合</span>
            <div class="check-grid">
              <label v-for="item in attractions" :key="item.code" class="check-option">
                <input v-model="grantSelection" type="checkbox" :value="item.code"
                  :disabled="granting || !grantUsername" />
                <span>{{ item.name }} <code>{{ item.code }}</code></span>
              </label>
            </div>
          </div>
          <div class="field form-wide">
            <label for="grant-request-id">请求标识</label>
            <div class="field-inline">
              <input id="grant-request-id" v-model="grantRequestId" maxlength="64"
                spellcheck="false" autocomplete="off" :disabled="granting" required />
              <button class="secondary" type="button" :disabled="granting"
                @click="grantRequestId = newRequestId('m21-grant')">换新标识</button>
            </div>
          </div>
        </div>

        <AdminError v-if="grantError" title="授权保存失败" :error="grantError" />

        <div v-if="grantResult" class="notice success" role="status">
          <strong>{{ grantResult.changed ? '授权已替换' : '授权集合未变化' }}</strong>
          <p v-if="grantResult.replayed">
            这是首次结果，不反映之后的变更；本次没有重复写入，授权列表已重新读取。
          </p>
          <dl class="result-grid">
            <div><dt>账号</dt><dd>{{ grantResult.username }}</dd></div>
            <div><dt>授权景点</dt><dd>{{ grantResult.attractionCodes.length ? grantResult.attractionCodes.join('、') : '未授权' }}</dd></div>
            <div><dt>集合是否变化</dt><dd>{{ grantResult.changed ? '是' : '否' }}</dd></div>
            <div><dt>更新时间</dt><dd>{{ formatDateTime(grantResult.updatedAt) }}</dd></div>
          </dl>
        </div>

        <div class="form-actions">
          <button type="submit" :disabled="granting || !grantUsername">
            {{ granting ? '保存中…' : '保存授权' }}
          </button>
        </div>
      </form>
    </template>
  </section>
</template>

<style scoped>
.panel { margin-top: 18px; }
.panel + .panel { margin-top: 18px; }
.form-wide { grid-column: 1 / -1; }
.field-inline { display: flex; gap: 10px; align-items: center; }
.field-inline input { flex: 1; }
.field-inline .secondary { margin: 0; }
.panel-actions { display: flex; justify-content: flex-end; margin-top: 14px; }
.panel-actions .secondary { margin: 0; }
.group-label { font-size: 14px; color: #365146; font-weight: 650; }
.check-grid { display: flex; flex-wrap: wrap; gap: 10px 20px; padding: 12px 14px; border: 1px solid #dce6df; border-radius: 10px; background: #f7faf7; }
.check-option { display: inline-flex; align-items: center; gap: 7px; font-size: 14px; color: #2c3f34; font-weight: 500; }
.check-option input { width: 16px; min-height: 16px; margin: 0; }
.check-option code { color: #4e6558; font-size: 12px; }
.tag-list { list-style: none; margin: 0; padding: 0; display: flex; flex-wrap: wrap; gap: 6px; }
.tag { background: #eef5dc; border: 1px solid #d5e3bd; border-radius: 6px; padding: 2px 7px; font-size: 13px; }
.tag code { color: #4e6558; font-size: 12px; margin-left: 4px; }
.muted { color: #4e6558; }
@media (max-width: 640px) {
  .form-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
