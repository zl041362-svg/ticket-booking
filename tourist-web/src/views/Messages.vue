<script setup>
import { ref, onScopeDispose } from 'vue'
import { go, params, useApi, when, notify, viewer } from '../client.js'
import { validMessage, validMessagePage } from '../../../shared/messages.mjs'

const rows = ref([]), detail = ref(null), cursor = ref(null), unread = ref(0)
const busy = ref(false), error = ref('')
const api = useApi()
let serial = 0
onScopeDispose(() => ++serial)

async function load(append = false) {
  const run = ++serial
  const account = viewer.value
  busy.value = true
  error.value = ''
  if (!append) { rows.value = []; cursor.value = null; detail.value = null }
  try {
    const result = await api('/me/messages?' + params({limit:10,cursor:cursor.value}))
    if (run !== serial || account !== viewer.value) return
    if (!validMessagePage(result)) throw new Error('消息数据异常')
    rows.value.push(...result.items)
    unread.value = result.unreadCount
    cursor.value = result.nextCursor
  } catch (e) { if (run === serial) error.value = e.message }
  finally { if (run === serial) busy.value = false }
}

async function open(item, mark = false) {
  if (busy.value || !viewer.value) return
  const run = ++serial
  const account = viewer.value
  busy.value = true
  error.value = ''
  try {
    const result = await api('/me/messages/' + item.id + (mark ? '/read' : ''), undefined, true, mark ? 'PUT' : 'GET')
    if (run !== serial || account !== viewer.value) return
    if (!validMessage(result) || result.id !== item.id) throw new Error('消息数据异常')
    detail.value = result
    rows.value = rows.value.map(row => row.id === result.id ? result : row)
    if (mark) {
      const status = await api('/me/messages?limit=1')
      if (run !== serial || account !== viewer.value) return
      if (!validMessagePage(status)) throw new Error('未读状态异常')
      unread.value = status.unreadCount
      notify('messages')
      window.dispatchEvent(new Event('messages-updated'))
    }
  } catch (e) { if (run === serial) error.value = e.message }
  finally { if (run === serial) busy.value = false }
}

function openOrder() {
  if (!detail.value || !viewer.value) return
  go((detail.value.target === 'TICKET' ? '/ticket/' : '/order/') + detail.value.orderNo)
}

load()
</script>

<template>
  <section class="stack list">
    <div class="line"><h1>站内消息 <small>未读 {{ unread }}</small></h1><button class="outline" @click="load()">刷新</button></div>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <article v-if="detail" class="card stack message-detail">
      <div class="line"><h2>{{ detail.title }}</h2><button class="outline" @click="detail=null">返回列表</button></div>
      <p>{{ when(detail.createdAt) }}</p>
      <p>{{ detail.content }}</p>
      <p>订单号 {{ detail.orderNo }}</p>
      <div class="line">
        <button v-if="!detail.readAt" :disabled="busy" class="outline" @click="open(detail,true)">标记已读</button>
        <small v-else>已读</small>
        <button class="primary" @click="openOrder">{{ detail.target==='TICKET' ? '查看电子票' : '查看订单' }}</button>
      </div>
    </article>
    <article v-else v-for="item in rows" :key="item.id" class="card stack message-row">
      <div class="line"><h2>{{ item.title }}</h2><span v-if="!item.readAt" class="pill">未读</span></div>
      <p>{{ when(item.createdAt) }}</p><p>{{ item.content }}</p>
      <button :disabled="busy" class="outline" @click="open(item)">查看消息</button>
    </article>
    <p v-if="busy" role="status">正在读取消息…</p>
    <p v-else-if="!detail && !rows.length && !error" class="empty">暂无消息</p>
    <button v-if="cursor && !detail" :disabled="busy" @click="load(true)">加载更多</button>
  </section>
</template>
