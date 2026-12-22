// Real HTTP, production Chrome and WeChat developer-tools simulator. No phone claims.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import { createHash, randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
const require = createRequire(import.meta.url)
const { resolvePlaywright, launchBrowser, sleep, waitUntil } = require('../m55/web/lib/common.cjs')
const opt = Object.fromEntries(process.argv.slice(2).map(arg => /^--([^=]+)=(.*)$/.exec(arg).slice(1)))
const base = new URL(opt['base-url']), folder = path.dirname(opt.evidence)
const repo = fileURLToPath(new URL('../../../', import.meta.url))
const dist = path.resolve(process.env.TICKET_M59_WEB_BUILD)
const automator = require(process.env.TICKET_M59_AUTOMATOR || path.join(repo, '草稿/weixing-build/node_modules/miniprogram-automator'))
const origin = 'http://127.0.0.1:18138'
assert.equal(base.hostname, '127.0.0.1'); assert.equal(opt.db, 'm55verify')
const checks = [], layouts = [], events = []
const suffix = randomUUID().slice(0,8)
let username = 'm59tour'+suffix, password = 'Demo59-'+suffix
const rid = n => 'm59-'+suffix+'-'+n
const code = n => 'QA59-'+n, sc = n => code(n)+'-AM', label = n => n==='NEARBY'?'三坊七巷':'联合验收 '+n
const bj = ms => new Date(Date.now()+ms+8*3600_000).toISOString().slice(0,19)+'+08:00'
const starts = bj(24*3600_000), date = starts.slice(0,10)
const hash = s => createHash('sha256').update(s).digest('hex')
let browser, mini, server, admin, failure, drop = false, brokenMedia = false
const note = (name, detail) => { checks.push({name,detail}); console.log('PASS '+name) }
async function api(method, url, status, token, body) {
  const res = await fetch(new URL('/api/v1'+url,base),{method, headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body?{'Content-Type':'application/json'}:{})},body:body?JSON.stringify(body):undefined})
  assert.equal(res.status,status,method+' '+url); return res.status===204?null:res.json()
}
function sql(query) {
  return execFileSync(opt.mysql,['--no-defaults','--protocol=TCP','-h','127.0.0.1','-P',opt['mysql-port'],'-u',opt.user,'-p'+opt.password,'--default-character-set=utf8mb4','-N','-B','--raw',opt.db,'-e',query],{encoding:'utf8',stdio:['ignore','pipe','pipe']}).trim()
}
function state(n) {
  const rows=sql(`SELECT JSON_OBJECT('orderNo',o.order_no,'status',o.status,'quantity',o.quantity,'amount',o.total_price_fen,
  'available',s.available_count,'reserved',s.reserved_count,'sold',s.sold_count,
  'payments',(SELECT count(*) FROM mock_payments p WHERE p.order_id=o.id),
  'tickets',(SELECT count(*) FROM electronic_tickets t WHERE t.order_id=o.id),
  'voided',(SELECT count(*) FROM electronic_tickets t WHERE t.order_id=o.id AND t.status='VOID'),
  'refunds',(SELECT count(*) FROM refund_transactions r WHERE r.order_id=o.id),
  'refundAmount',(SELECT COALESCE(sum(r.amount_fen),0) FROM refund_transactions r WHERE r.order_id=o.id),
  'refundNo',(SELECT r.refund_no FROM refund_requests r WHERE r.order_id=o.id ORDER BY r.attempt_no DESC LIMIT 1))
  FROM ticket_orders o JOIN visit_sessions s ON s.id=o.session_id WHERE o.session_code='${sc(n)}'`)
  assert(rows&&!rows.includes('\n'),n+' one order'); return JSON.parse(rows)
}
function verify(n,status) {
  const o=state(n); assert.equal(o.status,status,n); assert.deepEqual([o.quantity,o.amount],[2,16000]);
  if(status==='PENDING_PAYMENT')assert.deepEqual([o.available,o.reserved,o.sold,o.payments,o.tickets],[4,2,0,0,0])
  if(status==='PAID')assert.deepEqual([o.available,o.reserved,o.sold,o.payments,o.tickets,o.refunds],[4,0,2,1,2,0])
  if(status==='REFUNDED')assert.deepEqual([o.available,o.reserved,o.sold,o.payments,o.tickets,o.voided,o.refunds,o.refundAmount],[6,0,0,1,2,2,1,16000])
  return o
}
async function seed(n) {
  await api('POST','/admin/attractions',201,admin.token,{requestId:rid(n),code:code(n),name:label(n),region:'验收区',description:'同一候选联合验收',openingHours:'08:00-18:00',notice:'模拟交易',refundRule:'未使用整单、场次前可退'})
  await api('POST','/admin/sessions',201,admin.token,{requestId:rid(n+'-s'),sessionCode:sc(n),attractionCode:code(n),startsAt:n==='GALLERY'?date+'T09:00:00+08:00':starts,endsAt:n==='GALLERY'?date+'T10:00:00+08:00':bj(25*3600_000),salesCutoffAt:n==='GALLERY'?date+'T08:30:00+08:00':bj(23*3600_000),capacity:6,reason:'联合验收'})
  await api('POST','/admin/sessions/'+sc(n)+'/ticket-types',201,admin.token,{requestId:rid(n+'-t'),code:'ADULT',name:'普通票',unitPriceFen:8000,refundPolicyCode:'FULL_REFUND_BEFORE_START'})
}
async function serve(){
  server=http.createServer((req,res)=>{
    const url=new URL(req.url,base)
    if(brokenMedia&&url.pathname.startsWith('/api/v1/media/')){events.push({method:req.method,path:url.pathname,status:404,injected:true});res.writeHead(404);res.end();return}
    if(url.pathname.startsWith('/api/')){
      let request=[];req.on('data',chunk=>request.push(chunk));req.on('end',()=>{
        const payload=Buffer.concat(request);let data;try{data=JSON.parse(payload)}catch{}
        const began=performance.now()
        const upstream=http.request(url,{method:req.method,headers:{...req.headers,host:base.host}},response=>{
          const event={method:req.method,path:url.pathname,status:response.statusCode}; events.push(event)
          if(url.pathname.endsWith('/nearby')){
            const parts=[];response.on('data',c=>parts.push(c));response.on('end',()=>{
              const bytes=Buffer.concat(parts),v=JSON.parse(bytes)
              Object.assign(event,{category:url.searchParams.get('category'),radius:url.searchParams.get('radius'),durationMs:Math.round(performance.now()-began),outcome:v.status,source:v.source,simulated:v.simulated,copyAllowed:v.copyAllowed,items:v.items?.length})
              res.writeHead(response.statusCode,response.headers);res.end(bytes)
            });return
          }
          if(drop&&req.method==='POST'&&url.pathname==='/api/v1/orders'&&data?.sessionCode===sc('X02')&&[200,201].includes(response.statusCode)){
            response.resume();response.on('end',()=>{event.dropped=true;event.requestId=data.requestId;res.destroy()});return
          }
          res.writeHead(response.statusCode,response.headers);response.pipe(res)
        });upstream.on('error',()=>{if(!res.headersSent)res.writeHead(502);res.end()});upstream.end(payload)
      });return
    }
    const file=path.resolve(dist,'.'+(url.pathname==='/'?'/index.html':url.pathname))
    if(!file.startsWith(dist+path.sep)||!fs.existsSync(file)||!fs.statSync(file).isFile()){res.writeHead(404);res.end();return}
    res.setHeader('Content-Type',({'.html':'text/html; charset=utf-8','.js':'text/javascript','.css':'text/css'})[path.extname(file)]||'application/octet-stream');fs.createReadStream(file).pipe(res)
  });await new Promise((ok,bad)=>{server.once('error',bad);server.listen(18138,'127.0.0.1',ok)})
}
async function webSession(width=1280){
  const ctx=await browser.newContext({viewport:{width,height:900}}),page=await ctx.newPage();page.setDefaultTimeout(12000)
  await page.goto(origin+'/#/login?to=orders');await page.getByLabel('用户名').fill(username);await page.getByLabel('密码').fill(password)
  await page.getByRole('button',{name:'登录',exact:true}).click();await page.waitForURL(/#\/orders$/);return {ctx,page}
}
async function webSelect(page,n){
  await page.goto(origin+'/#/attraction/'+code(n)+'?date='+date)
  await page.getByRole('button',{name:'增加一张'}).click();await page.getByRole('button',{name:'立即预订'}).click()
  await page.getByRole('heading',{name:'确认订单'}).waitFor()
}
async function webCreate(n,paid){
  const {ctx,page}=await webSession();try{await webSelect(page,n);await page.getByRole('button',{name:'提交订单'}).click();await page.waitForURL(/#\/order\/TB-[0-9A-F]{32}$/)
    note(n+' 网页真实下单',verify(n,'PENDING_PAYMENT'));if(paid){await webPay(page);note(n+' 网页真实付款',verify(n,'PAID'))}
  }finally{await ctx.close()}
}
async function webPay(page){await page.getByRole('button',{name:/模拟支付/}).click();await page.getByText(/支付成功 ·/).waitFor()}
async function webOrder(n,fn){
  const {ctx,page}=await webSession();try{const row=page.locator('.order-row').filter({hasText:label(n)});await row.locator('button').click();await page.waitForURL(/#\/order\/TB-[0-9A-F]{32}$/);assert(page.url().includes(state(n).orderNo));return await fn(page)}finally{await ctx.close()}
}
async function webTickets(page){
  await page.getByRole('link',{name:'查看电子票'}).click();const qr=page.getByRole('img',{name:'入园二维码'}); await qr.waitFor()
  const first=await page.locator('.pass code').innerText();await page.getByRole('button',{name:/下一张未用票/}).click();await page.waitForFunction(v=>document.querySelector('.pass code')?.textContent!==v,first);await qr.waitFor()
  const second=await page.locator('.pass code').innerText();assert.notEqual(first,second);return [hash(first),hash(second)]
}
// Custom uni components appear as tagName "component" on the simulator bridge.
async function roots(page){return [page,...(await page.$$('[u-i]')).filter(e=>e.tagName==='component')]}
async function elements(page,selector){const out=[];for(const root of await roots(page))out.push(...await root.$$(selector));return out}
async function find(page,selector,pattern){
  return waitUntil(async()=>{for(const el of await elements(page,selector)){if(!pattern||pattern.test(await el.text()))return el}return null},15000,selector+' '+pattern,200)
}
async function tap(page,pattern){await (await find(page,'button',pattern)).tap()}
async function wxLogin(){
  await mini.callWxMethod('removeStorageSync','ticket-booking:auth');const page=await mini.reLaunch('/pages/orders/orders')
  const first=await find(page,'input');const inputs=await elements(page,'input');assert.equal(inputs.length,2);await first.input(username);await inputs[1].input(password);await tap(page,/^登录$/)
  await find(page,'.section-title',new RegExp(username));return page
}
async function wxOrder(n){
  const page=await wxLogin();const card=await find(page,'.card',new RegExp(label(n)));const btn=await card.$('button');assert(btn);await btn.tap()
  return waitUntil(async()=>{const p=await mini.currentPage();return p.path==='pages/order/order'?p:null},10000,'订单详情',200)
}
async function wxCreate(n,paid){
  await wxLogin();const page=await mini.reLaunch('/pages/index/index?code='+sc(n)+'&quantity=2&ticket=ADULT')
  if(n==='X02')drop=true
  await find(page,'.quantity',/^2$/);await sleep(500);await tap(page,/^提交订单$/)
  if(n==='X02'){const recovery=await find(page,'button',/^查原订单$/);drop=false;await recovery.tap();await find(page,'.section-title',/^订单详情$/);const dropped=events.filter(e=>e.dropped);assert(dropped.some(e=>e.status===201));assert.equal(new Set(dropped.map(e=>e.requestId)).size,1);note('T07 微信真实 201 响应丢失并回查原订单',verify(n,'PENDING_PAYMENT'))}
  const created=await waitUntil(()=>verify(n,'PENDING_PAYMENT'),15000,'本场订单写入',200)
  await find(page,'.order-no',new RegExp(created.orderNo));note(n+' 微信开发者工具真实下单',created)
  if(paid){await tap(page,/去支付/);const p=await waitUntil(async()=>{const p=await mini.currentPage();return p.path==='pages/order/order'?p:null},10000,'支付页',200);await wxPay(p);note(n+' 微信开发者工具真实付款',verify(n,'PAID'))}
}
async function wxPay(page){await tap(page,/^模拟支付\s/);await find(page,'.section-title',/^支付结果$/)}
async function wxTickets(page){
  const item=await find(page,'.ticket-item',/第 1 张/);await item.tap();const t=await waitUntil(async()=>{const p=await mini.currentPage();return p.path==='pages/ticket/ticket'?p:null},10000,'二维码页',200)
  await find(t,'canvas');const first=await (await find(t,'.ticket-code')).text();await tap(t,/下一张未用票/)
  const second=await waitUntil(async()=>{const e=await t.$('.ticket-code');const v=e&&await e.text();return v&&v!==first?v:null},10000,'第二张票',200);await find(t,'canvas');return [hash(first),hash(second)]
}
async function approve(n){
  const o=state(n); assert.equal(o.status,'REFUND_REVIEWING');assert(o.refundNo)
  await api('POST','/admin/refund-applications/'+o.refundNo+'/approval',202,admin.token,{requestId:rid('approve-'+n),reason:'模拟批准'})
  await waitUntil(()=>state(n).status==='REFUNDED',35000,'退款到账',500);note(n+' 原单全退并回补一次',verify(n,'REFUNDED'))
}
async function wxRefund(page){
  // Some DevTools versions omit the native dialog API in automation mode.
  // Simulate only the affirmative dialog callback; the real page submits to MySQL.
  const original=await mini.evaluate(()=>typeof wx.showModal)
  if(original==='function')await mini.mockWxMethod('showModal',{confirm:true,cancel:false,errMsg:'showModal:ok'})
  else await mini.evaluate(()=>{wx.showModal=options=>{const result={confirm:true,cancel:false,errMsg:'showModal:ok'};options.success?.(result);options.complete?.(result);return result}})
  try{await tap(page,/^申请整单退票$/);await find(page,'.frozen-card')}
  finally{if(original==='function')await mini.restoreWxMethod('showModal');else await mini.evaluate(()=>{delete wx.showModal})}
}
async function layout(){
  for(const width of [1440,1024,390,360]){
    const {ctx,page}=await webSession(width)
    const capture=async(name,locator)=>{
      await locator.waitFor();await locator.scrollIntoViewIfNeeded();const metrics=await page.evaluate(()=>({width:innerWidth,document:document.documentElement.scrollWidth,body:document.body.scrollWidth}))
      const bounds=await locator.boundingBox();assert(bounds);assert(metrics.document<=width&&metrics.body<=width,name+' overflow '+width);assert(bounds.x>=-1&&bounds.x+bounds.width<=width+1,name+' clipped '+width)
      const file=`layout-${width}-${name}.png`;await page.screenshot({path:path.join(folder,file),fullPage:true,mask:[page.locator('.pass code'),page.getByRole('img',{name:'入园二维码'})]})
      layouts.push({width,name,metrics,bounds,file,passed:true})
    }
    try{
      await page.goto(origin+'/#/');await capture('home',page.getByRole('button',{name:'搜索门票',exact:true}))
      await page.goto(origin+'/#/attraction/'+code('LAYOUT')+'?date='+date);await capture('calendar',page.getByRole('button',{name:'立即预订'}))
      await page.getByRole('button',{name:'立即预订'}).click();await capture('confirm',page.getByRole('button',{name:'提交订单'}))
      await page.goto(origin+'/#/order/'+state('LAYOUT').orderNo);await capture('cashier',page.getByRole('button',{name:/模拟支付/}))
      await page.goto(origin+'/#/orders');await capture('orders',page.locator('.order-row').first().locator('button'))
      await page.goto(origin+'/#/order/'+state('X03').orderNo);await page.getByRole('link',{name:'查看电子票'}).click();await capture('ticket',page.getByRole('img',{name:'入园二维码'}))
    }finally{await ctx.close()}
  }
  assert.equal(layouts.length,24);note('T15 生产网页四宽度六页面',{layoutChecks:24})
}
function assertNearbyResult(category){
    const result=events.filter(e=>e.path.endsWith('/nearby')).at(-1)
    assert.equal(result.category,category);assert.equal(result.status,200);assert.equal(result.outcome,'OK');assert.equal(result.simulated,false);assert.equal(result.copyAllowed,false);assert(result.items>0&&result.durationMs<=4000);return result
}
async function liveNearby(){
  assert.equal(process.env.TICKET_NEARBY_MODE,'amap');assert.equal(process.env.TICKET_NEARBY_AUTHORIZED,'true')
  await seed('NEARBY');await api('PUT','/admin/attractions/'+code('NEARBY')+'/reference-point',200,admin.token,{enabled:true,version:0,longitude:119.296623,latitude:26.081958,coordinateSystem:'GCJ-02',source:'已获准三坊七巷高德参考点'})
  const {ctx,page}=await webSession();try{
    await page.goto(origin+'/#/attraction/'+code('NEARBY')+'?date='+date)
    const panel=page.locator('.nearby-panel');await panel.getByRole('button',{name:'查看周边'}).click();await panel.locator('.nearby-item').first().waitFor();assert((await panel.innerText()).includes('数据来源 · 高德地图'));note('电脑景点实查餐饮',assertNearbyResult('DINING'))
    await page.getByRole('button',{name:'增加一张'}).click();await page.getByRole('button',{name:'立即预订'}).click();await page.getByRole('button',{name:'提交订单'}).click();await page.waitForURL(/#\/order\/TB-[0-9A-F]{32}$/);await webPay(page)
    await panel.getByRole('button',{name:'查看周边'}).click();await panel.locator('.nearby-item').first().waitFor();await panel.getByRole('button',{name:'住宿',exact:true}).click();await panel.locator('.nearby-item').first().waitFor();assert((await panel.innerText()).includes('数据来源 · 高德地图'));note('电脑支付成功实查住宿',assertNearbyResult('LODGING'))
  }finally{await ctx.close()}
  await liveNearbyMini()
}
async function liveNearbyMini(){
  await wxLogin();const detail=await mini.reLaunch('/pages/attraction/attraction?code='+code('NEARBY')+'&date='+date)
  await tap(detail,/^查看周边$/);await waitUntil(()=>events.some(e=>e.path.endsWith('/nearby')&&e.category==='DINING'&&e.outcome),10000,'默认餐饮响应',100)
  await tap(detail,/^住宿$/);await find(detail,'.nearby-item');await find(detail,'text',/数据来源.*高德地图/);note('微信模拟器景点实查住宿',assertNearbyResult('LODGING'))
  const order=await wxOrder('NEARBY');await tap(order,/^查看周边$/);await find(order,'.nearby-item');await find(order,'text',/数据来源.*高德地图/);note('微信模拟器订单实查餐饮',assertNearbyResult('DINING'))
  note('实查期间主交易对账',verify('NEARBY','PAID'))
}
async function gallery(){
  await seed('GALLERY')
  const pm=sc('GALLERY')+'-PM';await api('POST','/admin/sessions',201,admin.token,{requestId:rid('gallery-pm'),sessionCode:pm,attractionCode:code('GALLERY'),startsAt:date+'T13:00:00+08:00',endsAt:date+'T14:00:00+08:00',salesCutoffAt:date+'T12:30:00+08:00',capacity:4,reason:'联合日历验收'})
  for(const [session,ticket,price] of [[sc('GALLERY'),'STUDENT',5000],[pm,'ADULT',10000],[pm,'STUDENT',7000]])await api('POST','/admin/sessions/'+session+'/ticket-types',201,admin.token,{requestId:rid(session+ticket),code:ticket,name:ticket==='ADULT'?'普通票':'学生票',unitPriceFen:price,refundPolicyCode:'FULL_REFUND_BEFORE_START'})
  const images=[]
  for(let i=0;i<2;i++){
    const form=new FormData();form.append('file',new Blob([fs.readFileSync(path.join(repo,`docs/M5.2/验收证据/admin-fixture-${i}.png`))],{type:'image/png'}),'fixture.png')
    for(const [key,value] of Object.entries({alt:['联合晨光','联合暮色'][i],source:'项目组自制演示图片',license:'本地毕设演示',usage:'DEMO'}))form.append(key,value)
    const response=await fetch(new URL('/api/v1/admin/attractions/'+code('GALLERY')+'/images',base),{method:'POST',headers:{Authorization:'Bearer '+admin.token},body:form});assert.equal(response.status,201);const image=await response.json();images.push({id:image.id,alt:['联合晨光','联合暮色'][i]})
  }
  await api('PUT','/admin/attractions/'+code('GALLERY')+'/gallery',200,admin.token,{requestId:rid('gallery-order'),version:0,coverId:images[1].id,images})
  const detail=await api('GET','/attractions/'+code('GALLERY'),200);assert.deepEqual(detail.images.map(i=>i.id),images.map(i=>i.id));assert.equal(detail.coverUrl,detail.images[1].thumbnailUrl)
  const {ctx,page}=await webSession();try{
    await page.goto(origin+'/#/attraction/'+code('GALLERY')+'?date='+date);await page.getByText(/当日余 10 张/).waitFor();await page.getByAltText('联合晨光').waitFor();await page.getByRole('button',{name:'下一张',exact:true}).click();await page.getByAltText('联合暮色').waitFor()
    await wxLogin();let w=await mini.reLaunch('/pages/attraction/attraction?code='+code('GALLERY')+'&date='+date);await find(w,'.day-summary',/当日余 10 张/)
    const rendered=await elements(w,'image');assert.equal(rendered.length,2);assert.deepEqual(await Promise.all(rendered.map(e=>e.attribute('aria-label'))),['联合晨光','联合暮色'])
    note('T02 两端同日余十票，图片顺序与独立封面一致',{available:10,priceFen:5000,images:2})
    brokenMedia=true;await page.reload();await page.getByText(/当日余 10 张/).waitFor();await page.locator('.album .photo svg').waitFor()
    w=await mini.reLaunch('/pages/attraction/attraction?code='+code('GALLERY')+'&date='+date);await find(w,'.placeholder');assert(events.some(e=>e.injected))
    await page.getByRole('button',{name:/学生票/}).click();await page.getByLabel('张数').fill('6');await page.getByRole('button',{name:'立即预订'}).click();await page.getByRole('button',{name:'提交订单'}).click();await page.waitForURL(/#\/order\/TB-[0-9A-F]{32}$/);await webPay(page)
    assert.equal(sql(`SELECT CONCAT(o.quantity,',',o.total_price_fen,',',s.available_count,',',s.sold_count) FROM ticket_orders o JOIN visit_sessions s ON s.id=o.session_id WHERE o.session_code='${sc('GALLERY')}'`),'6,30000,0,6')
    brokenMedia=false;await page.goto(origin+'/#/attraction/'+code('GALLERY')+'?date='+date);await page.getByText(/当日余 4 张/).waitFor();w=await mini.reLaunch('/pages/attraction/attraction?code='+code('GALLERY')+'&date='+date);await find(w,'.day-summary',/当日余 4 张/)
    note('T02 真实坏图响应后仍成交六张学生票，两端余四票七十元起',{before:[10,5000],after:[4,7000],paid:30000})
  }finally{await ctx.close()}
}
async function desktopCapabilities(){
  for(const n of ['RACE','CANCEL','QUOTE','HISTORY'])await seed(n)
  const ctx=await browser.newContext({viewport:{width:1280,height:900}}),page=await ctx.newPage();page.setDefaultTimeout(12000)
  const register=async()=>{
    await page.goto(origin+'/#/login?to=orders');await page.getByRole('button',{name:'注册新账户'}).click()
    await page.getByLabel('用户名').fill(username);await page.getByLabel('密码').fill(password);await page.getByRole('button',{name:'注册并登录'}).click();await page.waitForURL(/#\/orders$/)
  }
  try{
    await register();note('U01 网页实际注册登录')
    await page.goto(origin+'/#/');await page.getByLabel('目的地').fill(label('QUOTE'));await page.getByLabel('游玩日期').fill(date);await page.getByRole('button',{name:'搜索门票'}).click()
    await page.getByLabel('仅看可预订').check();await page.getByLabel('起价排序').selectOption('PRICE_ASC')
    const site=page.locator('.place').filter({hasText:label('QUOTE')});await site.getByRole('button',{name:/查看场次/}).click();await page.getByRole('heading',{name:'游玩日期'}).waitFor();note('U02 网页真实目的地与日期查询、筛选排序及日历')
    await page.getByRole('button',{name:'增加一张'}).click();await page.getByRole('button',{name:'立即预订'}).click();await page.getByRole('heading',{name:'确认订单'}).waitFor()
    await api('PUT','/admin/sessions/'+sc('QUOTE')+'/ticket-types/ADULT',200,admin.token,{requestId:rid('quote-change'),name:'普通票',unitPriceFen:9000,refundPolicyCode:'FULL_REFUND_BEFORE_START'})
    await page.getByRole('button',{name:'提交订单'}).click();await page.getByRole('alert').waitFor();assert.equal(sql(`SELECT count(*) FROM ticket_orders WHERE session_code='${sc('QUOTE')}'`),'0')
    await page.getByRole('button',{name:'提交订单'}).click();await page.waitForURL(/#\/order\/TB-[0-9A-F]{32}$/);const quote=state('QUOTE');assert.deepEqual([quote.amount,quote.quantity,quote.reserved],[18000,2,2]);note('T08 网页旧报价拒绝、重新确认后锁定最新成交价',quote)
    await webCreate('CANCEL',false);await webOrder('CANCEL',async p=>{await p.getByRole('button',{name:'取消订单'}).click();await p.getByRole('heading',{name:'已关闭',exact:true}).waitFor()});const cancelled=state('CANCEL');assert.deepEqual([cancelled.status,cancelled.available,cancelled.reserved,cancelled.sold,cancelled.payments],['CLOSED',6,0,0,0]);note('U04 网页主动取消与真实库存回补',cancelled)
    await webCreate('RACE',false);const [a,b]=await Promise.all([webSession(),webSession()]);try{
      await Promise.all([a.page.goto(origin+'/#/order/'+state('RACE').orderNo),b.page.goto(origin+'/#/order/'+state('RACE').orderNo)])
      const pay=a.page.getByRole('button',{name:/模拟支付/}),cancel=b.page.getByRole('button',{name:'取消订单'});await Promise.all([pay.waitFor(),cancel.waitFor()]);await Promise.all([pay.click(),cancel.click()]);await waitUntil(()=>['PAID','CLOSED'].includes(state('RACE').status),10000,'互斥订单结果',200)
      const outcome=state('RACE');if(outcome.status==='PAID')verify('RACE','PAID');else assert.deepEqual([outcome.available,outcome.reserved,outcome.sold,outcome.payments,outcome.tickets],[6,0,0,0,0]);note('T05 两个真实网页会话同时付款和取消，一个有效结果',outcome)
    }finally{await a.ctx.close();await b.ctx.close()}
    const user=await api('POST','/auth/login',200,null,{username,password})
    for(let i=0;i<21;i++){
      const o=await api('POST','/orders',201,user.token,{requestId:rid('history-'+i),sessionCode:sc('HISTORY'),ticketTypeCode:'ADULT',quantity:1,expectedUnitPriceFen:8000,expectedPolicyCode:'FULL_REFUND_BEFORE_START'})
      await api('POST','/orders/'+o.orderNo+'/cancel',200,user.token,{requestId:rid('hist-cancel-'+i)})
    }
    await page.goto(origin+'/#/orders');await page.getByLabel('订单状态').selectOption('CLOSED');await page.getByRole('button',{name:'加载更多'}).waitFor();assert.equal(await page.locator('.order-row').count(),10)
    await page.getByRole('button',{name:'加载更多'}).click();await waitUntil(async()=>await page.locator('.order-row').count()===20,10000,'第二页',200)
    await page.getByRole('button',{name:'加载更多'}).click();await waitUntil(async()=>await page.locator('.order-row').count()>20,10000,'第三页',200)
    assert.equal(await page.getByRole('button',{name:'加载更多'}).count(),0)
    const no=state('CANCEL').orderNo;await page.getByLabel('订单号').fill(no);await page.getByRole('button',{name:'查询订单'}).click();await page.getByRole('heading',{name:'已关闭',exact:true}).waitFor();note('U05 网页实际筛选、首末页及按订单号查询')
    await page.getByRole('button',{name:'退出登录',exact:true}).click();await page.goto(origin+'/#/order/'+no);await page.getByRole('heading',{name:'欢迎回来'}).waitFor();assert.equal(await page.getByText(no,{exact:true}).count(),0);note('U01 网页退出后原私有订单必须重新登录')
  }finally{await ctx.close()}
}
try{
  admin=await api('POST','/admin/auth/login',200,null,{username:opt['admin-user'],password:opt['admin-password']})
  const mode=process.env.TICKET_M59_JOURNEY_MODE
  if(mode==='refresh'||mode==='nearby-resume'){
    username=sql("SELECT username FROM accounts WHERE username LIKE 'm59tour%'");assert.match(username,/^m59tour[a-f0-9]{8}$/);password='Demo59-'+username.slice(7)
  }else if(mode!=='desktop')await api('POST','/auth/register',201,null,{username,password})
  await serve();browser=(await launchBrowser(resolvePlaywright().module.chromium)).browser
  if(mode!=='desktop')mini=await automator.connect({wsEndpoint:process.env.TICKET_M59_MINI_WS||'ws://127.0.0.1:9424'})
  if(mode==='desktop'){await desktopCapabilities()}
  else if(mode==='nearby'){await liveNearby()}
  else if(mode==='nearby-resume'){assert.equal(process.env.TICKET_NEARBY_MODE,'amap');await liveNearbyMini()}
  else if(mode==='gallery'){await gallery()}
  else if(mode==='refresh'){
    await webOrder('X01',p=>p.getByRole('heading',{name:'已支付',exact:true}).waitFor());note('X01 原电脑端重新登录刷新',verify('X01','PAID'))
    await find(await wxOrder('X02'),'.section-title',/^支付结果$/);note('X02 原微信端重新登录刷新',verify('X02','PAID'))
    await find(await wxOrder('X05'),'.refunded-card');note('X05 微信端查已退款',verify('X05','REFUNDED'))
    await webOrder('X06',p=>p.getByRole('heading',{name:'已退款',exact:true}).waitFor());note('X06 电脑端查已退款',verify('X06','REFUNDED'))
  }
  else {
  for(const n of ['X01','X02','X03','X04','X05','X06','LAYOUT'])await seed(n)
  await webCreate('X03',true);await webCreate('LAYOUT',false);await layout()
  await webCreate('X01',false);await wxPay(await wxOrder('X01'));note('X01 微信续付',verify('X01','PAID'))
  await wxCreate('X02',false);await webOrder('X02',webPay);note('X02 网页续付',verify('X02','PAID'))
  const x3=await wxTickets(await wxOrder('X03'));assert.deepEqual(x3,await webOrder('X03',webTickets));note('X03 两端两张票码摘要一致',{...verify('X03','PAID'),digests:x3})
  await wxCreate('X04',true);const x4=await webOrder('X04',webTickets);assert.deepEqual(x4,await wxTickets(await wxOrder('X04')));note('X04 两端两张票码摘要一致',{...verify('X04','PAID'),digests:x4})
  await webCreate('X05',true);let page=await wxOrder('X05');await wxRefund(page);await approve('X05');await webOrder('X05',p=>p.getByRole('heading',{name:'已退款',exact:true}).waitFor())
  await wxCreate('X06',true);await webOrder('X06',async p=>{await p.getByLabel('退票原因').fill('联合验收整单退票');await p.getByRole('button',{name:'申请整单退票'}).click();await p.getByRole('heading',{name:'退票审核中'}).waitFor()});await approve('X06');await find(await wxOrder('X06'),'.refunded-card')
  }
}catch(error){failure=error.message;console.error(error.stack||failure)}finally{
  if(mini){await mini.callWxMethod('removeStorageSync','ticket-booking:auth').catch(()=>{});await mini.disconnect()}
  if(browser)await browser.close();if(server){server.closeAllConnections();await new Promise(ok=>server.close(ok))}
  fs.writeFileSync(opt.evidence,JSON.stringify({checks,layouts,events,device:'WeChat developer tools simulator',failure:failure||null},null,2),{flag:'wx'})
}
if(failure)process.exitCode=1
