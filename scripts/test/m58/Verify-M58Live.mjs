import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import vm from 'node:vm'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { encodeQr } from '../../../shared/qr.mjs'
import * as contracts from '../../../shared/contracts.mjs'
import * as booking from '../../../shared/booking.mjs'
import * as time from '../../../shared/time.mjs'
import { calendarDays } from '../../../shared/availability.mjs'

const require=createRequire(import.meta.url)
const { resolvePlaywright,launchBrowser,sleep }=require('../m55/web/lib/common.cjs')
const opts=Object.fromEntries(process.argv.slice(2).map(arg=>arg.match(/^--([^=]+)=(.*)$/)?.slice(1)).filter(Boolean))
const base=new URL(opts['base-url']), folder=path.dirname(opts.evidence), phase=process.env.TICKET_M58_PHASE
const repo=fileURLToPath(new URL('../../../',import.meta.url))
assert.equal(base.hostname,'127.0.0.1');assert.equal(opts.db,'m55verify')
const checks=[], servers=[]
let browser, failure
const note=(name,detail)=>{checks.push({name,detail});console.log('PASS '+name)}
const bj=minutes=>new Date(Date.now()+8*3600_000+minutes*60_000).toISOString().slice(0,19)+'+08:00'
const local=minutes=>bj(minutes).slice(0,16)
const sql=statement=>execFileSync(opts.mysql,['--no-defaults','--protocol=TCP','-h','127.0.0.1','-P',opts['mysql-port'],
  '-u',opts.user,'-N','-B',opts.db,'-e',statement],{encoding:'utf8',env:{...process.env,MYSQL_PWD:opts.password}}).trim()
