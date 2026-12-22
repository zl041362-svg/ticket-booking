import groovy.json.JsonSlurper

def scenario=props.getProperty('scenario')
def status=prev.responseCode
def body
try { body=new JsonSlurper().parseText(prev.responseDataAsString) } catch (Exception ignored) { body=null }
String outcome='SYSTEM_ERROR', code='INVALID_RESPONSE', orderNo=''
def manifest=vars.getObject('manifest')
def key=vars.get('targetSession')
if (status in ['401','403']) { outcome='AUTH_ERROR'; code='HTTP_'+status }
else if (status=='409') { outcome='BUSINESS_REJECTION';code=(body?.code ?: 'HTTP_409').toString() }
else if (prev.successful && body instanceof Map) {
    boolean success=false
    try {
        switch(scenario) {
            case 'booking':
                success=status=='201' && body.status=='PENDING_PAYMENT' && body.orderNo instanceof String &&
                    body.orderNo==~/TB-[A-F0-9]{32}/ && body.sessionCode==key && body.ticketTypeCode=='ADULT' &&
                    body.quantity==1 && body.unitPriceFen==8000 && body.totalPriceFen==8000 && body.refundPolicy?.code=='FULL_REFUND_BEFORE_START'
                if (success) orderNo=body.orderNo
                break
            case 'query':
                success=status=='200' && body.code==key && body.quota==manifest.query[key]
                break
            case 'home':
                def actual=body.items?.collect { [code:it.code,available:it.available,minPriceFen:it.minPriceFen,status:it.status] }
                success=status=='200' && body.date==key && actual==manifest.home[key]
                break
            case 'calendar':
                def actual=body.days?.collect { d ->
                    [date:d.date,status:d.status,availableSessionCount:d.availableSessionCount,available:d.available,minPriceFen:d.minPriceFen,
                        nextAvailableDate:d.nextAvailableDate,sessions:d.sessions.collect { s ->
                            [sessionCode:s.sessionCode,status:s.status,available:s.available,minPriceFen:s.minPriceFen,
                                ticketTypes:s.ticketTypes.collect { t -> [code:t.code,unitPriceFen:t.unitPriceFen,refundPolicyCode:t.refundPolicyCode] }]
                        }]
                }
                success=status=='200' && actual==manifest.calendar[key]
                break
            case 'orders':
                int page=vars.getObject('page') as int
                def expected=manifest.history[ctx.threadNum][page]
                success=status=='200' && body.items instanceof List && body.items.collect { it.orderNo }==expected &&
                    body.items.every { it.status=='CLOSED' && it.quantity==1 && it.totalPriceFen==8000 && it.usedCount==0 } &&
                    (page<4 ? body.nextCursor instanceof String && body.nextCursor : body.nextCursor==null)
                if (success && page<4) { vars.put('cursor',body.nextCursor); vars.putObject('page',page+1) }
                else { vars.put('cursor','');vars.putObject('page',0) }
                break
        }
    } catch (Exception ignored) { success=false }
    if (success) { outcome='SUCCESS';code='' }
}
if (outcome!='SUCCESS' && code=='INVALID_RESPONSE' && !(status in ['200','201'])) code='HTTP_'+status
vars.put('businessOutcome',outcome)
vars.put('businessCode',code)
vars.put('orderNo',orderNo)
