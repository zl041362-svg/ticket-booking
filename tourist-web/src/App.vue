<script setup>
import { computed, ref, shallowRef, watch } from 'vue'
import Home from './views/Home.vue'
import Attraction from './views/Attraction.vue'
import Login from './views/Login.vue'
import Orders from './views/Orders.vue'
import Order from './views/Order.vue'
import Messages from './views/Messages.vue'
import { viewer, api, sessionChanged, endSession, message, now, go } from './client.js'
import { validMessagePage } from '../../shared/messages.mjs'

const routes = { home:Home, attraction:Attraction, confirm:Attraction, login:Login, orders:Orders,
  tickets:Orders, order:Order, ticket:Order, messages:Messages }
const route = shallowRef({})
const verifying = ref(true)
const failure = ref('')
let serial = 0
const unread = ref(null)
let badgeSerial = 0
async function refreshUnread() {
  const user = viewer.value, run = ++badgeSerial
  if (!user || document.hidden) { unread.value = null; return }
  try {
    const data = await api('/me/messages?limit=1')
    if (run === badgeSerial && user === viewer.value && validMessagePage(data)) unread.value = data.unreadCount
  } catch { if (run === badgeSerial) unread.value = null }
}
const current = computed(() => routes[route.value.name])
const privatePage = () => !['home','attraction','login'].includes(route.value.name)
function readRoute() {
  const [path,query] = location.hash.slice(1).split('?')
  const match = /^\/(?:(orders|tickets|login|confirm|messages)|(attraction|order|ticket)\/([A-Z0-9-]{1,80}))?$/.exec(path || '/')
  if (!match) { history.replaceState(null,'','#/'); return {name:'home',query:{}} }
  return { name:match[1] || match[2] || 'home', id:match[3], query:Object.fromEntries(new URLSearchParams(query)) }
}
async function activate() {
  const run = ++serial
  verifying.value = true
  failure.value = ''
  route.value = readRoute()
  if (document.hidden) return
  if (route.value.name === 'ticket' && navigator.onLine === false) {
    failure.value = '网络已断开，恢复连接后重新核对电子票。'
    verifying.value = false
    return
  }
  if (viewer.value && route.value.name === 'login') {
    go('/orders',true)
    return
  }
  if (viewer.value) {
    try { await api('/orders?statusGroup=ALL&limit=1') }
    catch (e) { if (run === serial && viewer.value && privatePage()) failure.value = e.message }
  }
  if (run !== serial) return
  if (!viewer.value && privatePage()) {
    const dest = route.value.name === 'confirm' ? '/confirm' : route.value.name === 'messages' ? '/messages' :
      ['ticket','tickets'].includes(route.value.name) ? '/tickets' : '/orders'
    go('/login?to=' + dest.slice(1), true)
    return
  }
  verifying.value = false
  refreshUnread()
  window.scrollTo(0,0)
}
function mask() { ++serial; verifying.value = true }
function logout() {
  const request = api('/auth/logout',{}).catch(() => { message.value = '本机已退出，网络异常，服务端会话可能仍有效' })
  endSession('已退出登录')
  go('/',true)
  return request
}
watch(viewer, (user, previous) => {
  ++badgeSerial
  unread.value = null
  if (!user || (previous && previous.token !== user.token)) {
    mask()
    queueMicrotask(activate)
  }
}, {flush:'sync'})
watch(now, t => { if (viewer.value && Date.parse(viewer.value.expiresAt) <= t) endSession('登录已过期，请重新登录') })
history.scrollRestoration = 'manual'
window.addEventListener('hashchange',activate)
window.addEventListener('pagehide',mask)
window.addEventListener('pageshow', e => { if (e.persisted) activate() })
document.addEventListener('visibilitychange', () => document.hidden ? mask() : activate())
window.addEventListener('offline', () => {
  if (route.value.name === 'ticket') activate()
})
window.addEventListener('online', () => {
  if (route.value.name === 'ticket') activate()
})
window.addEventListener('storage', e => {
  if (e.key !== 'tourist-event' || !viewer.value || !e.newValue) return
  let event
  try { event = JSON.parse(e.newValue) } catch { return }
  if (event.type === 'logout' && event.id === viewer.value.id) sessionChanged(null)
  if (event.type === 'update' && privatePage()) activate()
  if (event.type === 'messages') refreshUnread()
})
window.addEventListener('messages-updated', refreshUnread)
setInterval(refreshUnread, 30000)
activate()
</script>
<template>
  <header><div class="wrap bar">
    <a class="brand" href="#/"><svg width="36" height="36" viewBox="0 0 40 40" aria-hidden="true"><rect width="40" height="40" rx="13" fill="#09675d"/><circle cx="27" cy="12" r="4" fill="#ffd498"/><path d="M6 28 16 12 26 28M19 28l7-9 8 9Z" fill="none" stroke="white" stroke-width="2.6" stroke-linejoin="round"/></svg>山水行</a>
    <nav><a href="#/" :class="{active:['home','attraction','confirm'].includes(route.name)}">景点门票</a>
      <a href="#/orders" :class="{active:['orders','order'].includes(route.name)}">我的订单</a>
      <a href="#/tickets" :class="{active:['tickets','ticket'].includes(route.name)}">我的电子票</a>
      <a href="#/messages" :class="{active:route.name==='messages'}">消息<span v-if="!verifying && viewer && unread">（{{ unread }}）</span></a></nav>
    <div class="account" v-if="!verifying && viewer"><span>{{viewer.username}}</span><button @click="logout">退出登录</button></div>
    <a v-else-if="!verifying" class="button" href="#/login">登录 / 注册</a>
  </div></header>
  <main class="wrap">
    <div v-if="message" class="notice" role="status">{{message}} <button @click="message=''">知道了</button></div>
    <p v-if="verifying" class="empty">正在核对最新信息…</p>
    <div v-else-if="failure" class="empty">{{failure}} <button @click="activate">重试</button></div>
    <component v-else :is="current" :key="route.name+':'+route.id" :route="route"/>
  </main>
  <footer class="wrap">山水行 · 景点门票预订　 /　北京时间　 /　演示环境，仅模拟交易</footer>
</template>
