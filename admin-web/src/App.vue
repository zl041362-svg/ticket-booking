<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import AttractionAdmin from './views/AttractionAdmin.vue'
import CheckerAdmin from './views/CheckerAdmin.vue'
import CheckerDesk from './views/CheckerDesk.vue'
import ClosureAdmin from './views/ClosureAdmin.vue'
import OperationLogAdmin from './views/OperationLogAdmin.vue'
import OrderDesk from './views/OrderDesk.vue'
import RefundDesk from './views/RefundDesk.vue'
import ReportDesk from './views/ReportDesk.vue'
import SessionAdmin from './views/SessionAdmin.vue'
import TicketTypeAdmin from './views/TicketTypeAdmin.vue'
import { fetchSession, sessionRequestAddress } from './api/session-api.js'

const pages = [
  { key: 'sessions', label: '场次查询' },
  { key: 'orders', label: '订单查询' },
  { key: 'reports', label: '报表核对' },
  { key: 'refunds', label: '退票审核' },
  { key: 'checker', label: '核销台' },
  { key: 'attractions', label: '景点维护' },
  { key: 'session-admin', label: '场次与票额' },
  { key: 'closures', label: '闭园与跟进' },
  { key: 'ticket-types', label: '票种与价格' },
  { key: 'checkers', label: '核销员管理' },
  { key: 'logs', label: '操作日志' },
]
const activePage = ref('sessions')
const code = ref('DEMO-AM-001')
const session = ref(null)
const loading = ref(false)
const error = ref('')
const refreshedAt = ref(null)
/** 报表核对页转查订单：number 为待查订单号，nonce 保证同一订单号可重复触发查询。 */
const reportOrder = ref({ number: '', nonce: 0 })
let activeRequest

function openOrderFromReport(orderNumber) {
  reportOrder.value = { number: orderNumber, nonce: reportOrder.value.nonce + 1 }
  activePage.value = 'orders'
}

const date = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: 'long', day: 'numeric', weekday: 'short',
})
const time = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})
const clock = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})

const metrics = computed(() => {
  if (!session.value) return []
  const { capacity, available, reserved, sold } = session.value.quota
  return [
    { label: '可用余票', count: available, color: 'available' },
    { label: '预留', count: reserved, color: 'reserved' },
    { label: '已售', count: sold, color: 'sold' },
    { label: '场次总票额', count: capacity, color: 'capacity' },
  ]
})

async function load(requested, initial = false) {
  if (!/^[A-Z0-9][A-Z0-9-]{0,31}$/.test(requested)) {
    error.value = '请输入 1 至 32 位场次编号，使用字母、数字或连字符。'
    session.value = null
    return
  }
  if (session.value?.code !== requested) session.value = null
  const request = new AbortController()
  activeRequest = request
  const timer = setTimeout(() => request.abort(), 8000)
  loading.value = true
  error.value = ''

  try {
    session.value = await fetchSession(requested, request.signal)
    refreshedAt.value = new Date()
  } catch (problem) {
    if (initial && problem.status === 404) {
      code.value = ''
      error.value = ''
      return
    }
    error.value = request.signal.aborted
      ? `查询超时。请求地址为 ${sessionRequestAddress(requested)}。`
      : problem.message
  } finally {
    clearTimeout(timer)
    loading.value = false
  }
}

function search() {
  code.value = code.value.trim().toUpperCase()
  return load(code.value)
}

onMounted(() => load(code.value, true))
onUnmounted(() => activeRequest?.abort())
</script>

<template>
  <div class="workspace">
    <aside class="sidebar" aria-label="票务后台">
      <div class="brand">
        <span class="brand-mark" aria-hidden="true">山</span>
        <div><strong>景区票务</strong><span>管理后台</span></div>
      </div>
      <nav class="main-nav" aria-label="后台功能">
        <button v-for="page in pages" :key="page.key" class="nav-link"
          :aria-current="activePage === page.key ? 'page' : undefined"
          type="button" @click="activePage = page.key">
          <span class="nav-icon" aria-hidden="true"></span>{{ page.label }}
        </button>
      </nav>
    </aside>

    <main class="main">
      <div v-show="activePage === 'sessions'">
        <header class="page-header">
          <div>
            <h1>场次查询</h1>
            <p>查看场次时段和最新票额。</p>
          </div>
          <span class="zone">北京时间 <small>UTC+8</small></span>
        </header>

        <form class="search" @submit.prevent="search">
          <div class="field">
            <label for="session-code">场次编号</label>
            <input id="session-code" v-model="code" :disabled="loading" maxlength="32"
              spellcheck="false" autocomplete="off" />
          </div>
          <button type="submit" :disabled="loading">{{ loading ? '查询中…' : '查询场次' }}</button>
        </form>

        <div class="results" :aria-busy="loading">
          <p v-if="loading && !session" class="message" role="status">正在读取场次…</p>
          <p v-if="!loading && !error && !session" class="message">请输入场次编号查询。初次使用可前往「场次与票额」新建场次。</p>
          <div v-if="error" class="message error" role="alert">
            <strong>{{ session ? '刷新失败，显示上次读取的票额' : '未能加载场次' }}</strong>
            <p>{{ error }}</p>
            <button v-if="!session && code" type="button" class="secondary" @click="search">重试</button>
          </div>
          <template v-if="session">
            <section class="session" aria-labelledby="attraction">
              <div class="session-head">
                <div>
                  <span class="session-code">{{ session.code }}</span>
                  <h2 id="attraction">{{ session.attractionName }}</h2>
                  <p>{{ date.format(new Date(session.startsAt)) }}</p>
                </div>
                <button class="refresh" type="button" :disabled="loading" @click="load(session.code)">{{ loading ? '正在刷新…' : '刷新数据' }}</button>
              </div>
              <dl class="schedule">
                <div>
                  <dt>入园时段</dt>
                  <dd>{{ time.formatRange(new Date(session.startsAt), new Date(session.endsAt)) }}</dd>
                </div>
                <div><dt>停售时间</dt><dd>{{ date.format(new Date(session.salesCutoffAt)) }} {{ time.format(new Date(session.salesCutoffAt)) }}</dd></div>
              </dl>
            </section>

            <section class="inventory" aria-labelledby="quota-title">
              <div class="section-head">
                <h2 id="quota-title">票额概览</h2>
                <p>更新于 <time :datetime="refreshedAt.toISOString()">{{ clock.format(refreshedAt) }}</time></p>
              </div>
              <dl class="metrics">
                <div v-for="item in metrics" :key="item.label" class="metric" :class="item.color">
                  <dt>{{ item.label }}</dt>
                  <dd>{{ item.count }}<span>张</span></dd>
                </div>
              </dl>
            </section>
          </template>
        </div>
      </div>
      <OrderDesk v-show="activePage === 'orders'" :initial-order-number="reportOrder.number"
        :initial-order-nonce="reportOrder.nonce" />
      <ReportDesk v-show="activePage === 'reports'" @open-order="openOrderFromReport" />
      <RefundDesk v-if="activePage === 'refunds'" />
      <CheckerDesk v-if="activePage === 'checker'" />
      <AttractionAdmin v-if="activePage === 'attractions'" />
      <SessionAdmin v-if="activePage === 'session-admin'" />
      <ClosureAdmin v-if="activePage === 'closures'" @open-order="openOrderFromReport" />
      <TicketTypeAdmin v-if="activePage === 'ticket-types'" />
      <CheckerAdmin v-if="activePage === 'checkers'" />
      <OperationLogAdmin v-if="activePage === 'logs'" />
    </main>
  </div>
</template>
