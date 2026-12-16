import { resolveBaseUrl } from '../config/index.js'
export * from '../../../shared/availability.mjs'

export function mediaUrl(path) {
  return typeof path === 'string' && path.startsWith('/api/v1/media/') ? resolveBaseUrl() + path : ''
}
