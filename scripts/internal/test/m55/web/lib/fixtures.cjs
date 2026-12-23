'use strict'

// 2026-12-16 为北京时间；所有 +08:00 文本在 mock 中由客户端/服务端各自解析。
const ATTRACTION = '青岚山景区'
const START = '2026-12-16T10:00:00+08:00'
const END = '2026-12-16T12:00:00+08:00'
const AT_IN_WINDOW = Date.parse('2026-12-16T10:30:00+08:00')
const AT_NOT_STARTED = Date.parse('2026-12-16T08:00:00+08:00')
const AT_EXPIRED = Date.parse('2026-12-16T12:05:00+08:00')
const AT_BOUNDARY_SOON = Date.parse('2026-12-16T11:59:50+08:00')

const ORDER_A = 'TB-AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA'
const ORDER_B = 'TB-BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB'
const TICKET_A1 = 'ET-11111111111111111111111111111111'
const TICKET_A2 = 'ET-22222222222222222222222222222222'
const TICKET_A3 = 'ET-33333333333333333333333333333333'
const TICKET_B1 = 'ET-BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB'
const TICKET_B2 = 'ET-CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC'
const TICKET_CAM1 = 'ET-ABCDEF0123456789ABCDEF0123456789'
const TICKET_CAM2 = 'ET-FEDCBA9876543210FEDCBA9876543210'

function makeBundle({
  orderNo,
  tickets,
  status = 'PAID',
  useState = 'USABLE',
  attractionName = ATTRACTION,
  startsAt = START,
  endsAt = END,
  orderNextBoundaryAt = null,
  orderExtra = {},
}) {
  const displayable = status === 'PAID' && useState === 'USABLE'
  const builtTickets = tickets.map((raw, index) => {
    const ticketStatus = raw.status || 'UNUSED'
    return {
      ticketCode: raw.ticketCode,
      status: ticketStatus,
      attractionName: raw.attractionName || attractionName,
      startsAt: raw.startsAt || startsAt,
      endsAt: raw.endsAt || endsAt,
      ordinal: raw.ordinal || index + 1,
      canDisplayCode: raw.canDisplayCode ?? (displayable && ticketStatus === 'UNUSED'),
      canRedeem: raw.canRedeem ?? (displayable && ticketStatus === 'UNUSED'),
      redeemReason: raw.redeemReason ?? null,
      nextBoundaryAt: raw.nextBoundaryAt ?? null,
      closureStartsAt: raw.closureStartsAt ?? null,
      closureEndsAt: raw.closureEndsAt ?? null,
      ticketTypeName: '普通票',
    }
  })
  const quantity = builtTickets.length
  const usedCount = builtTickets.filter((ticket) => ticket.status === 'USED').length
  const order = {
    orderNo,
    requestId: `req-${orderNo}`,
    status,
    sessionCode: 'M55-AM',
    attractionName,
    ticketTypeCode: 'ADULT',
    ticketTypeName: '普通票',
    startsAt,
    endsAt,
    salesCutoffAt: '2026-12-16T09:00:00+08:00',
    createdAt: '2026-12-15T12:00:00+08:00',
    payDeadlineAt: '2026-12-15T12:15:00+08:00',
    refundRule: '开场前且全部未核销可整单全额退',
    refundPolicy: { code: 'FULL_REFUND_BEFORE_START', source: 'ORDER_SNAPSHOT', reason: null },
    quantity,
    unitPriceFen: 8000,
    totalPriceFen: 8000 * quantity,
    canPay: false,
    useState,
    nextBoundaryAt: orderNextBoundaryAt,
    usedCount,
    ...orderExtra,
  }
  const issuance = {
    orderNo,
    issuedTicketCount: quantity,
    payment: {
      paymentNo: `PAY-${orderNo.slice(3, 15)}`,
      status: 'SUCCEEDED',
      amountFen: order.totalPriceFen,
      paidAt: '2026-12-15T12:01:00+08:00',
    },
    tickets: builtTickets,
  }
  const refund = {
    orderNo,
    orderStatus: status,
    useState,
    refundedAt: null,
    latest: null,
    history: [],
  }
  return { order, issuance, refund }
}

function summarize(bundle) {
  const { order, issuance } = bundle
  return {
    orderNo: order.orderNo,
    status: order.status,
    attractionName: order.attractionName,
    sessionCode: order.sessionCode,
    startsAt: order.startsAt,
    createdAt: order.createdAt,
    quantity: order.quantity,
    usedCount: issuance.tickets.filter((ticket) => ticket.status === 'USED').length,
    totalPriceFen: order.totalPriceFen,
    ticketTypeName: order.ticketTypeName,
  }
}

function makeAccount({
  username,
  password = `${username}-pass-123`,
  token = `tok-${username}`,
  id = `id-${username}`,
  expiresAt = Date.parse('2027-12-16T00:00:00+08:00'),
  bundles = [],
}) {
  const orders = {}
  for (const bundle of bundles) orders[bundle.order.orderNo] = bundle
  return { username, password, token, id, expiresAt, orders }
}

const CHECKER_SESSION = {
  code: 'DEMO-AM-001',
  attractionName: ATTRACTION,
  startsAt: START,
  endsAt: END,
  salesCutoffAt: '2026-12-16T09:00:00+08:00',
  quota: { capacity: 6, available: 6, reserved: 0, sold: 0 },
}

function makeCheckerTicket(code, ordinal, overrides = {}) {
  return {
    ticketCode: code,
    status: 'UNUSED',
    orderNo: ORDER_A,
    attractionCode: 'QINGLAN',
    attractionName: ATTRACTION,
    startsAt: START,
    endsAt: END,
    ordinal,
    ticketCount: 2,
    closureActive: false,
    notStarted: false,
    ...overrides,
  }
}

module.exports = {
  ATTRACTION,
  START,
  END,
  AT_IN_WINDOW,
  AT_NOT_STARTED,
  AT_EXPIRED,
  AT_BOUNDARY_SOON,
  ORDER_A,
  ORDER_B,
  TICKET_A1,
  TICKET_A2,
  TICKET_A3,
  TICKET_B1,
  TICKET_B2,
  TICKET_CAM1,
  TICKET_CAM2,
  makeBundle,
  summarize,
  makeAccount,
  CHECKER_SESSION,
  makeCheckerTicket,
}
