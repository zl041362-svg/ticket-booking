import { request } from './request.js'

const base = '/api/v1/me/messages'
export function fetchMessages(token, cursor = null, limit = 10) {
  return request(base + '?limit=' + limit + (cursor ? '&cursor=' + encodeURIComponent(cursor) : ''), {token})
}
export function fetchMessage(token, id) {
  return request(base + '/' + encodeURIComponent(id), {token})
}
export function readMessage(token, id) {
  return request(base + '/' + encodeURIComponent(id) + '/read', {method:'PUT',token})
}
