import groovy.json.JsonSlurper

def result = prev.getResponseCode()
def payload
try {
    payload = new JsonSlurper().parseText(prev.getResponseDataAsString())
} catch (Exception ignored) {
    payload = null
}
if (!(payload instanceof Map)) {
    payload = [:]
}
String outcome = 'SYSTEM_ERROR'
String code = payload.code == null ? '' : payload.code.toString()
String orderNo = ''
if (props.getProperty('scenario') == 'booking') {
    if (prev.isSuccessful() && result == '201' && payload.status == 'PENDING_PAYMENT' &&
            payload.orderNo instanceof String && payload.orderNo ==~ /TB-[A-F0-9]{32}/ &&
            payload.sessionCode == vars.get('targetSession') &&
            payload.ticketTypeCode == props.getProperty('bookingTicketType') &&
            payload.quantity == Integer.parseInt(props.getProperty('bookingQuantity')) &&
            payload.totalPriceFen == Integer.parseInt(props.getProperty('expectedTotalFen'))) {
        outcome = 'SUCCESS'
        orderNo = payload.orderNo
    } else if (result == '409' && code in ['QUOTA_INSUFFICIENT', 'SALES_CLOSED', 'SALES_CUTOFF', 'REQUEST_CONFLICT']) {
        outcome = 'BUSINESS_REJECTION'
    } else if (result in ['401', '403']) {
        outcome = 'AUTH_ERROR'
    } else if (result == '201') {
        code = 'INVALID_BOOKING_RESPONSE'
    }
} else {
    def quota = payload.quota
    if (prev.isSuccessful() && result == '200' && payload.code == vars.get('targetSession') &&
            quota instanceof Map &&
            [quota.capacity, quota.available, quota.reserved, quota.sold].every { it instanceof Number && it >= 0 } &&
            quota.capacity == quota.available + quota.reserved + quota.sold) {
        outcome = 'SUCCESS'
        code = ''
    } else if (result == '200') {
        code = 'INVALID_SESSION_RESPONSE'
    }
}
vars.put('businessOutcome', outcome)
vars.put('businessCode', outcome == 'SUCCESS' ? '' : (code ?: 'HTTP_' + result))
vars.put('orderNo', orderNo)
