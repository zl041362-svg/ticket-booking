export const messageTypes = {
  PAYMENT_SUCCEEDED: '支付成功',
  REFUND_REJECTED: '退票驳回',
  REFUND_SUCCEEDED: '退款成功',
  REFUND_FAILED_RESTORED: '退款失败',
  ENTRY_REMINDER: '入园提醒',
  CLOSURE: '临时闭园',
  RECOVERY: '闭园恢复',
}

export function validMessage(item) {
  return !!item && typeof item.id === 'string' && /^[1-9]\d{0,18}$/.test(item.id) &&
    Object.prototype.hasOwnProperty.call(messageTypes, item.type) && typeof item.title === 'string' &&
    typeof item.content === 'string' && ['TICKET', 'ORDER'].includes(item.target) &&
    /^TB-[0-9A-F]{32}$/.test(item.orderNo || '') && Number.isFinite(Date.parse(item.createdAt)) &&
    (item.readAt === null || Number.isFinite(Date.parse(item.readAt)))
}

export function validMessagePage(page) {
  return !!page && Number.isSafeInteger(page.unreadCount) && page.unreadCount >= 0 &&
    Array.isArray(page.items) && page.items.every(validMessage) &&
    (page.nextCursor === null || (typeof page.nextCursor === 'string' && /^[1-9]\d{0,18}$/.test(page.nextCursor)))
}
