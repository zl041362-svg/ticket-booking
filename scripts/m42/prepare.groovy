import groovy.json.JsonOutput
import groovy.json.JsonSlurper

if (vars.getObject('random') == null) {
    vars.putObject('random', new Random(Long.parseLong(props.getProperty('seed')) + ctx.getThreadNum()))
    vars.putObject('sequence', 0L)
    vars.putObject('querySessions', props.getProperty('querySessions').split(','))
    if (props.getProperty('scenario') == 'booking') {
        def tokens = new JsonSlurper().parseText(System.getenv('TICKET_M42_TOKENS'))
        vars.put('auth', 'Bearer ' + tokens[ctx.getThreadNum()])
    } else {
        vars.put('auth', '')
    }
}
if (props.getProperty('runAnchor') == null) {
    synchronized (props) {
        if (props.getProperty('runAnchor') == null) {
            props.setProperty('runAnchor', Long.toString(System.currentTimeMillis()))
        }
    }
}
vars.put('anchorMs', props.getProperty('runAnchor'))

if (props.getProperty('scenario') == 'booking') {
    long index = vars.getObject('sequence') + 1L
    vars.putObject('sequence', index)
    String id = props.getProperty('runId') + '-' + ctx.getThreadNum() + '-' + index
    String session = props.getProperty('bookingSession')
    vars.put('requestId', id)
    vars.put('targetSession', session)
    vars.put('httpMethod', 'POST')
    vars.put('endpoint', '/api/v1/orders')
    vars.put('payload', JsonOutput.toJson([
        requestId: id, sessionCode: session,
        ticketTypeCode: props.getProperty('bookingTicketType'),
        quantity: Integer.parseInt(props.getProperty('bookingQuantity'))
    ]))
} else {
    def sessions = vars.getObject('querySessions')
    String session = sessions[vars.getObject('random').nextInt(sessions.length)]
    vars.put('targetSession', session)
    vars.put('requestId', '')
    vars.put('httpMethod', 'GET')
    vars.put('endpoint', '/api/v1/sessions/' + session)
    vars.put('payload', '')
}
