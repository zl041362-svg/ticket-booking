<script setup>
import { onMounted, reactive, ref, watch } from 'vue'
import AdminAccount from '../components/AdminAccount.vue'
import AdminError from '../components/AdminError.vue'
import { adminSession } from '../services/admin-session.js'
import { fetchOperationLogs } from '../api/admin-api.js'
import { formatDateTime, formatJson } from '../utils/admin-format.js'
import { beijingIsoFromLocal, parseCount } from '../utils/admin-validate.js'

const actionLabels = {
  ATTRACTION_CREATED: '新建景点',
  ATTRACTION_UPDATED: '景点更新',
  SESSION_CREATED: '新建场次',
  SESSION_BATCH_CREATED: '发起批量排期',
  SESSION_BATCH_ITEM: '排期项处理结果',
  SESSION_QUOTA_ADJUSTED: '票额调整',
  TICKET_TYPE_CREATED: '新建票种',
  TICKET_TYPE_UPDATED: '修改票种',
  CHECKER_CREATED: '创建核销员',
  CHECKER_GRANTS_REPLACED: '替换授权',
}
const entityTypeLabels = {
  ATTRACTION: '景点',
  VISIT_SESSION: '场次',
  SESSION_BATCH: '排期批次',
  TICKET_TYPE: '票种',
  CHECKER_ACCOUNT: '核销员',
}

const filters = reactive({
  entityType: '', entityRef: '', attractionCode: '', actor: '', from: '', to: '', limit: '50',
})
const offset = ref(0)
const items = ref([])
const total = ref(0)
const loading = ref(false)
const error = ref('')
const loaded = ref(false)
const pageLimit = ref(50)

function buildQuery() {
  const limit = parseCount(filters.limit, 1, 200)
  if (limit === null) return { error: '每页条数需为 1–200 的整数。' }

  let from
  let to
  if (filters.from) {
    from = beijingIsoFromLocal(filters.from)
    if (!from) return { error: '开始时间格式无效，请重新选择。' }
  }
  if (filters.to) {
    to = beijingIsoFromLocal(filters.to)
    if (!to) return { error: '结束时间格式无效，请重新选择。' }
  }
  if (from && to && Date.parse(from) >= Date.parse(to)) {
    return { error: '查询时间范围无效：开始时间必须早于结束时间。' }
  }

  pageLimit.value = limit
  return {
    query: {
      entityType: filters.entityType || undefined,
      entityRef: filters.entityRef.trim() || undefined,
      attractionCode: filters.attractionCode.trim().toUpperCase() || undefined,
      actor: filters.actor.trim() || undefined,
      from,
      to,
      limit: String(limit),
      offset: String(offset.value),
    },
  }
}

async function search(resetOffset = false) {
  if (!adminSession.token || loading.value) return
  if (resetOffset) offset.value = 0
  error.value = ''
  const { query, error: problem } = buildQuery()
  if (problem) {
    error.value = problem
    return
  }
  loading.value = true
  try {
    const data = await fetchOperationLogs(query, adminSession.token)
    items.value = data.items
    total.value = data.total
    loaded.value = true
  } catch (problem) {
    error.value = problem
  } finally {
    loading.value = false
  }
}

function changeOffset(delta) {
  const next = offset.value + delta
  if (next < 0) return
  offset.value = next
  search()
}

function resetFilters() {
  filters.entityType = ''
  filters.entityRef = ''
  filters.attractionCode = ''
  filters.actor = ''
  filters.from = ''
  filters.to = ''
  filters.limit = '50'
  offset.value = 0
  search()
}

watch(() => adminSession.token, (token) => {
  if (token) search()
})

onMounted(() => {
  if (adminSession.token) search()
})
</script>

