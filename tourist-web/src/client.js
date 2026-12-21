import { ref, shallowRef, onScopeDispose } from 'vue'
import { beijingDateTime, parseInstant } from '../../shared/time.mjs'

export { money } from '../../shared/booking.mjs'
export const when = beijingDateTime
export const time = value => when(value).slice(11)
export const states = {
  PENDING_PAYMENT:'待支付', PAID:'已支付', CLOSED:'已关闭', REFUND_REVIEWING:'退票审核中',
  REFUNDING:'退款中', REFUNDED:'已退款'
}
export const groups = { ALL:'全部', PENDING_PAYMENT:'待支付', PAID:'已支付',
  REFUND_PROCESSING:'退票处理中', REFUNDED:'已退款', CLOSED:'已关闭' }

const sessionKey = 'tourist-v1'
export function stored(key) {
  try { return JSON.parse(sessionStorage.getItem(key)) } catch { return null }
}
export function save(key, data) {
  if (data == null) sessionStorage.removeItem(key)
  else sessionStorage.setItem(key, JSON.stringify(data))
}
export function requestId() {
  return 'web-' + Array.from(crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2,'0')).join('')
}
export const viewer = shallowRef(stored(sessionKey))
export const message = ref('')
let serverAnchor = Date.now()
let serverTick = performance.now()
export const now = ref(Date.now())
export const serverNow = () => serverAnchor + performance.now() - serverTick
setInterval(() => { now.value = serverNow() }, 250)
export function sessionChanged(data) {
  save(sessionKey, data)
  viewer.value = data
}
export function go(path, replace = false) {
  if (replace) location.replace('#' + path)
  else location.hash = path
}
export function notify(type) {
  try { localStorage.setItem('tourist-event', JSON.stringify({ type, id:viewer.value?.id, nonce:requestId() })) } catch {}
}
export function endSession(reason) {
  notify('logout')
  sessionChanged(null)
  message.value = reason
}
export function params(values) {
  const search = new URLSearchParams()
  for (const [k,v] of Object.entries(values)) if (v != null && v !== '') search.set(k,v)
  return search.toString()
}
export function useApi() {
  const controller = new AbortController()
  onScopeDispose(() => controller.abort())
  return (path, body, auth = true, method) => api(path, body, auth, controller.signal, method)
}
export async function api(path, body, auth = true, signal, method = body ? 'POST' : 'GET') {
  const user = viewer.value
  if (auth && !user) throw new Error('请先登录')
  const request = new AbortController()
  const cancel = () => request.abort()
  signal?.addEventListener('abort', cancel)
  const timer = setTimeout(cancel, 12000)
  try {
    if (signal?.aborted) throw new Error('页面已切换')
    const res = await fetch('/api/v1' + path, {
      method, cache:'no-store', signal:request.signal,
      headers:{ ...(body && {'Content-Type':'application/json'}), ...(auth && { Authorization:'Bearer ' + user.token }) },
      body:body ? JSON.stringify(body) : undefined,
    })
    const data = res.status === 204 ? null : await res.json()
    if (signal?.aborted || (auth && user !== viewer.value && path !== '/auth/logout')) throw new Error('会话已切换')
    const stamp = parseInstant(res.headers.get('Date'))
    if (Number.isFinite(stamp)) {
      serverAnchor = stamp
      serverTick = performance.now()
      now.value = stamp
    }
    if (auth && res.status === 401 && user === viewer.value) endSession('登录已过期，请重新登录')
    if (!res.ok) throw Object.assign(new Error(data?.detail || '服务暂不可用，请稍后重试'),
      {status:res.status, code:data?.code, latest:data?.latestOffer})
    return data
  } catch (e) {
    if (e.status) throw e
    throw new Error('连接中断，请检查网络后重试')
  } finally {
    clearTimeout(timer)
    signal?.removeEventListener('abort', cancel)
  }
}
export async function copy(value) {
  try {
    if (navigator.clipboard) await navigator.clipboard.writeText(value)
    else {
      const el = document.createElement('textarea')
      el.value = value
      document.body.append(el)
      el.select()
      try { if (!document.execCommand('copy')) throw new Error() } finally { el.remove() }
    }
    return '已复制'
  } catch { return '浏览器未允许复制，请手动选择文字' }
}
export const accountKey = kind => 'tourist:' + viewer.value.username + ':' + kind
export const dateOf = value => when(value).slice(0,10)
export const asset = url => /^\/api\/v1\/media\/[a-f0-9-]+(\?size=thumb)?$/.test(url) ? url : ''
