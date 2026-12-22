import groovy.json.JsonOutput
import groovy.json.JsonSlurper

def scenario = props.getProperty('scenario')
if (vars.getObject('random') == null) {
    vars.putObject('random', new Random(Long.parseLong(props.getProperty('seed')) + ctx.threadNum))
    vars.putObject('sequence', 0L)
    vars.putObject('page', 0)
    vars.putObject('manifest', new JsonSlurper().parse(new File(props.getProperty('expectedPath'))))
    if (scenario in ['booking','orders']) {
        def tokens = new JsonSlurper().parseText(System.getenv('TICKET_M42_TOKENS'))
        vars.put('auth', 'Bearer ' + tokens[ctx.threadNum])
    } else vars.put('auth','')
}
synchronized (props) {
    if (props.getProperty('runAnchor') == null) props.setProperty('runAnchor', Long.toString(System.currentTimeMillis()))
}
vars.put('anchorMs', props.getProperty('runAnchor'))
vars.put('httpMethod','GET')
vars.put('requestId','')
vars.put('payload','')
def random = vars.getObject('random')
def manifest = vars.getObject('manifest')
switch (scenario) {
    case 'booking':
        long sequence = vars.getObject('sequence') + 1L
        vars.putObject('sequence', sequence)
        def id = props.getProperty('runId') + '-' + ctx.threadNum + '-' + sequence
        def code = props.getProperty('bookingSession')
        vars.put('targetSession', code)
        vars.put('requestId',id)
        vars.put('httpMethod','POST')
        vars.put('endpoint','/api/v1/orders')
        vars.put('payload',JsonOutput.toJson([requestId:id,sessionCode:code,ticketTypeCode:'ADULT',quantity:1,
            expectedUnitPriceFen:8000,expectedPolicyCode:'FULL_REFUND_BEFORE_START']))
        break
    case 'query':
        def codes = manifest.query.keySet().sort()
        def code = codes[random.nextInt(codes.size())]
        vars.put('targetSession',code)
        vars.put('endpoint','/api/v1/sessions/'+code)
        break
    case 'home':
        def dates = manifest.home.keySet().sort()
        def date = dates[random.nextInt(dates.size())]
        vars.put('targetSession',date)
        vars.put('endpoint','/api/v1/attractions/availability?keyword=M59-PERF&date='+date+'&sort=CODE_ASC&availableOnly=false')
        break
    case 'calendar':
        def keys = manifest.calendar.keySet().sort()
        def key = keys[random.nextInt(keys.size())]
        def parts = key.split('/')
        vars.put('targetSession',key)
        vars.put('endpoint','/api/v1/attractions/'+parts[0]+'/calendar?month='+parts[1])
        break
    case 'orders':
        int page = vars.getObject('page') as int
        vars.put('targetSession','P'+(page+1))
        def cursor = page == 0 ? '' : '&cursor='+vars.get('cursor')
        vars.put('endpoint','/api/v1/orders?limit=20&statusGroup=ALL'+cursor)
        break
    default: throw new IllegalStateException('unknown scenario')
}
