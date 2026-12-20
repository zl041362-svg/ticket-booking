export const nearbyCategories = [
  { value: 'DINING', label: '餐饮' },
  { value: 'LODGING', label: '住宿' },
]
export const nearbyRadii = [1000, 3000, 5000]
export const nearbySorts = [
  { value: 'RECOMMENDED', label: '综合推荐' },
  { value: 'DISTANCE', label: '距离优先' },
]
export const nearbyMessages = {
  EMPTY: '当前范围内没有匹配商户，可切换范围或类别。',
  NO_REFERENCE: '景点尚未配置周边查询参考点。',
  TIMEOUT: '周边查询超时，请重试。',
  LIMITED: '周边服务调用受限，请稍后重试。',
  UNAVAILABLE: '周边服务暂不可用，请稍后重试。',
}
export const nearbyDeadline = 3800
export const initialNearbyQuery = () => ({ category: 'DINING', radius: 3000, sort: 'RECOMMENDED', page: 1 })

const validCode = value => typeof value === 'string' && /^[A-Z0-9][A-Z0-9-]{0,31}$/.test(value)
const text = value => typeof value === 'string' && value.trim().length > 0
const optionalText = value => value == null || text(value)

export function nearbyPath(code, query) {
  return '/api/v1/attractions/' + encodeURIComponent(code) + '/nearby?' +
    ['category','radius','sort','page'].map(name => name + '=' + encodeURIComponent(String(query[name]))).join('&')
}

export function validNearby(result, code, query) {
  return !!result && result.attractionCode === code &&
    ['category','radius','sort','page'].every(field => result[field] === query[field]) &&
    (result.status === 'OK' || Object.prototype.hasOwnProperty.call(nearbyMessages, result.status)) &&
    text(result.source) && typeof result.simulated === 'boolean' &&
    typeof result.copyAllowed === 'boolean' && typeof result.hasMore === 'boolean' &&
    Array.isArray(result.items) && result.items.length <= 10 &&
    (result.status === 'OK' ? result.items.length > 0 : result.items.length === 0) &&
    result.items.every(item => item && text(item.id) && text(item.name) && text(item.category) &&
      optionalText(item.address) && (item.distanceMeters == null ||
        (Number.isInteger(item.distanceMeters) && item.distanceMeters >= 0 && item.distanceMeters <= query.radius))) &&
    new Set(result.items.map(item => item.id)).size === result.items.length
}

export function distanceLabel(meters) {
  if (meters == null) return '距离暂无'
  return meters < 1000 ? meters + ' 米' : (meters / 1000).toFixed(1) + ' 公里'
}

/** Resolve a payment result via its session, then query only the current filter. */
export async function loadNearby({ code, sessionCode }, query, request, isCurrent) {
  let attraction = code
  if (!attraction) {
    if (!validCode(sessionCode)) throw new Error('无法确定订单场次所属景点')
    const session = await request('/api/v1/sessions/' + encodeURIComponent(sessionCode))
    if (!isCurrent()) return null
    if (!session || session.code !== sessionCode || !validCode(session.attractionCode))
      throw new Error('无法确定订单场次所属景点')
    attraction = session.attractionCode
  }
  if (!validCode(attraction)) throw new Error('景点编号无效')
  if (!isCurrent()) return null
  const result = await request(nearbyPath(attraction, query))
  if (!isCurrent()) return null
  if (!validNearby(result, attraction, query)) throw new Error('周边数据格式异常')
  return result
}
