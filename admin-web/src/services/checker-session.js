import { reactive } from 'vue'
import { checkerLogin, checkerLogout } from '../api/checker-api.js'

/**
 * 核销员登录态与管理员完全独立：独立 token、独立页面登录，只存内存。
 * 刷新页面即需要重新登录。
 */
export const checkerSession = reactive({
  token: '',
  username: '',
  expiresAt: 0,
  authorizedAttractionCodes: [],
  notice: '',
})

let expireTimer
const expiryListeners = new Set()

export function onCheckerSessionExpired(listener) {
  expiryListeners.add(listener)
  return () => expiryListeners.delete(listener)
}

function scheduleExpiry() {
  clearTimeout(expireTimer)
  const remaining = checkerSession.expiresAt - Date.now()
  if (remaining <= 0) {
    expireCheckerSession('核销员登录已失效，请重新登录。')
    return
  }
  expireTimer = setTimeout(scheduleExpiry, Math.min(remaining, 2_147_483_647))
}

export function expireCheckerSession(notice = '') {
  const wasSignedIn = Boolean(checkerSession.token)
  clearTimeout(expireTimer)
  checkerSession.token = ''
  checkerSession.username = ''
  checkerSession.expiresAt = 0
  checkerSession.authorizedAttractionCodes = []
  checkerSession.notice = notice
  if (wasSignedIn) {
    for (const listener of expiryListeners) listener(notice)
  }
}

export async function signInChecker(username, password) {
  const result = await checkerLogin(username, password)
  checkerSession.token = result.token
  checkerSession.username = result.username
  checkerSession.expiresAt = Date.parse(result.expiresAt)
  checkerSession.authorizedAttractionCodes = result.authorizedAttractionCodes
  checkerSession.notice = ''
  scheduleExpiry()
  return result
}

export async function signOutChecker() {
  const token = checkerSession.token
  if (!token) return
  try {
    await checkerLogout(token)
  } catch (error) {
    if (error.status !== 401) throw error
  }
  expireCheckerSession()
}