async function call(method,url,expected,token,body){
  const response=await fetch(new URL('/api/v1'+url,base),{method,headers:{...(token?{Authorization:'Bearer '+token}:{}),
    ...(body?{'Content-Type':'application/json'}:{})},body:body?JSON.stringify(body):undefined})
  const data=response.status===204?null:await response.json()
  assert.equal(response.status,expected,`${method} ${url}: ${data?.code||''}`)
  if(url.startsWith('/admin/closures')||url.startsWith('/me/messages'))assert.equal(response.headers.get('cache-control'),'no-store')
  return data
}
const login=(name,password,role='')=>call('POST',role+'/auth/login',200,null,{username:name,password})
const adminLogin=()=>login(opts['admin-user'],opts['admin-password'],'/admin')
const list=(admin,site)=>call('GET','/admin/closures?attractionCode='+site,200,admin)
const followups=(admin,id)=>call('GET',`/admin/closures/${id}/orders?limit=100`,200,admin)
const messages=user=>call('GET','/me/messages?limit=100',200,user)
const detail=(user,order)=>call('GET','/orders/'+order,200,user)
const issue=(user,order)=>call('GET','/orders/'+order+'/issuance',200,user)
async function until(predicate,ms,label){
  const start=Date.now()
  while(Date.now()-start<ms){const value=await predicate();if(value)return {value,elapsedMs:Date.now()-start};await sleep(500)}
  throw Error('等待超时 '+label)
}
async function startWeb(build){
  const dist=path.resolve(build)
  const server=http.createServer((req,res)=>{
    const url=new URL(req.url,base)
    if(!req.url.startsWith('/')||url.origin!==base.origin){res.writeHead(400);res.end();return}
    if(url.pathname.startsWith('/api/')){
      const upstream=http.request(url,{method:req.method,headers:{...req.headers,host:base.host}},response=>{
        res.writeHead(response.statusCode,response.headers);response.pipe(res)
      });upstream.on('error',()=>{if(!res.headersSent)res.writeHead(502);res.end()});req.pipe(upstream);return
    }
    const file=path.resolve(dist,'.'+(url.pathname==='/'?'/index.html':url.pathname))
    if(!file.startsWith(dist+path.sep)||!fs.existsSync(file)||!fs.statSync(file).isFile()){res.writeHead(404);res.end();return}
    const mime={'.html':'text/html; charset=utf-8','.js':'text/javascript','.css':'text/css','.png':'image/png'}[path.extname(file)]
    res.writeHead(200,{'Content-Type':mime||'application/octet-stream'});fs.createReadStream(file).pipe(res)
  })
  await new Promise((ok,fail)=>{server.once('error',fail);server.listen(0,'127.0.0.1',ok)})
  servers.push(server);return 'http://127.0.0.1:'+server.address().port
}
async function adminPage(origin,site){
  const context=await browser.newContext({viewport:{width:1440,height:900}}), page=await context.newPage()
  page.setDefaultTimeout(12000)
  await page.goto(origin);await page.getByRole('button',{name:'闭园与跟进',exact:true}).click()
  const form=page.locator('form.admin-login:visible')
  await form.getByLabel('管理员账号').fill(opts['admin-user']);await form.getByLabel('密码').fill(opts['admin-password'])
  await form.getByRole('button',{name:'登录',exact:true}).click()
  await page.locator('.admin-account-bar:visible').waitFor()
  await page.locator('section.closure-panel form.closure-form select').first().selectOption(site)
  await page.getByRole('heading',{name:'景点公告记录'}).waitFor()
  return {context,page}
}
async function touristPage(origin,data,destination){
  const context=await browser.newContext({viewport:{width:1280,height:900}}), page=await context.newPage()
  page.setDefaultTimeout(12000);await page.goto(origin+'/#'+destination)
  await page.getByLabel('用户名').fill(data.username);await page.getByLabel('密码').fill(data.password)
  await page.getByRole('button',{name:'登录',exact:true}).click()
  // The login flow may redirect to the order list, so navigate to the exact protected record afterwards.
  await page.waitForURL(url=>!url.hash.startsWith('#/login'))
  await page.goto(origin+'/#'+destination);return {context,page}
}
async function previewForm(page,reason,endMinutes){
  await page.getByLabel('开始时间').fill(local(-2));await page.getByLabel('结束时间').fill(local(endMinutes))
  await page.getByLabel('原因',{exact:true}).fill(reason);await page.getByLabel('游客公告').fill(reason+'：受限期间请按订单状态操作')
  await page.getByRole('button',{name:'预览影响'}).click();await page.getByRole('heading',{name:/影响预览/}).waitFor()
}
async function publishUi(page){
  await page.getByRole('button',{name:'确认发布公告'}).click();await page.getByText('操作已保存',{exact:true}).waitFor()
}
async function selectAnnouncement(page,reason){
  const row=page.getByRole('row').filter({hasText:reason})
  await row.getByRole('button',{name:'查看跟进'}).click()
  await page.getByRole('heading',{name:'逐单跟进'}).waitFor()
}
async function releaseUi(page,reason){
  await page.getByLabel('提前解除原因').fill(reason);await page.getByRole('button',{name:'确认提前解除'}).click()
  await page.getByText('操作已保存',{exact:true}).waitFor()
}
function component(file,provided={}){
  const source=fs.readFileSync(path.join(repo,'weixing/src',file),'utf8')
  const script=source.match(/<script>([\s\S]*?)<\/script>/)[1]
    .replace(/^\s*import[\s\S]*?from\s*['"][^'"]+['"][ \t]*;?/gm,'').replace('export default','component =')
  const ctx=vm.createContext({component:null,StateCard:{},TicketList:{},LoginForm:{},NearbyPanel:{},
    ...contracts,...booking,...time,encodeQr,uni:{},setTimeout:()=>1,clearTimeout(){},setInterval:()=>1,clearInterval(){},...provided})
  vm.runInContext(script,ctx)
  return ctx.component
}
async function miniGate(data,user,closed){
  const session=await call('GET','/sessions/'+data.session,200)
  const order=await detail(user.token,data.pending)
  const type=(await call('GET','/sessions/'+data.session+'/ticket-types',200)).ticketTypes[0]
  const bookingComponent=component('components/BookingPanel.vue')
  const option={sessionReady:true,viewer:user,bookReason:session.bookReason,selectedTicket:type,quantity:1,
    available:session.quota.available,orderBusy:false,authBusy:false,pending:null,recoveryLoaded:true}
  assert.equal(Boolean(bookingComponent.computed.canBook.call(option)),!closed)
  const orderComponent=component('pages/order/order.vue')
  assert.equal(Boolean(orderComponent.computed.canPay.call({order,paying:false,checking:false,deadlinePassed:false})),!closed)
  const asUni=async(url)=>({statusCode:200,data:await call('GET',url,200,user.token),serverTime:Date.now()})
  const ticketComponent=component('pages/ticket/ticket.vue',{
    loadSession:()=>user,fetchIssuance:no=>asUni('/orders/'+no+'/issuance'),fetchOrder:no=>asUni('/orders/'+no)})
  const ticket={...ticketComponent.data(),...ticketComponent.methods,orderNo:data.paid,ordinal:1,$nextTick(){}}
  await ticket.verifyWithServer()
  assert.equal(ticket.error,'');assert.equal(Boolean(ticket.matrix),!closed);assert.equal(Boolean(ticket.ticketCode),!closed)
  assert.equal(ticket.restrictions.length,closed?2:0)
  assert.equal(ticket.blocked,closed)
  ticket.invalidate();assert.equal(ticket.ticketCode,'');assert.equal(ticket.matrix,null)
  const month=data.date.slice(0,7)
  const day=calendarDays(await call('GET',`/attractions/${data.site}/calendar?month=${month}`,200),month).find(d=>d.date===data.date)
  assert.equal(day.sessions.find(s=>s.sessionCode===data.session).open,!closed)
  return {booking:!closed,payment:!closed,qr:!closed,calendar:!closed}
}
try {
  const adminOrigin=await startWeb(process.env.TICKET_M58_ADMIN_BUILD), touristOrigin=await startWeb(process.env.TICKET_M58_WEB_BUILD)
  browser=(await launchBrowser(resolvePlaywright().module.chromium)).browser
  if(phase==='prepare'){
    assert.equal(process.env.TICKETING_CLOSURES_SCAN_ENABLED,'false')
    assert.equal(sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='23' AND success=1"),'1')
    const legacy=Number(sql('SELECT COUNT(*) FROM visitor_messages'));assert(legacy>0)
    note('V22 验收库升级 V23 并保留消息历史',{legacyMessages:legacy,version:23})
    const suffix=randomUUID().slice(0,8).toUpperCase(), username='m58live'+suffix.toLowerCase(), password='Demo58-'+suffix
    const site='M58LIVE-'+suffix, session=site+'-AM', checker='m58check'+suffix.toLowerCase(), rid=tag=>'m58live-'+suffix+'-'+tag
    const data={username,password,site,session,checker,date:bj(45).slice(0,10)}
    await call('POST','/auth/register',201,null,{username,password})
    const user=await login(username,password), admin=await adminLogin()
    await call('POST','/admin/attractions',201,admin.token,{requestId:rid('site'),code:site,name:'临时闭园联调景区',region:'演示地区',description:'M5.8 隔离样本',openingHours:'08:00-18:00',notice:'票务演示',refundRule:'场次开始前且整单未核销，可申请整单退票。'})
    await call('POST','/admin/sessions',201,admin.token,{requestId:rid('session'),sessionCode:session,attractionCode:site,startsAt:bj(45),endsAt:bj(135),salesCutoffAt:bj(35),capacity:10,reason:'联调'})
    await call('POST','/admin/sessions/'+session+'/ticket-types',201,admin.token,{requestId:rid('ticket'),code:'ADULT',name:'普通票',unitPriceFen:1000,refundPolicyCode:'FULL_REFUND_BEFORE_START'})
    await call('POST','/admin/checkers',201,admin.token,{requestId:rid('checker'),username:checker,password,attractionCodes:[site]})
    const bookingBody=tag=>({requestId:rid(tag),sessionCode:session,ticketTypeCode:'ADULT',quantity:2})
    data.paid=(await call('POST','/orders',201,user.token,bookingBody('paid-order'))).orderNo
    await call('POST','/orders/'+data.paid+'/mock-payment',200,user.token,{requestId:rid('pay'),amountFen:2000})
    const a=await adminPage(adminOrigin,site)
    await previewForm(a.page,'第一段临时闭园',65)
    await a.page.getByText('共 1 个场次、1 笔历史及当前订单。',{exact:true}).waitFor()
    data.pending=(await call('POST','/orders',201,user.token,bookingBody('pending'))).orderNo
    await a.page.getByRole('button',{name:'确认发布公告'}).click()
    await a.page.getByText('影响范围已变化。请核对下方最新预览后重新确认发布。',{exact:true}).waitFor()
    await a.page.getByText('共 1 个场次、2 笔历史及当前订单。',{exact:true}).waitFor()
    await a.page.screenshot({path:path.join(folder,'admin-preview-changed.png')})
    await publishUi(a.page)
    const first=(await list(admin.token,site))[0];data.first=first.id
    assert.equal(first.orderCount,2)
    await previewForm(a.page,'第二段临时闭园',75);await publishUi(a.page)
    const second=(await list(admin.token,site))[0];data.second=second.id
    assert.equal(second.orderCount,2);assert.notEqual(first.id,second.id)
    await a.page.screenshot({path:path.join(folder,'admin-overlap.png')})
    note('生产后台预览、影响变化拒绝、再次确认及两条重叠公告',{closures:2,ordersPerClosure:2})
    assert((await followups(admin.token,first.id)).items.every(row=>row.state==='QUEUED'))
    assert((await followups(admin.token,second.id)).items.every(row=>row.state==='QUEUED'))
    const blocked=await call('POST','/orders',409,user.token,bookingBody('blocked'))
    assert.equal(blocked.code,'TEMPORARY_CLOSURE')
    assert.equal((await call('POST','/orders/'+data.pending+'/mock-payment',409,user.token,{requestId:rid('denied-pay'),amountFen:2000})).code,'TEMPORARY_CLOSURE')
    const notice=await until(async()=>{const p=await messages(user.token);return p.items.filter(m=>m.type==='CLOSURE').length===4?p:null},60000,'四条闭园通知')
    note('真实交易拒绝及独立消息投递，跟进待生成',{orders:2,closures:2,notices:4,elapsedMs:notice.elapsedMs,queued:4})
    const visitor=await touristPage(touristOrigin,data,'/order/'+data.pending)
    await visitor.page.getByText('临时闭园或当前订单暂不可支付，请刷新核对。',{exact:true}).waitFor()
    assert(await visitor.page.getByRole('button',{name:/模拟支付/}).isDisabled())
    await visitor.page.screenshot({path:path.join(folder,'tourist-payment-blocked.png')})
    await visitor.page.goto(touristOrigin+'/#/attraction/'+site+'?date='+data.date)
    await visitor.page.getByText(/第一段临时闭园 · 第一段临时闭园/).first().waitFor()
    assert(await visitor.page.getByRole('button',{name:/临时闭园/}).first().isDisabled())
    await visitor.page.goto(touristOrigin+'/#/ticket/'+data.paid)
    await visitor.page.getByRole('heading',{name:'电子票',exact:true}).waitFor()
    assert.equal(await visitor.page.locator('svg.qr').count(),0);assert.equal(await visitor.page.getByRole('button',{name:'复制票码',exact:true}).count(),0)
    await visitor.page.screenshot({path:path.join(folder,'tourist-ticket-blocked.png')})
    note('生产游客网站景点日历、付款及真实电子票受限',{qrVisible:false})
    note('微信实际组件经真实 HTTP 校验购票、付款、票码及日历',await miniGate(data,user,true))
    const checkerToken=await login(checker,password,'/checker'), ticket=(await issue(user.token,data.paid)).tickets[0].ticketCode
    assert.equal((await call('POST','/checker/redemptions/preview',200,checkerToken.token,{ticketCode:ticket})).code,'TEMPORARY_CLOSURE')
    assert.equal((await call('POST','/checker/redemptions/confirm',409,checkerToken.token,{ticketCode:ticket,requestId:rid('denied-redeem')})).code,'TEMPORARY_CLOSURE')
    await a.page.getByRole('button',{name:'核销台',exact:true}).click()
    await a.page.getByLabel('核销员账号').fill(checker);await a.page.getByLabel('口令').fill(password)
    await a.page.getByRole('button',{name:'进入核销台'}).click();await a.page.getByLabel('电子票码').fill(ticket)
    await a.page.getByRole('button',{name:'预览票码'}).click();await a.page.getByText('当前不可核销',{exact:true}).waitFor()
    await a.page.getByText('TEMPORARY_CLOSURE',{exact:true}).waitFor()
    await a.page.screenshot({path:path.join(folder,'checker-blocked.png'),mask:[a.page.locator('#ticket-code'),a.page.locator('.ticket-code')]})
    note('生产核销台预检明确闭园，真实确认拒绝',{redemptions:0,reason:'TEMPORARY_CLOSURE'})
    data.ledger=sql(`SELECT CONCAT(capacity,':',reserved_count,':',sold_count,':',available_count) FROM visit_sessions WHERE code='${session}'`)
    fs.writeFileSync(path.join(folder,'handoff.json'),JSON.stringify(data,null,2),{flag:'wx'})
    await visitor.context.close();await a.context.close()
  }else{
    assert.equal(phase,'recover');assert.equal(process.env.TICKETING_CLOSURES_SCAN_ENABLED,'true')
    const data=JSON.parse(fs.readFileSync(process.env.TICKET_M58_HANDOFF,'utf8'))
    const admin=await adminLogin(), user=await login(data.username,data.password)
    const recovered=await until(async()=>{const rows=[...(await followups(admin.token,data.first)).items,...(await followups(admin.token,data.second)).items];return rows.length===4&&rows.every(r=>r.state==='PENDING')?rows:null},60000,'重启跟进任务')
    note('重启后未生成的四条跟进任务恢复',{count:4,elapsedMs:recovered.elapsedMs})
    const a=await adminPage(adminOrigin,data.site)
    await selectAnnouncement(a.page,'第一段临时闭园')
    const paidRow=a.page.getByRole('row').filter({hasText:data.paid})
    await paidRow.getByRole('button',{name:'填写跟进'}).click()
    await a.page.getByLabel('负责人',{exact:true}).fill('联调负责人');await a.page.getByLabel('处理进度').selectOption('DONE')
    await a.page.getByLabel('处理意见').fill('已说明原单退票及入园时段');await a.page.getByRole('button',{name:'保存跟进'}).click()
    await a.page.getByText('操作已保存',{exact:true}).waitFor()
    assert.equal((await followups(admin.token,data.first)).items.find(r=>r.orderNo===data.paid).state,'DONE')
    assert.equal((await detail(user.token,data.paid)).status,'PAID')
    await a.page.screenshot({path:path.join(folder,'admin-handling.png')})
    note('生产后台逐单保存负责人、处理结论并保持原交易',{handling:'DONE',order:'PAID'})
    await a.page.getByRole('row').filter({hasText:data.paid}).getByRole('button',{name:data.paid,exact:true}).click()
    await a.page.getByRole('heading',{name:data.paid,exact:true}).waitFor()
    await a.page.getByRole('button',{name:'闭园与跟进',exact:true}).click()
    await a.page.locator('section.closure-panel form.closure-form select').first().selectOption(data.site)
    await selectAnnouncement(a.page,'第一段临时闭园')
    note('逐单跟进可直达后台原订单',{orderFound:true})
    await releaseUi(a.page,'第一段提前解除')
    assert.equal((await detail(user.token,data.pending)).canPay,false)
    assert.equal((await issue(user.token,data.paid)).tickets[0].canDisplayCode,false)
    const partial=await until(()=>sql(`SELECT COUNT(*) FROM visitor_message_tasks t JOIN closure_events e ON e.id=t.source_id WHERE e.closure_id=${Number(data.first)} AND e.event_kind='REOPENED' AND t.source_type='CLOSURE_EVENT' AND t.state='SKIPPED'`)==='2',60000,'首段解除的两条恢复任务已实际判定跳过')
    assert.equal((await messages(user.token)).items.filter(m=>m.type==='RECOVERY').length,0)
    note('部分解除后完成实际扫描，两条恢复任务跳过',{skipped:2,elapsedMs:partial.elapsedMs})
    await selectAnnouncement(a.page,'第二段临时闭园');await releaseUi(a.page,'第二段提前解除')
    const restored=await until(async()=>{const p=await messages(user.token);return p.items.filter(m=>m.type==='RECOVERY').length===2?p:null},60000,'全部恢复通知')
    assert.equal((await detail(user.token,data.pending)).canPay,true)
    assert.equal((await issue(user.token,data.paid)).tickets[0].canDisplayCode,true)
    assert.equal(sql(`SELECT CONCAT(capacity,':',reserved_count,':',sold_count,':',available_count) FROM visit_sessions WHERE code='${data.session}'`),data.ledger)
    await a.page.screenshot({path:path.join(folder,'admin-released.png')})
    note('重叠公告逐条解除，末条解除才恢复两单并发通知',{recoveryMessages:2,elapsedMs:restored.elapsedMs,quotaUnchanged:true})
    note('微信实际组件在解除后重新查询并恢复',await miniGate(data,user,false))
    const visitor=await touristPage(touristOrigin,data,'/order/'+data.pending)
    const payment=visitor.page.getByRole('button',{name:/模拟支付/});await payment.waitFor();assert(await payment.isEnabled())
    await visitor.page.screenshot({path:path.join(folder,'tourist-payment-restored.png')})
    await payment.click();await visitor.page.waitForURL(new RegExp('/ticket/'+data.pending+'$'))
    await visitor.page.getByRole('heading',{name:'电子票',exact:true}).waitFor();await visitor.page.getByRole('button',{name:'复制票码',exact:true}).waitFor()
    assert.equal((await issue(user.token,data.pending)).tickets.length,2)
    assert.equal(await visitor.page.locator('svg.qr').count(),1)
    note('生产网页原待付订单续付并出票，恢复原未用票',{tickets:2,qrVisible:true})
    await visitor.context.close();await a.context.close()
  }
}catch(error){
  failure=error.message;console.error(failure)
  if(browser)for(const [index,context] of browser.contexts().entries())for(const page of context.pages()){
    try {await page.screenshot({path:path.join(folder,`diagnostic-${index}.png`),mask:[page.locator('input[type=password]'),page.locator('#ticket-code'),page.locator('.ticket-code'),page.locator('svg.qr'),page.locator('.pass code')]})}catch{/* best effort diagnostic */}
  }
}
finally{
  if(browser)await browser.close()
  for(const server of servers){server.closeAllConnections();await new Promise(ok=>server.close(ok))}
  fs.writeFileSync(opts.evidence,JSON.stringify({phase,checks,failure:failure||null},null,2),{flag:'wx'})
}
if(failure)process.exitCode=1
