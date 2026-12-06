import { request } from './request.js'

export function fetchAttractions(keyword) {
  const query = typeof keyword === 'string' && keyword.trim()
    ? '?keyword=' + encodeURIComponent(keyword.trim())
    : ''
  return request('/api/v1/attractions' + query)
}

export function fetchAttraction(code) {
  return request('/api/v1/attractions/' + encodeURIComponent(code))
}
