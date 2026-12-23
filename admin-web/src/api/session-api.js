import { isValidSession, sessionPath } from '../../../shared/session-contract.mjs'

export function sessionRequestAddress(code) {
  const origin = import.meta.env?.DEV ? __TICKET_API_ORIGIN__ : globalThis.location?.origin ?? ''
  return origin + sessionPath(code)
}

export async function fetchSession(code, signal) {
  let response
  try {
    response = await fetch(sessionPath(code), {
      cache: 'no-store',
      headers: { Accept: 'application/json, application/problem+json' },
      signal,
    })
  } catch (error) {
    if (signal?.aborted) throw error
    throw new Error(`连接场次服务失败。请求地址为 ${sessionRequestAddress(code)}。`, { cause: error })
  }

  if (response.status === 404) throw Object.assign(new Error('没有找到该场次，请核对场次编号。'), { status: 404 })
  if (response.status === 400) throw new Error('场次编号格式无效。')
  if (!response.ok) throw new Error(`场次服务暂不可用（HTTP ${response.status}）。请求地址为 ${sessionRequestAddress(code)}。`)

  const session = await response.json().catch(() => null)
  if (!isValidSession(session, code)) {
    throw new Error('场次数据格式异常，请稍后重试。')
  }
  return session
}
