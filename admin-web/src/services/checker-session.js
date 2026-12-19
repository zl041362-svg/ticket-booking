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
let authVersion = 0
const expiryListeners = new Set()
// 离开核销台时保留未确认的操作，仍按原核销员隔离，返回后可按原标识查回。
const pendingRedemptions = new Map()

export function rememberRedemption(payload) {
  pendingRedemptions.set(payload.username, payload)
}

export function pendingRedemptionFor(username) {
  return pendingRedemptions.get(username) ?? null
}

export function forgetRedemption(payload) {
  if (payload && pendingRedemptions.get(payload.username)?.requestId === payload.requestId) {
    pendingRedemptions.delete(payload.username)
  }
}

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
  authVersion++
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
  const run = ++authVersion
  const result = await checkerLogin(username, password)
  if (run !== authVersion) throw new Error('登录请求已取消，请重新登录。')
  checkerSession.token = result.token
  checkerSession.username = result.username
  checkerSession.expiresAt = Date.parse(result.expiresAt)
  checkerSession.authorizedAttractionCodes = result.authorizedAttractionCodes
  checkerSession.notice = ''
  scheduleExpiry()
  return result
}

export function cancelCheckerSignIn() {
  authVersion++
}

export async function signOutChecker() {
  const token = checkerSession.token
  if (!token) return
  authVersion++
  try {
    await checkerLogout(token)
  } catch (error) {
    if (error.status !== 401) throw error
  }
  if (checkerSession.token === token) expireCheckerSession()
}
