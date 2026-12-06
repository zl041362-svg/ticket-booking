const quotaFields = ['capacity', 'available', 'reserved', 'sold']
const dateFields = ['startsAt', 'endsAt', 'salesCutoffAt']

export function sessionPath(code) {
  return '/api/v1/sessions/' + encodeURIComponent(code)
}

export function isValidSession(session, requestedCode) {
  if (!session || session.code !== requestedCode || typeof session.attractionName !== 'string' ||
      !session.attractionName.trim() || !session.quota) return false

  const { quota } = session
  if (!quotaFields.every((key) => Number.isSafeInteger(quota[key]) && quota[key] >= 0)) return false
  if (quota.capacity - quota.reserved - quota.sold !== quota.available) return false

  return dateFields.every((key) => typeof session[key] === 'string' && Number.isFinite(Date.parse(session[key])))
}
