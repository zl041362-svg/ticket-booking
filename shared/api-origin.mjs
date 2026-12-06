const defaultApiOrigin = 'http://127.0.0.1:8080'

export function configuredApiOrigin(value = defaultApiOrigin) {
  const origin = URL.canParse(value) ? new URL(value) : null
  if (!origin || !['http:', 'https:'].includes(origin.protocol) || origin.pathname !== '/' ||
      origin.username || origin.password || origin.search || origin.hash) {
    throw new Error('TICKET_API_ORIGIN 需要填写 HTTP 或 HTTPS 的后端地址。')
  }
  return origin.origin
}
