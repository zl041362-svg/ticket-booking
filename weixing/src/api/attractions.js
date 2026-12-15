import { request } from './request.js'

export function fetchAttractions(keyword) {
  const query = typeof keyword === 'string' && keyword.trim()
    ? '?keyword=' + encodeURIComponent(keyword.trim())
    : ''
  return request('/api/v1/attractions' + query)
}

export function fetchAvailability({ keyword, date, availableOnly, sort }) {
  const query = ['sort=' + sort, 'availableOnly=' + !!availableOnly]
  if (date) query.push('date=' + encodeURIComponent(date))
  if (keyword.trim()) query.push('keyword=' + encodeURIComponent(keyword.trim()))
  return request('/api/v1/attractions/availability?' + query.join('&'))
}

export function fetchCalendar(code, month) {
  return request('/api/v1/attractions/' + encodeURIComponent(code) + '/calendar?month=' + encodeURIComponent(month))
}

export function fetchAttraction(code) {
  return request('/api/v1/attractions/' + encodeURIComponent(code))
}
