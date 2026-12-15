import { resolveBaseUrl } from '../config/index.js'

// 登录态只保存令牌与账户标识；所有页面共享同一份记录，重进小程序无需重新登录。
const STORAGE_KEY = 'ticket-booking:auth'
const EXPIRY_SKEW_MS = 15000

export function saveSession(session) {
  try {
    uni.setStorageSync(STORAGE_KEY, {
      token: session.token,
      username: session.username,
      role: session.role,
      expiresAt: session.expiresAt,
      origin: session.origin,
    })
  } catch (e) {
    // 本地存储不可用时保持当前页面的内存登录态，不影响本次流程。
  }
}

export function loadSession() {
  let raw
  try {
    raw = uni.getStorageSync(STORAGE_KEY)
  } catch (e) {
    return null
  }
  if (!raw || typeof raw !== 'object') return null
  if (typeof raw.token !== 'string' || !raw.token) return null
  if (typeof raw.username !== 'string' || !raw.username) return null
  if (raw.origin !== resolveBaseUrl()) return null
  const expiresAt = Date.parse(raw.expiresAt)
  if (!Number.isFinite(expiresAt) || expiresAt - EXPIRY_SKEW_MS <= Date.now()) return null
  return {
    token: raw.token,
    username: raw.username,
    role: typeof raw.role === 'string' ? raw.role : 'TOURIST',
    expiresAt: raw.expiresAt,
    origin: raw.origin,
  }
}

export function clearSession() {
  try {
    uni.removeStorageSync(STORAGE_KEY)
  } catch (e) {
    // 忽略：清不掉也不影响当前页面的内存态。
  }
}
