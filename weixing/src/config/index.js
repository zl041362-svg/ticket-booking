export const SESSION_CODE = 'DEMO-AM-001'
export const REQUEST_TIMEOUT = 6000

// 构建期注入的后端地址（vite.config.js 的 define）。若构建配置没有注入，
// 用 typeof 保护避免运行时 ReferenceError，并回落到本机开发后端。
const BUILD_API_ORIGIN = typeof __TICKET_API_ORIGIN__ === 'string' && __TICKET_API_ORIGIN__
  ? __TICKET_API_ORIGIN__
  : 'http://127.0.0.1:8080'

export function resolveBaseUrl() {
  let override = ''
  try {
    override = uni.getStorageSync('apiBase') || ''
  } catch (e) {
    override = ''
  }
  const origin = typeof override === 'string' && override.trim() ? override.trim() : BUILD_API_ORIGIN
  return origin.replace(/\/+$/, '')
}