<template>
  <section aria-labelledby="logs-title">
    <header class="page-header">
      <div>
        <h1 id="logs-title">操作日志</h1>
        <p>按实体与时间审计管理写操作，固定按发生时间倒序。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <AdminAccount hint="操作日志查询需要管理员登录。" />

    <template v-if="adminSession.token">
      <form class="panel filters" @submit.prevent="search(true)">
        <div class="form-grid">
          <div class="field">
            <label for="log-entity-type">实体类型</label>
            <select id="log-entity-type" v-model="filters.entityType" :disabled="loading">
              <option value="">全部</option>
              <option value="ATTRACTION">景点</option>
              <option value="VISIT_SESSION">场次</option>
              <option value="SESSION_BATCH">排期批次</option>
              <option value="TICKET_TYPE">票种</option>
              <option value="CHECKER_ACCOUNT">核销员</option>
            </select>
          </div>
          <div class="field">
            <label for="log-entity-ref">实体业务键</label>
            <input id="log-entity-ref" v-model="filters.entityRef" maxlength="96" spellcheck="false"
              autocomplete="off" placeholder="如 M21-QL-PM-002 或 场次/票种" :disabled="loading" />
          </div>
          <div class="field">
            <label for="log-attraction">景点编号</label>
            <input id="log-attraction" v-model="filters.attractionCode" maxlength="32" spellcheck="false"
              autocomplete="off" placeholder="如 QINGLAN" :disabled="loading" />
          </div>
          <div class="field">
            <label for="log-actor">操作者</label>
            <input id="log-actor" v-model="filters.actor" maxlength="24" spellcheck="false"
              autocomplete="off" placeholder="管理员用户名，精确匹配" :disabled="loading" />
          </div>
          <div class="field">
            <label for="log-from">开始时间（含）</label>
            <input id="log-from" v-model="filters.from" type="datetime-local" :disabled="loading" />
          </div>
          <div class="field">
            <label for="log-to">结束时间（不含）</label>
            <input id="log-to" v-model="filters.to" type="datetime-local" :disabled="loading" />
          </div>
          <div class="field">
            <label for="log-limit">每页条数</label>
            <input id="log-limit" v-model="filters.limit" inputmode="numeric"
              autocomplete="off" placeholder="1–200，默认 50" :disabled="loading" />
          </div>
        </div>

        <AdminError v-if="error" title="查询失败" :error="error" />

        <div class="form-actions">
          <button type="submit" :disabled="loading">{{ loading ? '查询中…' : '查询日志' }}</button>
          <button class="secondary" type="button" :disabled="loading" @click="resetFilters">重置条件</button>
        </div>
      </form>

      <section class="panel" aria-labelledby="log-results-title">
        <div class="panel-head">
          <div>
            <h2 id="log-results-title">查询结果</h2>
            <p v-if="loaded">
              共 {{ total }} 条，当前显示第 {{ offset + 1 }}–{{ offset + items.length }} 条。
            </p>
            <p v-else>尚未查询。</p>
          </div>
          <button class="secondary" type="button" :disabled="loading" @click="search()">刷新</button>
        </div>

        <p v-if="loading && !items.length" class="empty" role="status">正在读取操作日志…</p>
        <p v-else-if="loaded && !items.length" class="empty">没有符合条件的操作日志。</p>
        <div v-else-if="items.length" class="table-wrap">
          <table class="data-table log-table">
            <thead>
              <tr><th>时间</th><th>操作者</th><th>动作</th><th>对象</th><th>原因</th><th>前后值</th></tr>
            </thead>
            <tbody>
              <tr v-for="log in items" :key="log.id">
                <td class="nowrap">{{ formatDateTime(log.occurredAt) }}</td>
                <td>
                  <div>{{ log.actor?.username ?? '—' }}</div>
                  <small class="muted">{{ log.actor?.role ?? '' }}</small>
                </td>
                <td>
                  <span class="action-badge">{{ actionLabels[log.action] ?? log.action }}</span>
                  <div><small class="muted">{{ log.action }}</small></div>
                </td>
                <td>
                  <div>{{ entityTypeLabels[log.entityType] ?? log.entityType }}</div>
                  <code>{{ log.entityRef }}</code>
                  <div v-if="log.attractionCode"><small class="muted">景点 {{ log.attractionCode }}</small></div>
                  <div><small class="muted">请求 {{ log.requestId }}</small></div>
                </td>
                <td>{{ log.reason || '—' }}</td>
                <td>
                  <div class="log-pair">
                    <div>
                      <span class="log-label">前</span>
                      <pre>{{ formatJson(log.before) }}</pre>
                    </div>
                    <div>
                      <span class="log-label">后</span>
                      <pre>{{ formatJson(log.after) }}</pre>
                    </div>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="loaded" class="pager">
          <button class="secondary" type="button" :disabled="loading || offset === 0"
            @click="changeOffset(-pageLimit)">上一页</button>
          <span>每页 {{ pageLimit }} 条</span>
          <button class="secondary" type="button" :disabled="loading || offset + pageLimit >= total"
            @click="changeOffset(pageLimit)">下一页</button>
        </div>
      </section>
    </template>
  </section>
</template>

<style scoped>
.panel { margin-top: 18px; }
.form-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.panel-head .secondary { margin: 0; }
.form-actions { margin-top: 16px; }
.log-table { min-width: 1050px; }
.nowrap { white-space: nowrap; }
.muted { color: #4e6558; }
.action-badge {
  display: inline-block; background: #eef5dc; border: 1px solid #d5e3bd; border-radius: 6px;
  padding: 2px 7px; font-size: 13px; font-weight: 650; white-space: nowrap;
}
.log-pair { display: grid; gap: 6px; }
.log-label { display: inline-block; color: #4e6558; font-size: 12px; margin-right: 5px; }
.log-pair pre {
  margin: 2px 0 0; padding: 6px 8px; background: #f4f7f4; border-radius: 6px;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px;
  white-space: pre-wrap; overflow-wrap: anywhere; max-height: 150px; overflow: auto; max-width: 340px;
}
.pager { display: flex; align-items: center; justify-content: flex-end; gap: 12px; margin-top: 16px; color: #4e6558; font-size: 14px; }
.pager .secondary { margin: 0; }
@media (max-width: 860px) {
  .form-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 560px) {
  .form-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
