export * from '../../../shared/booking.mjs'

export function orderStorageKeys(viewer) {
  const account = encodeURIComponent(viewer.origin + '|' + viewer.username)
  return {
    pending: 'ticket-booking:pending:' + account,
    latest: 'ticket-booking:latest:' + account,
  }
}

export function newRequestId() {
  // The server scopes this deduplication key to the authenticated account.
  const randomPart = () => Math.random().toString(36).slice(2)
  return 'mp-' + Date.now().toString(36) + '-' + randomPart() + randomPart()
}
