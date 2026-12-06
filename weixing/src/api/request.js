import { REQUEST_TIMEOUT, resolveBaseUrl } from '../config/index.js'

export function request(path, { method = 'GET', data, token, timeout = REQUEST_TIMEOUT } = {}) {
  const url = resolveBaseUrl() + path
  const startedAt = Date.now()
  const header = { Accept: 'application/json' }
  if (data !== undefined) header['Content-Type'] = 'application/json'
  if (token) header.Authorization = 'Bearer ' + token

  return new Promise((resolve, reject) => {
    uni.request({
      url,
      method,
      data,
      header,
      timeout,
      success: (res) => resolve({
        url,
        statusCode: res.statusCode,
        data: res.data,
        elapsed: Date.now() - startedAt,
        serverTime: Date.parse(res.header?.Date || res.header?.date),
      }),
      fail: (err) => reject({
        url,
        errMsg: (err && err.errMsg) || '请求失败',
        elapsed: Date.now() - startedAt,
      }),
    })
  })
}
