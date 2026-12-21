// Separate JVM runs on the same copied database. The first stops with delivery
// disabled, the second starts normal scheduling and verifies both real API sessions.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import vm from 'node:vm'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { validMessage, validMessagePage } from '../../../shared/messages.mjs'
import { beijingDateTime } from '../../../shared/time.mjs'
const require=createRequire(import.meta.url)
const {resolvePlaywright,launchBrowser,sleep}=require('../m55/web/lib/common.cjs')
const opts=Object.fromEntries(process.argv.slice(2).map(arg=>arg.match(/^--([^=]+)=(.*)$/)?.slice(1)).filter(Boolean))
const base=new URL(opts['base-url'])
assert.equal(base.hostname,'127.0.0.1');assert.equal(opts.db,'m55verify')
const evidence=opts.evidence, folder=path.dirname(evidence), phase=process.env.TICKET_M57_PHASE
const repo=fileURLToPath(new URL('../../../',import.meta.url))
const checks=[]
const note=(name,detail)=>{checks.push({name,detail});console.log('PASS '+name)}
let browser, server, failure
function sql(statement) {
  return execFileSync(opts.mysql,['--no-defaults','--protocol=TCP','-h','127.0.0.1','-P',opts['mysql-port'],
    '-u',opts.user,'-N','-B',opts.db,'-e',statement],{encoding:'utf8',env:{...process.env,MYSQL_PWD:opts.password}}).trim()
}
function historicalOrders() {
  return Number(sql("SELECT COUNT(*) FROM ticket_orders o JOIN visit_sessions v ON v.id=o.session_id WHERE v.code='M56-SANFANG-AM'"))
}
async function call(method,url,expected,token,body) {
  const res=await fetch(new URL('/api/v1'+url,base),{method,
    headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body?{'Content-Type':'application/json'}:{})},
    body:body?JSON.stringify(body):undefined})
  assert.equal(res.status,expected,method+' '+url)
  assert.equal(res.headers.get('cache-control'),'no-store')
  return res.status===204?null:res.json()
}
const login=(username,password)=>call('POST','/auth/login',200,null,{username,password})
const adminLogin=()=>call('POST','/admin/auth/login',200,null,{username:opts['admin-user'],password:opts['admin-password']})
const page=(token,limit=20)=>call('GET','/me/messages?limit='+limit,200,token)
function bj(minutes) { return new Date(Date.now()+8*3600_000+minutes*60_000).toISOString().slice(0,19)+'+08:00' }
async function prepareSite(admin,suffix,label,minutes) {
  const code='M57LIVE-'+suffix+'-'+label, session=code+'-AM'
  const rid=tag=>'m57live-'+suffix+'-'+label+'-'+tag
  await call('POST','/admin/attractions',201,admin,{requestId:rid('a'),code,name:'站内消息演示 '+label,
    region:'演示地区',description:'M5.7隔离测试',openingHours:'08:00-18:00',notice:'模拟票务',refundRule:'场次开始前且整单未核销，可申请整单退票。'})
  await call('POST','/admin/sessions',201,admin,{requestId:rid('s'),sessionCode:session,attractionCode:code,
    startsAt:bj(minutes),endsAt:bj(minutes+90),salesCutoffAt:bj(5),capacity:6,reason:'消息测试'})
  await call('POST','/admin/sessions/'+session+'/ticket-types',201,admin,{requestId:rid('t'),code:'ADULT',name:'普通票',
    unitPriceFen:8000,refundPolicyCode:'FULL_REFUND_BEFORE_START'})
  return {session,rid}
}
async function paid(admin,token,suffix,label,minutes) {
  const site=await prepareSite(admin,suffix,label,minutes)
  const order=await call('POST','/orders',201,token,{requestId:site.rid('order'),sessionCode:site.session,ticketTypeCode:'ADULT',quantity:2})
  await call('POST','/orders/'+order.orderNo+'/mock-payment',200,token,{requestId:site.rid('pay'),amountFen:16000})
  return order.orderNo
}
async function until(predicate,ms,label) {
  const began=Date.now()
  while (Date.now()-began<ms) { const result=await predicate();if(result)return {result,elapsedMs:Date.now()-began};await sleep(500) }
  throw Error('等待超时 '+label)
}
async function startWeb() {
  const dist=path.resolve(process.env.TICKET_M57_WEB_BUILD)
  server=http.createServer((req,res)=>{
    const url=new URL(req.url,base)
    if(!req.url.startsWith('/')||url.origin!==base.origin){res.writeHead(400);res.end();return}
    if(url.pathname.startsWith('/api/')){
      const upstream=http.request(url,{method:req.method,headers:{...req.headers,host:base.host}},response=>{
        res.writeHead(response.statusCode,response.headers);response.pipe(res)
      });upstream.on('error',()=>{if(!res.headersSent)res.writeHead(502);res.end()});req.pipe(upstream);return
    }
    const file=path.resolve(dist,'.'+(url.pathname==='/'?'/index.html':url.pathname))
    if(!file.startsWith(dist+path.sep)||!fs.existsSync(file)||!fs.statSync(file).isFile()){
      res.writeHead(404);res.end();return
    }
    const type={'.html':'text/html; charset=utf-8','.js':'text/javascript','.css':'text/css'}[path.extname(file)]
    res.writeHead(200,{'Content-Type':type||'application/octet-stream'});fs.createReadStream(file).pipe(res)
  })
  await new Promise((ok,fail)=>{server.once('error',fail);server.listen(0,'127.0.0.1',ok)})
  return 'http://127.0.0.1:'+server.address().port
}
function miniComponent(session, requests) {
  let current=session
  const source=fs.readFileSync(path.join(repo,'weixing/src/pages/messages/messages.vue'),'utf8')
  const script=source.match(/<script>([\s\S]*?)<\/script>/)[1].replace(/^import[^\n]*\n/gm,'').replace('export default','component =')
  const navigation=[]
  const context=vm.createContext({component:null,LoginForm:{},loadSession:()=>current,clearSession:()=>{current=null},
    fetchMessages:requests.list,fetchMessage:requests.detail,readMessage:requests.read,validMessage,validMessagePage,beijingDateTime,
    setInterval:()=>1,clearInterval(){},uni:{navigateTo:x=>navigation.push(x.url),stopPullDownRefresh(){}}})
  vm.runInContext(script,context)
  const spec=context.component, instance={...spec.data(),...spec.methods,visible:true}
  return {instance,navigation,setSession:s=>{current=s},spec}
}
try {
  if(phase==='prepare'){
    assert.equal(process.env.TICKETING_MESSAGES_SCAN_ENABLED,'false')
    assert.equal(sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='22' AND success=1"),'1')
    const legacy=historicalOrders()
    assert(legacy>0,'V21 snapshot must contain the M5.6 handoff order')
    note('V21 既有数据库迁移到 V22 且保留 M5.6 订单',{historicalOrders:legacy,version:22})
    const suffix=randomUUID().slice(0,8).toUpperCase(), username='m57live'+suffix.toLowerCase(), password='Demo57-'+suffix
    const other='m57other'+suffix.toLowerCase()
    for(const name of [username,other])await call('POST','/auth/register',201,null,{username:name,password})
    const user=await login(username,password), admin=await adminLogin()
    const first=await paid(admin.token,user.token,suffix,'A',180)
    const second=await paid(admin.token,user.token,suffix,'B',180)
    const refund=await call('POST','/orders/'+first+'/refund-applications',201,user.token,{requestId:'m57live-'+suffix+'-refund',reason:'联调退票'})
    await call('POST','/admin/refund-applications/'+refund.refundNo+'/approval',202,admin.token,{requestId:'m57live-'+suffix+'-approve',reason:'模拟批准'})
    await until(async()=> (await call('GET','/orders/'+first,200,user.token)).status==='REFUNDED',30000,'模拟退款')
    const reject=await call('POST','/orders/'+second+'/refund-applications',201,user.token,{requestId:'m57live-'+suffix+'-reject',reason:'演示申请'})
    await call('POST','/admin/refund-applications/'+reject.refundNo+'/rejection',200,admin.token,{requestId:'m57live-'+suffix+'-decision',reason:'演示驳回'})
    const empty=await page(user.token);assert.equal(empty.unreadCount,0);assert.equal(empty.items.length,0)
    note('交易已提交，消息扫描停止，投递尚未发生',{paymentOrders:2,refundSuccess:1,refundRejected:1,messages:0})
    fs.writeFileSync(path.join(folder,'handoff.json'),JSON.stringify({username,password,other,suffix,first,second},null,2),{flag:'wx'})
  }else{
    assert.equal(phase,'recover')
    assert.equal(process.env.TICKETING_MESSAGES_SCAN_ENABLED,'true')
    const data=JSON.parse(fs.readFileSync(process.env.TICKET_M57_HANDOFF,'utf8'))
    const user=await login(data.username,data.password), other=await login(data.other,data.password)
    const restored=await until(async()=>{const p=await page(user.token);return p.items.length===4?p:null},60000,'重启补发')
    assert(restored.result.items.every(validMessage))
    assert.equal(restored.result.unreadCount,4)
    assert.deepEqual(restored.result.items.map(m=>m.type).sort(),['PAYMENT_SUCCEEDED','PAYMENT_SUCCEEDED','REFUND_REJECTED','REFUND_SUCCEEDED'])
    note('重启后四条消息补发',{elapsedMs:restored.elapsedMs,count:4})
    assert.equal(sql("SELECT COUNT(*) FROM visitor_messages m JOIN ticket_orders o ON o.id=m.order_id JOIN visit_sessions v ON v.id=o.session_id WHERE v.code='M56-SANFANG-AM' AND m.message_type='PAYMENT_SUCCEEDED'"),'0')
    note('启用前的旧支付流水不补发',{historicalOrders:historicalOrders(),oldPaymentMessages:0})
    const one=restored.result.items[0]
    await call('GET','/me/messages/'+one.id,404,other.token)
    await call('PUT','/me/messages/'+one.id+'/read',404,other.token)
    assert.equal((await page(other.token)).unreadCount,0)
    note('非本人消息读取与已读拒绝',{status:404})
    const web=await startWeb()
    browser=(await launchBrowser(resolvePlaywright().module.chromium)).browser
    const context=await browser.newContext({viewport:{width:1280,height:900}})
    const tab=await context.newPage()
    tab.setDefaultTimeout(10000)
    await tab.goto(web+'/#/messages')
    await tab.getByLabel('用户名').fill(data.username);await tab.getByLabel('密码').fill(data.password)
    await tab.getByRole('button',{name:'登录',exact:true}).click()
    await tab.waitForURL(/#\/messages$/)
    await tab.getByText('未读 4',{exact:true}).waitFor({state:'visible'})
    assert.equal(await tab.locator('.message-row').count(),4)
    await tab.screenshot({path:path.join(folder,'web-messages.png')})
    await tab.setViewportSize({width:390,height:844})
    assert(await tab.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
    await tab.screenshot({path:path.join(folder,'web-mobile-messages.png')})
    await tab.setViewportSize({width:1280,height:900})
    await tab.locator('.message-row').first().getByRole('button',{name:'查看消息'}).click()
    await tab.getByRole('button',{name:'标记已读'}).click()
    await tab.getByText('未读 3',{exact:true}).waitFor({state:'visible'})
    await tab.screenshot({path:path.join(folder,'web-message-read.png')})
    note('生产网页消息列表、详情与已读更新',{unread:3})

    const wxToken=(await login(data.username,data.password)).token
    const requests={
      list:async(token,cursor,limit)=>({statusCode:200,data:await call('GET','/me/messages?limit='+(limit||10)+(cursor?'&cursor='+cursor:''),200,token)}),
      detail:async(token,id)=>({statusCode:200,data:await call('GET','/me/messages/'+id,200,token)}),
      read:async(token,id)=>({statusCode:200,data:await call('PUT','/me/messages/'+id+'/read',200,token)})
    }
    const mini=miniComponent({token:wxToken},requests), wx=mini.instance
    await wx.login({token:wxToken})
    assert.equal(wx.unread,3)
    const payment=wx.rows.find(m=>m.type==='PAYMENT_SUCCEEDED'&&m.orderNo===data.second)
    assert(payment)
    await wx.open(payment)
    assert.equal(wx.detail.id,payment.id)
    const unreadBefore=wx.unread
    await wx.open(payment,true)
    const marked=wx.detail
    assert(marked.readAt)
    await wx.open(payment,true)
    assert.equal(wx.detail.readAt,marked.readAt)
    assert.equal(wx.unread,unreadBefore-(payment.readAt?0:1))
    wx.openOrder()
    assert.equal(mini.navigation[0],'/pages/tickets/tickets?orderNo='+data.second)
    await tab.goto(web+'/#/messages')
    await tab.getByRole('button',{name:'刷新',exact:true}).click()
    await tab.getByText('未读 '+wx.unread,{exact:true}).waitFor({state:'visible'})
    note('微信实际组件通过同一 HTTP 后端读取、标读、跳票及网页刷新同步',{unread:wx.unread})
    // Test a late response after a change of account with the actual component.
    const old=miniComponent({token:wxToken},{...requests,list:async(...args)=>{await sleep(100);return requests.list(...args)}})
    const loading=old.instance.login({token:wxToken})
    old.setSession({token:other.token})
    await old.instance.login({token:other.token});await loading
    assert.equal(old.instance.rows.length,0);assert.equal(old.instance.unread,0)
    note('微信换号时丢弃迟到的原账号消息',{items:0})

    // Create a fresh paid order inside the entry reminder window and measure normal scheduling.
    const admin=await adminLogin()
    const started=Date.now()
    const near=await paid(admin.token,user.token,data.suffix,'NEAR',60)
    const live=await until(async()=>{
      const p=await page(user.token)
      const at=p.items.filter(m=>m.orderNo===near)
      return at.length===2&&at.some(m=>m.type==='ENTRY_REMINDER')?at:null
    },60000,'正常投递及入园提醒')
    note('正常扫描 60 秒内产生支付和入园提醒',{elapsedMs:Date.now()-started,count:live.result.length})
    // Check production website link resolves the owner order.
    await tab.getByRole('button',{name:'刷新',exact:true}).click()
    const row=tab.locator('.message-row').filter({hasText:'入园提醒'})
    await row.getByRole('button',{name:'查看消息'}).click()
    await tab.getByRole('button',{name:'查看电子票'}).click()
    await tab.waitForURL(new RegExp('/ticket/'+near+'$'))
    await tab.getByRole('heading',{name:'电子票'}).waitFor({state:'visible'})
    note('网页消息跳转本人电子票',{target:'TICKET'})
    await context.close()
  }
}catch(error){failure=error.message;console.error(failure)}
finally{
  if(browser)await browser.close()
  if(server){server.closeAllConnections();await new Promise(ok=>server.close(ok))}
  fs.writeFileSync(evidence,JSON.stringify({phase,checks,failure:failure||null},null,2),{flag:'wx'})
}
if(failure)process.exitCode=1
