// Interactive M5.9 true-device verification using the V23 candidate and isolated data.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import { networkInterfaces } from 'node:os'
import { randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
const require = createRequire(import.meta.url)
const { resolvePlaywright, launchBrowser, sleep } = require('../m55/web/lib/common.cjs')
const opt = Object.fromEntries(process.argv.slice(2).map(arg => {
  const m = /^--([^=]+)=(.*)$/.exec(arg)
  return m ? [m[1],m[2]] : [arg,true]
}))
const base = new URL(opt['base-url']), output = path.dirname(opt.evidence)
assert.equal(base.hostname,'127.0.0.1')
assert.equal(opt.db,'m55verify')
const host = process.env.TICKET_M59_LAN_ADDRESS
const port = Number(process.env.TICKET_M59_LAN_PORT || 18139)
assert(Object.values(networkInterfaces()).flat().some(n=>n?.address===host && n.family==='IPv4' && !n.internal))
const dist = path.resolve(process.env.TICKET_M59_WEB_BUILD)
const adminDist = path.resolve(process.env.TICKET_M59_ADMIN_BUILD)
const repo = fileURLToPath(new URL('../../../',import.meta.url))
const prior=process.env.TICKET_M59_DEVICE_HANDOFF?JSON.parse(fs.readFileSync(process.env.TICKET_M59_DEVICE_HANDOFF,'utf8')):null
const suffix = prior?prior.shared.slice(-8).toUpperCase():randomUUID().replaceAll('-','').slice(0,8).toUpperCase()
const rid = name => 'm59d-' + suffix + '-' + name
const password = prior?.password||'Demo59-' + suffix
const mobile = 'm59dmobile' + suffix.toLowerCase(), shared = 'm59dshare' + suffix.toLowerCase()
const other = 'm59dother' + suffix.toLowerCase(), checker='m59dchecker'+suffix.toLowerCase()
const events=[], checks=[], servers=[]
const sceneNames = {
  MOBILE1:'手机购退验收', MOBILE2:'手机取消验收',
  X01:'X01电脑下单微信续付', X02:'X02微信下单电脑续付',
  X03:'X03电脑付款微信取票', X04:'X04微信付款电脑取票',
  X05:'X05电脑付款微信退票', X06:'X06微信付款电脑退票',
  WXCANCEL:'微信主动取消', WXEXPIRE:'微信超时关闭', WXREJECT:'微信退票驳回复验',
  CAMERA:'电脑摄像头真机验收', NEARBY:'三坊七巷', CLOSURE:'临时闭园真机验收', MESSAGE:'站内消息真机验收',
  CLOSURE2:'临时闭园恢复验收（新）'
}
const closureScene=prior?'CLOSURE2':'CLOSURE'
const code = name => 'QA59D-' + name
const sc = name => code(name) + '-AM'
const bj = ms => new Date(Date.now() + ms + 8*3600_000).toISOString().slice(0,19)+'+08:00'
const starts = bj(24*3600_000)
const date = starts.slice(0,10)
const control = path.join(output,'control')
fs.mkdirSync(control)
let browser, cameraBrowser, cameraContext, cameraPage, admin, web, adminWeb, timeForCamera, closure, weakDrop=false, failure, stopped=false
const note = (name, detail) => {checks.push({name,at:new Date().toISOString(),detail}); console.log('PASS '+name)}
async function api(method,url,expected,token,body) {
  const res=await fetch(new URL('/api/v1'+url,base),{method,headers:{...(token?{Authorization:'Bearer '+token}:{}),
    ...(body?{'Content-Type':'application/json'}:{})},body:body?JSON.stringify(body):undefined})
  assert.equal(res.status,expected,method+' '+url)
  return res.status===204?null:res.json()
}
function sql(query) {
  return execFileSync(opt.mysql,['--no-defaults','--protocol=TCP','-h','127.0.0.1','-P',opt['mysql-port'],
    '-u',opt.user,'-p'+opt.password,'--default-character-set=utf8mb4','-N','-B','--raw',opt.db,'-e',query],
  {encoding:'utf8',stdio:['ignore','pipe','pipe']}).trim()
}
function state() {
  const rows=sql(`SELECT JSON_OBJECT('scene',o.session_code,'orderNo',o.order_no,'status',o.status,'quantity',o.quantity,
    'amount',o.total_price_fen,'available',s.available_count,'reserved',s.reserved_count,'sold',s.sold_count,
    'paymentCount',(SELECT count(*) FROM mock_payments p WHERE p.order_id=o.id),
    'tickets',(SELECT count(*) FROM electronic_tickets t WHERE t.order_id=o.id),
    'voided',(SELECT count(*) FROM electronic_tickets t WHERE t.order_id=o.id AND t.status='VOID'),
    'refundCount',(SELECT count(*) FROM refund_transactions r WHERE r.order_id=o.id),
    'refundAmount',(SELECT COALESCE(SUM(r.amount_fen),0) FROM refund_transactions r WHERE r.order_id=o.id),
    'redemptions',(SELECT count(*) FROM ticket_redemptions r JOIN electronic_tickets e ON e.id=r.ticket_id WHERE e.order_id=o.id),
    'refundNo',(SELECT r.refund_no FROM refund_requests r WHERE r.order_id=o.id ORDER BY r.attempt_no DESC LIMIT 1),
    'refundStatus',(SELECT r.status FROM refund_requests r WHERE r.order_id=o.id ORDER BY r.attempt_no DESC LIMIT 1))
    FROM ticket_orders o JOIN visit_sessions s ON s.id=o.session_id WHERE o.session_code LIKE 'QA59D-%' ORDER BY o.id`)
  return rows?rows.split(/\r?\n/).map(v=>JSON.parse(v)):[]
}
function one(scene) {
  let found=state().filter(o=>o.scene===sc(scene))
  if(found.length>1&&scene==='X04')found=found.filter(o=>o.status==='PAID')
  assert.equal(found.length,1,scene+' requires exactly one order')
  return found[0]
}
function verify(scene,status) {
  const o=one(scene)
  assert.equal(o.status,status,scene)
  assert.equal(o.quantity,2); assert.equal(o.amount,16000)
  if(status==='PAID') assert.deepEqual([o.paymentCount,o.tickets,o.available,o.reserved,o.sold,o.refundCount],[1,2,4,0,2,0])
  if(status==='PENDING_PAYMENT') assert.deepEqual([o.paymentCount,o.tickets,o.available,o.reserved,o.sold],[0,0,4,2,0])
  if(status==='CLOSED') assert.deepEqual([o.paymentCount,o.available,o.reserved,o.sold],[0,6,0,0])
  if(status==='REFUNDED') assert.deepEqual([o.paymentCount,o.tickets,o.voided,o.refundCount,o.refundAmount,o.available,o.reserved,o.sold],
    [1,2,2,1,16000,6,0,0])
  return o
}
async function seed(name,label, timing={}) {
  await api('POST','/admin/attractions',201,admin.token,{requestId:rid(name),code:code(name),name:label,
    region:'验收示例景区',description:'本轮隔离演示景点',openingHours:'08:00-18:00',notice:'仅用于毕业设计模拟交易',
    refundRule:'场次开始前且整单未核销，可申请整单退票。'})
  await api('POST','/admin/sessions',201,admin.token,{requestId:rid(name+'-s'),sessionCode:sc(name),attractionCode:code(name),
    startsAt:timing.startsAt||starts,endsAt:timing.endsAt||bj(25*3600_000),salesCutoffAt:timing.cutoff||bj(23*3600_000),
    capacity:6,reason:'M5.9 真机验收'})
  await api('POST','/admin/sessions/'+sc(name)+'/ticket-types',201,admin.token,{requestId:rid(name+'-t'),code:'ADULT',name:'普通票',
    unitPriceFen:8000,refundPolicyCode:'FULL_REFUND_BEFORE_START'})
}
async function gallery(name) {
  const images=[]
  for(let i=0;i<2;i++){
    const form=new FormData()
    form.append('file',new Blob([fs.readFileSync(path.join(repo,`docs/M5.2/验收证据/admin-fixture-${i}.png`))],{type:'image/png'}),'fixture.png')
    form.append('alt',['示例晨光','示例暮色'][i]);form.append('source','项目组自制 M5.2 演示素材')
    form.append('license','本地毕设演示');form.append('usage','DEMO')
    const res=await fetch(new URL('/api/v1/admin/attractions/'+code(name)+'/images',base),{method:'POST',headers:{Authorization:'Bearer '+admin.token},body:form})
    assert.equal(res.status,201);const image=await res.json();images.push({id:image.id,alt:['示例晨光','示例暮色'][i]})
  }
  await api('PUT','/admin/attractions/'+code(name)+'/gallery',200,admin.token,{requestId:rid(name+'-gallery'),version:0,coverId:images[0].id,images})
}
function eventDetails(client,req,url,status,value,requestData) {
  const event={at:new Date().toISOString(),client,method:req.method,path:url.pathname,status}
  if(value?.orderNo) event.orderNo=value.orderNo
  if(value?.sessionCode) event.scene=value.sessionCode
  if(requestData?.sessionCode) event.scene=requestData.sessionCode
  if(value?.status) event.orderStatus=value.status
  if(value?.quantity) event.quantity=value.quantity
  if(value?.totalPriceFen!==undefined) event.amount=value.totalPriceFen
  if(value?.payment) event.paymentAmount=value.payment.amountFen
  if(Array.isArray(value?.tickets)) event.tickets=value.tickets.map(t=>({ordinal:t.ordinal,status:t.status,canDisplayCode:t.canDisplayCode}))
  if(Array.isArray(value?.items) && url.pathname==='/api/v1/orders'){
    event.itemCount=value.items.length;event.hasMore=!!value.nextCursor;event.statusGroup=url.searchParams.get('statusGroup')
    event.usedCursor=!!url.searchParams.get('cursor')
  }
  if(url.pathname==='/api/v1/auth/login' && value?.username) event.account=value.username
  if(url.pathname.endsWith('/nearby'))Object.assign(event,{category:url.searchParams.get('category'),radius:url.searchParams.get('radius'),source:value?.source,simulated:value?.simulated,outcome:value?.status,itemCount:value?.items?.length})
  if(url.pathname==='/api/v1/me/messages')Object.assign(event,{unreadCount:value?.unreadCount,itemCount:value?.items?.length})
  if(url.pathname.includes('/checker/redemptions/'))Object.assign(event,{ordinal:value?.ordinal,ticketCount:value?.ticketCount,usedCount:value?.usedCount})
  events.push(event)
}
async function serve(bind,listenPort,lan,build=dist) {
  const server=http.createServer(async(req,res)=>{
    try{
      const url=new URL(req.url,base)
      if(!req.url.startsWith('/')||url.origin!==base.origin){res.writeHead(400);res.end();return}
      if(url.pathname.startsWith('/api/v1/')){
        if(lan&&/^\/api\/v1\/(admin|checker)(\/|$)/.test(url.pathname)){res.writeHead(403);res.end();return}
        const ua=req.headers['user-agent']||''
        const client=lan?(/MicroMessenger|miniProgram/i.test(ua)||/servicewechat\.com/i.test(req.headers.referer||'')?'wechat':
          /Mobile|Android|iPhone/i.test(ua)?'mobile-browser':'lan-browser'):'desktop'
        const chunks=[];for await(const chunk of req)chunks.push(chunk)
        const body=Buffer.concat(chunks);let requestData
        try{requestData=JSON.parse(body)}catch{}
        const upstream=http.request(url,{method:req.method,headers:{...req.headers,host:base.host,'accept-encoding':'identity'}},response=>{
          if(url.pathname.startsWith('/api/v1/media/')){
            eventDetails(client,req,url,response.statusCode);res.writeHead(response.statusCode,response.headers);response.pipe(res);return
          }
          const buffers=[]
          response.on('data',chunk=>buffers.push(chunk))
          response.on('end',()=>{
            const bytes=Buffer.concat(buffers);let data
            try{data=JSON.parse(bytes)}catch{}
            eventDetails(client,req,url,response.statusCode,data,requestData)
            if(weakDrop&&client==='wechat'&&req.method==='POST'&&url.pathname==='/api/v1/orders'&&requestData?.sessionCode===sc('X02')&&[200,201].includes(response.statusCode)){
              events.at(-1).responseDropped=true;events.at(-1).requestId=requestData.requestId;res.destroy();console.log('DROPPED_X02_RESPONSE');return
            }
            res.writeHead(response.statusCode,response.headers);res.end(bytes)
          })
        })
        upstream.on('error',()=>{if(!res.headersSent)res.writeHead(502);res.end()});upstream.end(body)
        return
      }
      const file=path.resolve(build,'.'+(url.pathname==='/'?'/index.html':url.pathname))
      if(!file.startsWith(build+path.sep)||!fs.existsSync(file)||!fs.statSync(file).isFile()){res.writeHead(404);res.end();return}
      const type={'.html':'text/html; charset=utf-8','.js':'text/javascript','.css':'text/css','.wasm':'application/wasm','.png':'image/png'}[path.extname(file)]
      res.writeHead(200,{'Content-Type':type||'application/octet-stream'});fs.createReadStream(file).pipe(res)
    }catch{if(!res.headersSent)res.writeHead(500);res.end()}
  })
  await new Promise((ok,bad)=>{server.once('error',bad);server.listen(listenPort,bind,ok)})
  servers.push(server);return 'http://'+bind+':'+server.address().port
}
async function freshPage() {
  if(!browser)browser=(await launchBrowser(resolvePlaywright().module.chromium)).browser
  const context=await browser.newContext({viewport:{width:1280,height:900}}), page=await context.newPage()
  page.setDefaultTimeout(12000)
  await page.goto(web+'/#/login?to=orders')
  await page.getByLabel('用户名').fill(shared)
  await page.getByLabel('密码').fill(password)
  await page.getByRole('button',{name:'登录',exact:true}).click()
  await page.waitForURL(/#\/orders$/)
  return {page,context}
}
async function desktopCreate(name,paid) {
  const {page,context}=await freshPage()
  try{
    await page.goto(web+'/#/attraction/'+code(name)+'?date='+date)
    await page.getByRole('button',{name:'增加一张'}).click()
    await page.getByRole('button',{name:'立即预订'}).click()
    await page.getByRole('button',{name:'提交订单'}).click()
    await page.waitForURL(/#\/order\/TB-[0-9A-F]{32}$/)
    const no=page.url().match(/TB-[0-9A-F]{32}$/)[0]
    if(paid){
      await page.getByRole('button',{name:/模拟支付/}).click()
      await page.getByText(/支付成功 ·/).waitFor({state:'visible'})
    }
    const order=verify(name,paid?'PAID':'PENDING_PAYMENT');assert.equal(order.orderNo,no)
    note(name+' 电脑真实网页起点',order)
  }finally{await context.close()}
}
async function onDesktopOrder(name,fn) {
  const {page,context}=await freshPage()
  try{
    await page.getByLabel('订单状态').selectOption('ALL')
    await page.locator('.order-row').first().waitFor()
    const expected=one(name),row=page.locator(`.order-row[data-order="${expected.orderNo}"]`)
    for(let i=0;i<10&&!await row.count();i++){
      const more=page.getByRole('button',{name:'加载更多'});if(!await more.count())break
      const count=await page.locator('.order-row').count();await more.click();await page.waitForFunction(v=>document.querySelectorAll('.order-row').length>v,count)
    }
    await row.locator('button').click()
    assert.equal(page.url().match(/TB-[0-9A-F]{32}$/)?.[0],expected.orderNo)
    await fn(page)
  }finally{await context.close()}
}
async function approve(name,reject=false) {
  const order=one(name);assert.equal(order.refundStatus,'PENDING_REVIEW')
  await api('POST','/admin/refund-applications/'+order.refundNo+(reject?'/rejection':'/approval'),reject?200:202,admin.token,
    {requestId:rid('review-'+name+'-'+randomUUID().slice(0,8)),reason:reject?'演示审核驳回，可再次申请':'M5.9 模拟退款确认'})
  for(let i=0;i<45;i++){const current=one(name);if(current.status===(reject?'PAID':'REFUNDED')){
    const result=verify(name,reject?'PAID':'REFUNDED');note(name+(reject?' 驳回恢复':' 退款到账对账'),result);return result
  }await sleep(500)}
  throw Error(name+' refund did not settle')
}
async function createPaid(name){
  const user=await api('POST','/auth/login',200,null,{username:shared,password})
  const o=await api('POST','/orders',201,user.token,{requestId:rid(name+'-order'),sessionCode:sc(name),ticketTypeCode:'ADULT',quantity:2,expectedUnitPriceFen:8000,expectedPolicyCode:'FULL_REFUND_BEFORE_START'})
  await api('POST','/orders/'+o.orderNo+'/mock-payment',200,user.token,{requestId:rid(name+'-payment'),amountFen:16000})
  return verify(name,'PAID')
}
async function cameraOpen(){
  if(cameraPage)return {alreadyOpen:true}
  cameraBrowser=(await launchBrowser(resolvePlaywright().module.chromium,{headed:true})).browser
  cameraContext=await cameraBrowser.newContext({viewport:{width:1280,height:900},permissions:['camera']})
  cameraPage=await cameraContext.newPage();cameraPage.setDefaultTimeout(12000);await cameraPage.goto(adminWeb)
  await cameraPage.getByRole('button',{name:'核销台',exact:true}).click();await cameraPage.getByLabel('核销员账号').fill(checker);await cameraPage.getByLabel('口令').fill(password);await cameraPage.getByRole('button',{name:'进入核销台'}).click();await cameraPage.getByText(/当前核销员/).waitFor()
  const device=await cameraPage.evaluate(async()=>{const s=await navigator.mediaDevices.getUserMedia({video:true,audio:false});const t=s.getVideoTracks()[0];const settings=t.getSettings();const result={label:t.label,width:settings.width,height:settings.height,frameRate:settings.frameRate,videoTracks:s.getVideoTracks().length,audioTracks:s.getAudioTracks().length};s.getTracks().forEach(x=>x.stop());return result})
  assert(device.videoTracks===1&&device.audioTracks===0&&device.width>0);note('T10 实体摄像头设备获取成功',device);return device
}
async function cameraStatus(){
  const o=one('CAMERA');return {order:o,progress:cameraPage?await cameraPage.locator('.result-grid .progress').textContent().catch(()=>null):null,video:cameraPage?await cameraPage.evaluate(()=>{const v=document.querySelector('video');return {exists:!!v,active:!!v?.srcObject?.getVideoTracks().some(t=>t.readyState==='live')}}):null}
}
async function cameraConfirm(ordinal){
  assert(cameraPage);await cameraPage.getByRole('button',{name:'确认核销',exact:true}).waitFor({timeout:12000})
  await cameraPage.getByRole('button',{name:'确认核销',exact:true}).click();await cameraPage.locator('.result-grid .progress').filter({hasText:ordinal+'/2'}).waitFor()
  const o=one('CAMERA');assert.equal(o.redemptions,ordinal);assert.deepEqual([o.available,o.reserved,o.sold],[4,0,2])
  const confirmations=events.filter(e=>e.path.endsWith('/checker/redemptions/confirm')&&[200,201].includes(e.status));assert.equal(confirmations.length,ordinal)
  // Camera origin is local UI state; the shared confirmation HTTP contract has no source field.
  await cameraPage.getByRole('button',{name:'扫描下一张'}).waitFor()
  const masked=cameraPage.locator('.result-grid code, .preview-grid code, input');await cameraPage.screenshot({path:path.join(output,`camera-progress-${ordinal}.png`),fullPage:true,mask:[masked]});note('T10 实体摄像头逐票确认 '+ordinal+'/2',o);return o
}
async function publishClosure(kind){
  const user=await api('POST','/auth/login',200,null,{username:shared,password})
  const p=await api('POST','/admin/closures/preview',200,admin.token,{attractionCode:code(closureScene),kind,startsAt:bj(-60_000),endsAt:bj(90*60_000),reason:'M5.9 真机临时公告',notice:'本轮真机测试'})
  closure=(await api('POST','/admin/closures',200,admin.token,{requestId:rid('closure-'+kind),version:p.version,digest:p.digest,input:p.input})).announcement
  const order=await api('GET','/orders/'+one(closureScene).orderNo,200,user.token);note('T13 实际发布 '+kind,{id:closure.id,version:closure.controlVersion,orderStatus:order.status,restrictions:order.restrictions});return {closureId:closure.id,order:order.orderNo,kind}
}
async function command(c) {
  switch(c.action){
    case 'snapshot':return state()
    case 'approve':return approve(c.scene)
    case 'reject':return approve(c.scene,true)
    case 'verify':{const o=verify(c.scene,c.status);note(c.scene+' 数据库对账',o);return o}
    case 'desktop-origins':{
      await desktopCreate('X03',true);await desktopCreate('X05',true);await desktopCreate('X01',false);return state()
    }
    case 'weak-x02':weakDrop=true;return {armed:true}
    case 'release-x02':weakDrop=false;return {released:true,dropped:events.filter(e=>e.responseDropped).length}
    case 'camera-open':return cameraOpen()
    case 'camera-start':await cameraPage.getByRole('button',{name:'开启摄像头扫码'}).click();return {started:true}
    case 'camera-next':await cameraPage.getByRole('button',{name:'扫描下一张'}).click();return {started:true}
    case 'camera-confirm':return cameraConfirm(Number(c.ordinal))
    case 'camera-status':return cameraStatus()
    case 'camera-stop':{await cameraPage.getByRole('button',{name:'停止扫码'}).click();const result=await cameraStatus();assert.equal(result.video.active,false);note('T10 停止扫描后视频轨道释放',result);return result}
    case 'camera-reject':{await cameraPage.getByText('当前不可核销',{exact:true}).waitFor();const o=one('CAMERA');assert.equal(o.redemptions,2);note('T10 二次复扫拒绝且仍只有两凭证',o);return o}
    case 'publish-closure':return publishClosure(c.kind)
    case 'release-closure':{assert(closure);const result=await api('POST',`/admin/closures/${closure.id}/reopen`,200,admin.token,{requestId:rid('release-'+closure.id),version:closure.controlVersion,reason:'M5.9 真机测试解除'});note('T13 原公告实际解除',{id:closure.id,status:result.announcement.state});closure=null;return result.announcement}
    case 'device-observation':{note(c.name,{device:c.device,observed:c.observed});return {recorded:true}}
    case 'events':return events.slice(-Number(c.count||40))
    case 'desktop-resolve':{
      await onDesktopOrder(c.scene,async page=>{
        if(c.scene==='X02'){
          await page.getByRole('button',{name:/模拟支付/}).click();await page.getByText(/支付成功 ·/).waitFor({state:'visible'})
          note('X02 电脑新会话续付',verify('X02','PAID'))
        }else if(c.scene==='X04'){
          await page.getByRole('link',{name:'查看电子票'}).click()
          const qr=page.getByRole('img',{name:'入园二维码'});await qr.waitFor({state:'visible'})
          const first=await page.locator('.pass code').innerText()
          await page.getByRole('button',{name:/下一张未用票/}).click()
          await page.waitForFunction(old=>document.querySelector('.pass code')?.textContent!==old,first)
          await qr.waitFor({state:'visible'})
          note('X04 电脑新会话逐张取票',verify('X04','PAID'))
        }else if(c.scene==='X06'){
          await page.getByLabel('退票原因').fill('M5.9 跨端整单退票');await page.getByRole('button',{name:'申请整单退票'}).click()
          await page.getByRole('heading',{name:'退票审核中'}).waitFor({state:'visible'})
          note('X06 电脑新会话申请退票',one('X06'))
        }
      })
      if(c.scene==='X06')return approve('X06')
      return state()
    }
    case 'confirm-desktop-origin':{
      for(const name of ['X01','X03','X05'])await onDesktopOrder(name,async page=>{
        const expected=name==='X05'?'已退款':'已支付'
        await page.getByRole('heading',{name:expected,exact:true}).waitFor({state:'visible'})
        note(name+' 原电脑刷新确认',verify(name,name==='X05'?'REFUNDED':'PAID'))
      })
      return state()
    }
    case 'expiry-fixture':{
      const now=Date.now()
      await seed('WXEXPIRE',sceneNames.WXEXPIRE,{startsAt:bj(10*60_000),endsAt:bj(60*60_000),cutoff:bj(90_000)})
      const user=await api('POST','/auth/login',200,null,{username:shared,password})
      await api('POST','/orders',201,user.token,{requestId:rid('expire-order'),sessionCode:sc('WXEXPIRE'),ticketTypeCode:'ADULT',quantity:2})
      return one('WXEXPIRE')
    }
    case 'extra-pending':{
      const user=await api('POST','/auth/login',200,null,{username:shared,password})
      for(const name of ['WXCANCEL','WXREJECT']){
        const o=await api('POST','/orders',201,user.token,{requestId:rid(name+'-order'),sessionCode:sc(name),ticketTypeCode:'ADULT',quantity:2})
        if(name==='WXREJECT')await api('POST','/orders/'+o.orderNo+'/mock-payment',200,user.token,{requestId:rid(name+'-pay'),amountFen:16000})
      }
      for(let i=1;i<=5;i++){
        const name='PAGE'+i
        await seed(name,'分页补充样本 '+i)
        const o=await api('POST','/orders',201,user.token,{requestId:rid(name+'-o'),sessionCode:sc(name),ticketTypeCode:'ADULT',quantity:2})
        await api('POST','/orders/'+o.orderNo+'/cancel',200,user.token,{requestId:rid(name+'-c')})
      }
      return state()
    }
    case 'expire-account':
      sql(`UPDATE account_sessions SET expires_at_utc=UTC_TIMESTAMP(6) WHERE account_id=(SELECT id FROM accounts WHERE username='${shared}')`)
      return {expired:true}
    case 'finish':stopped=true;return state()
    default:throw Error('unknown action')
  }
}
try{
  admin=await api('POST','/admin/auth/login',200,null,{username:opt['admin-user'],password:opt['admin-password']})
  assert.equal(sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='23' AND success=1"),'1')
  if(prior){
    timeForCamera=prior.timeForCamera
    assert.equal(one('CAMERA').redemptions,2);assert.equal(one('X04').status,'PAID');assert.equal(one('X06').status,'PAID')
    assert.equal(one('X01').status,'PAID');assert.equal(one('X02').status,'PAID');assert.equal(one('X05').status,'REFUNDED')
    await seed('CLOSURE2',sceneNames.CLOSURE2,{startsAt:bj(60*60_000),endsAt:bj(120*60_000),cutoff:bj(55*60_000)})
    await createPaid('CLOSURE2');note('中断后以同一 V23 隔离库恢复真机样本',state())
  }else{
    const T=Math.ceil(Date.now()/60000)*60000-Date.now();timeForCamera=bj(T+15*60_000)
    for(const [name,label] of Object.entries(sceneNames))if(!['WXEXPIRE','CAMERA','CLOSURE','CLOSURE2'].includes(name))await seed(name,label)
    await seed('CAMERA',sceneNames.CAMERA,{startsAt:timeForCamera,endsAt:bj(T+75*60_000),cutoff:bj(T+10*60_000)})
    await seed('CLOSURE',sceneNames.CLOSURE,{startsAt:bj(60*60_000),endsAt:bj(120*60_000),cutoff:bj(55*60_000)})
    await api('PUT','/admin/attractions/'+code('NEARBY')+'/reference-point',200,admin.token,{enabled:true,version:0,longitude:119.296623,latitude:26.081958,coordinateSystem:'GCJ-02',source:'已获准三坊七巷参考点'})
    await gallery('MOBILE1');await gallery('X02')
    for(const username of [shared,other])await api('POST','/auth/register',201,null,{username,password})
    for(const name of ['CAMERA','CLOSURE','MESSAGE','NEARBY'])await createPaid(name)
    await api('POST','/admin/checkers',201,admin.token,{requestId:rid('checker'),username:checker,password,attractionCodes:[code('CAMERA')]})
  }
  web=await serve('127.0.0.1',0,false)
  adminWeb=await serve('127.0.0.1',0,false,adminDist)
  const lan=await serve(host,port,true)
  fs.writeFileSync(path.join(output,'handoff.json'),JSON.stringify({lan,date,mobile,shared,other,password,timeForCamera,checker,adminWeb},null,2),{flag:'wx'})
  console.log('READY '+lan)
  const handled=new Set()
  const deadline=Date.now()+90*60_000
  while(!stopped&&Date.now()<deadline){
    for(const file of fs.readdirSync(control).filter(n=>/^cmd-[0-9]+\.json$/.test(n)).sort()){
      if(handled.has(file))continue
      handled.add(file)
      try{const c=JSON.parse(fs.readFileSync(path.join(control,file),'utf8'));const result=await command(c)
        fs.writeFileSync(path.join(control,file.replace('cmd-','result-')),JSON.stringify({ok:true,result},null,2),{flag:'wx'})
      }catch(e){fs.writeFileSync(path.join(control,file.replace('cmd-','result-')),JSON.stringify({ok:false,error:e.message},null,2),{flag:'wx'})}
    }
    await sleep(500)
  }
  if(!stopped)failure='Device session timed out'
}catch(e){failure=e.message;console.error(failure)}
finally{
  const finalState=admin?state():[]
  if(browser)await browser.close()
  if(cameraBrowser)await cameraBrowser.close()
  for(const server of servers){server.closeAllConnections();await new Promise(ok=>server.close(ok))}
  fs.writeFileSync(opt.evidence,JSON.stringify({mode:'V23 candidate; real LAN device and desktop browser',date,checks,events,
    finalState,failure:failure||null},null,2),{flag:'wx'})
}
if(failure)process.exitCode=1
