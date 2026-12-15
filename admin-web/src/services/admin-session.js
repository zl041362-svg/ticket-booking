import { reactive } from 'vue'
import { loginAdmin, logoutAdmin } from '../api/order-api.js'

/**
 * 管理员登录态只在内存中保存（token 不写 localStorage / sessionStorage），
 * 各后台页面共用同一份状态，刷新页面即需要重新登录。
 */
export const adminSession = reactive({
  token: '',
  username: '',
  expiresAt: 0,
  notice: '',
})

let expireTimer
const expiryListeners = new Set()

export function onAdminSessionExpired(listener) {
  expiryListeners.add(listener)
  return () => expiryListeners.delete(listener)
}

function expireSoon() {
  clearTimeout(expireTimer)
  const remaining = adminSession.expiresAt - Date.now()
  if (remaining <= 0) {
    expireAdminSession('登录已失效，请重新登录。')
    return
  }
  expireTimer = setTimeout(expireSoon, Math.min(remaining, 2_147_483_647))
}

export function expireAdminSession(notice = '') {
  const wasSignedIn = Boolean(adminSession.token)
  clearTimeout(expireTimer)
  adminSession.token = ''
  adminSession.username = ''
  adminSession.expiresAt = 0
  adminSession.notice = notice
  if (wasSignedIn) {
    for (const listener of expiryListeners) listener(notice)
  }
}

export async function signInAdmin(username, password) {
  const result = await loginAdmin(username, password)
  adminSession.token = result.token
  adminSession.username = result.username
  adminSession.expiresAt = Date.parse(result.expiresAt)
  adminSession.notice = ''
  expireSoon()
  return result
}

export async function signOutAdmin() {
  const token = adminSession.token
  if (!token) return
  try {
    await logoutAdmin(token)
  } catch (error) {
    if (error.status !== 401) throw error
  }
  expireAdminSession()
}
