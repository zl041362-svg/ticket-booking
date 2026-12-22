import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { deflateSync } from 'node:zlib'

const opts=Object.fromEntries(process.argv.slice(2).map(arg=>arg.match(/^--([^=]+)=(.*)$/)?.slice(1)).filter(Boolean))
const base=new URL(opts['base-url']), folder=path.dirname(opts.evidence), phase=process.env.TICKET_M59_UPGRADE_PHASE
assert.equal(base.hostname,'127.0.0.1');assert.equal(opts.db,'ticket_booking_m31')
const checks=[];let failure
const hash=value=>createHash('sha256').update(value).digest('hex')
const note=(name,detail)=>{checks.push({name,detail});console.log('PASS '+name)}
function sql(query){return execFileSync(opts.mysql,['--no-defaults','--protocol=TCP','-h','127.0.0.1','-P',opts['mysql-port'],'-u',opts.user,'--default-character-set=utf8mb4','--batch','--raw','-N',opts.db,'-e',query],{encoding:'utf8',env:{...process.env,MYSQL_PWD:opts.password}}).trim()}
function rows(query){const output=sql(query);return {rows:output?output.split(/\r?\n/).length:0,sha256:hash(output)}}
async function api(method,url,status,token,body){const res=await fetch(new URL('/api/v1'+url,base),{method,headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body&&!(body instanceof FormData)?{'Content-Type':'application/json'}:{})},body:body instanceof FormData?body:body?JSON.stringify(body):undefined});assert.equal(res.status,status,method+' '+url);return status===204?null:res.json()}
const login=(user,password,role='')=>api('POST',role+'/auth/login',200,null,{username:user,password})
const admin=()=>login(opts['admin-user'],opts['admin-password'],'/admin')
const report=(token,mode,date)=>api('GET',`/admin/reports?mode=${mode}&date=${date}&attractionCode=M31A&sessionCode=M31-AM-001`,200,token)
function migration(){const source=sql("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL AND success=1 ORDER BY installed_rank");return {versions:source.split(/\r?\n/).map(line=>line.split('\t')),repeatables:Number(sql('SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NULL AND success=1')),failed:Number(sql('SELECT COUNT(*) FROM flyway_schema_history WHERE success=0'))}}
function historical(){const s="(SELECT id FROM visit_sessions WHERE code='M31-AM-001')",o=`(SELECT id FROM ticket_orders WHERE session_id=${s})`,site="(SELECT id FROM attractions WHERE code='M31A')";return {
  orders:rows(`SELECT * FROM ticket_orders WHERE session_id=${s} ORDER BY id`),
  payments:rows(`SELECT * FROM mock_payments WHERE order_id IN ${o} ORDER BY id`),
  tickets:rows(`SELECT * FROM electronic_tickets WHERE order_id IN ${o} ORDER BY id`),
  ticketEvents:rows(`SELECT e.* FROM electronic_ticket_events e JOIN electronic_tickets t ON t.id=e.ticket_id WHERE t.order_id IN ${o} ORDER BY e.id`),
  refunds:rows(`SELECT * FROM refund_transactions WHERE order_id IN ${o} ORDER BY id`),
  refundRequests:rows(`SELECT * FROM refund_requests WHERE order_id IN ${o} ORDER BY id`),
  redemptions:rows(`SELECT r.* FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id WHERE t.order_id IN ${o} ORDER BY r.id`),
  quota:rows(`SELECT * FROM visit_sessions WHERE id=${s}`),quotaLedger:rows(`SELECT * FROM session_quota_events WHERE session_id=${s} ORDER BY id`),
  transitions:rows(`SELECT * FROM order_state_transitions WHERE order_id IN ${o} ORDER BY id`),
  closes:rows(`SELECT * FROM report_closes WHERE attraction_id=${site} ORDER BY business_date,session_scope`)
}}
async function historicalReports(token){
  const d1=await report(token,'TRADE','2026-12-20'),d2=await report(token,'TRADE','2026-12-21'),visit=await report(token,'VISIT','2026-12-21')
  const c1=await report(token,'AS_OF','2026-12-20'),c2=await report(token,'AS_OF','2026-12-21')
  assert.equal(d1.summary.netFen,16000); assert.equal(d2.summary.netFen,-6000);assert.equal(visit.summary.netFen,10000)
  assert.equal(c1.closeStatus,'CONFIRMED');assert.equal(c2.closeStatus,'CONFIRMED');assert.equal(c1.historyDrift,false);assert.equal(c2.historyDrift,false)
  return {d1:d1.summary,d2:d2.summary,visit:visit.summary,d1Closed:c1.recorded,d2Closed:c2.recorded}
}
function png(r,g,b){
  function crc(buffer){let c=0xffffffff;for(const byte of buffer){c^=byte;for(let i=0;i<8;i++)c=(c>>>1)^((c&1)?0xedb88320:0)}return (c^0xffffffff)>>>0}
  function chunk(name,data){const type=Buffer.from(name);const out=Buffer.alloc(data.length+12);out.writeUInt32BE(data.length);type.copy(out,4);data.copy(out,8);out.writeUInt32BE(crc(Buffer.concat([type,data])),8+data.length);return out}
  const header=Buffer.alloc(13);header.writeUInt32BE(32);header.writeUInt32BE(32,4);header[8]=8;header[9]=2
  const pixels=Buffer.alloc(32*(1+32*3));for(let y=0;y<32;y++)for(let x=0;x<32;x++){let i=y*97+1+x*3;pixels[i]=r;pixels[i+1]=g;pixels[i+2]=b}
  return Buffer.concat([Buffer.from([137,80,78,71,13,10,26,10]),chunk('IHDR',header),chunk('IDAT',deflateSync(pixels)),chunk('IEND',Buffer.alloc(0))])
}
async function mediaDigest(url){const res=await fetch(new URL(url,base));assert.equal(res.status,200);return hash(Buffer.from(await res.arrayBuffer()))}
const bj=minutes=>new Date(Date.now()+8*3600000+minutes*60000).toISOString().slice(0,19)+'+08:00'
const sleep=ms=>new Promise(ok=>setTimeout(ok,ms))
async function until(fn,label){let start=Date.now();while(Date.now()-start<60000){const data=await fn();if(data)return {data,elapsedMs:Date.now()-start};await sleep(500)}throw Error('等待超时 '+label)}
function currentFacts(){
  const site="(SELECT id FROM attractions WHERE code='M59RESTORE')",session="(SELECT id FROM visit_sessions WHERE code='M59RESTORE-AM')",order=`(SELECT id FROM ticket_orders WHERE session_id=${session})`,closure=`(SELECT id FROM attraction_closures WHERE attraction_id=${site})`
  return {orders:rows(`SELECT * FROM ticket_orders WHERE session_id=${session}`),payments:rows(`SELECT * FROM mock_payments WHERE order_id IN ${order}`),tickets:rows(`SELECT * FROM electronic_tickets WHERE order_id IN ${order} ORDER BY id`),
    quota:rows(`SELECT * FROM visit_sessions WHERE id=${session}`),quotaLedger:rows(`SELECT * FROM session_quota_events WHERE session_id=${session} ORDER BY id`),
    closure:rows(`SELECT * FROM attraction_closures WHERE attraction_id=${site}`),events:rows(`SELECT * FROM closure_events WHERE closure_id IN ${closure} ORDER BY id`),handling:rows(`SELECT * FROM closure_impacted_orders WHERE closure_id IN ${closure} ORDER BY id`),
    messages:rows(`SELECT * FROM visitor_messages WHERE order_id IN ${order} ORDER BY id`),images:rows("SELECT * FROM attraction_images WHERE attraction_id=(SELECT id FROM attractions WHERE code='M31A') ORDER BY id"),
    galleries:rows("SELECT * FROM attraction_galleries WHERE attraction_id=(SELECT id FROM attractions WHERE code='M31A')")}
}
try{
  const a=await admin(),m=migration();assert.equal(m.failed,0)
  if(phase==='legacy'){
    assert.deepEqual(m.versions.map(v=>Number(v[0])),Array.from({length:16},(_,i)=>i+1));assert.equal(m.repeatables,5)
    const facts=historical();assert.deepEqual([facts.orders.rows,facts.payments.rows,facts.tickets.rows,facts.refunds.rows,facts.redemptions.rows,facts.quotaLedger.rows,facts.closes.rows],[3,2,4,1,1,9,2])
    const reports=await historicalReports(a.token)
    fs.writeFileSync(path.join(folder,'legacy-baseline.json'),JSON.stringify({migration:m,facts,reports},null,2),{flag:'wx'})
    note('V16 真实跨日历史库、三单四票及两份历史收盘基线',{versions:16,repeatables:5,orders:3,tickets:4,closes:2,day2Net:reports.d2.netFen,visitNet:reports.visit.netFen})
  }else{
    const baseline=JSON.parse(fs.readFileSync(process.env.TICKET_M59_LEGACY_BASELINE,'utf8'))
    assert.deepEqual(m.versions.map(v=>Number(v[0])),Array.from({length:23},(_,i)=>i+1));assert.equal(m.repeatables,6)
    assert.deepEqual(m.versions.slice(0,16),baseline.migration.versions);assert.deepEqual(historical(),baseline.facts)
    assert.deepEqual(await historicalReports(a.token),baseline.reports)
    note('V16 到 V23 顺序迁移及历史原始字段、流水、凭证、收盘零差异',{versions:23,repeatables:6,versionedChecksumsPreserved:16,historicalTables:11})
    if(phase==='upgrade'){
      const images=[]
      for(const [i,color] of [[1,[32,100,150]],[2,[90,140,60]]]){
        const bytes=png(...color),form=new FormData();form.append('file',new Blob([bytes],{type:'image/png'}),`sample-${i}.png`)
        for(const [key,value] of Object.entries({alt:`恢复图${i}`,source:'验收脚本生成',license:'本次自制样例',usage:'DEMO'}))form.append(key,value)
        const image=await api('POST','/admin/attractions/M31A/images',201,a.token,form)
        images.push({id:image.id,alt:`恢复图${i}`,url:image.url,thumbnailUrl:image.thumbnailUrl,originalHash:hash(bytes)})
      }
      const gallery=await api('PUT','/admin/attractions/M31A/gallery',200,a.token,{requestId:'m59restore-gallery',version:0,coverId:images[1].id,images:images.map(({id,alt})=>({id,alt}))})
      assert.equal(gallery.coverId,images[1].id)
      for(const image of images){assert.equal(await mediaDigest(image.url),image.originalHash);image.thumbnailHash=await mediaDigest(image.thumbnailUrl)}
      const detail=await api('GET','/attractions/M31A',200);assert.deepEqual(detail.images.map(i=>i.id),images.map(i=>i.id));assert.equal(detail.coverUrl,images[1].thumbnailUrl)
      const site='M59RESTORE',session=site+'-AM',username='m59restore',password='M59-restore-synthetic-42'
      await api('POST','/admin/attractions',201,a.token,{requestId:'m59restore-site',code:site,name:'联合恢复验收',region:'演示地区',description:'V23恢复样本',openingHours:'08:00-18:00',notice:'演示',refundRule:'整单未用且开场前可退'})
      const start=bj(180),end=bj(270)
      await api('POST','/admin/sessions',201,a.token,{requestId:'m59restore-session',sessionCode:session,attractionCode:site,startsAt:start,endsAt:end,salesCutoffAt:bj(170),capacity:6,reason:'联合恢复验收'})
      await api('POST','/admin/sessions/'+session+'/ticket-types',201,a.token,{requestId:'m59restore-type',code:'ADULT',name:'普通票',unitPriceFen:8000,refundPolicyCode:'FULL_REFUND_BEFORE_START'})
      await api('POST','/auth/register',201,null,{username,password});const user=await login(username,password)
      const order=await api('POST','/orders',201,user.token,{requestId:'m59restore-order',sessionCode:session,ticketTypeCode:'ADULT',quantity:2,expectedUnitPriceFen:8000,expectedPolicyCode:'FULL_REFUND_BEFORE_START'})
      await api('POST','/orders/'+order.orderNo+'/mock-payment',200,user.token,{requestId:'m59restore-pay',amountFen:16000})
      const preview=await api('POST','/admin/closures/preview',200,a.token,{attractionCode:site,kind:'TEMPORARY_CLOSURE',startsAt:start,endsAt:bj(210),reason:'联合恢复验收',notice:'模拟公告'})
      const published=await api('POST','/admin/closures',200,a.token,{requestId:'m59restore-closure',version:preview.version,digest:preview.digest,input:preview.input})
      const id=published.announcement.id
      const ready=await until(async()=>{const [messages,follow]=await Promise.all([api('GET','/me/messages?limit=100',200,user.token),api('GET',`/admin/closures/${id}/orders`,200,a.token)]);return messages.items.filter(x=>['PAYMENT_SUCCEEDED','CLOSURE'].includes(x.type)).length===2&&follow.items[0]?.state==='PENDING'?{messages,follow}:null},'真实消息与跟进')
      await api('PUT',`/admin/closures/${id}/orders/${order.orderNo}/handling`,200,a.token,{requestId:'m59restore-handling',version:ready.data.follow.items[0].version,state:'IN_PROGRESS',assignee:'验收负责人',opinion:'联合恢复演练'})
      assert.deepEqual(historical(),baseline.facts);assert.deepEqual(await historicalReports(a.token),baseline.reports)
      note('叠加实际图片、交易、消息及闭园跟进后跨日报表和已收盘事实一致',{day2Net:-6000,visitNet:10000,images:2,messages:2,followup:1,elapsedMs:ready.elapsedMs})
      fs.writeFileSync(path.join(folder,'restore-baseline.json'),JSON.stringify({migration:m,current:currentFacts(),images,orderNo:order.orderNo,username,password,closureId:id},null,2),{flag:'wx'})
    }else{
      assert.equal(phase,'restore');const backup=JSON.parse(fs.readFileSync(process.env.TICKET_M59_RESTORE_BASELINE,'utf8'))
      assert.deepEqual(m,backup.migration);assert.deepEqual(currentFacts(),backup.current)
      const user=await login(backup.username,backup.password),order=await api('GET','/orders/'+backup.orderNo,200,user.token)
      assert.equal(order.status,'PAID');assert.equal((await api('GET','/orders/'+backup.orderNo+'/issuance',200,user.token)).tickets.length,2)
      assert.equal((await api('GET',`/admin/closures/${backup.closureId}/orders`,200,a.token)).items[0].state,'IN_PROGRESS')
      const imageChecks=[]
      for(const image of backup.images){const original=await mediaDigest(image.url),thumb=await mediaDigest(image.thumbnailUrl);assert.equal(original,image.originalHash);assert.equal(thumb,image.thumbnailHash);imageChecks.push({original,thumb})}
      assert.deepEqual(historical(),baseline.facts);assert.deepEqual(await historicalReports(a.token),baseline.reports)
      note('数据库和图片同一备份时点恢复、重启无重复造数、业务与图片 SHA-256 零差异',{historical:11,current:Object.keys(backup.current).length,images:imageChecks,orderStatus:'PAID',migrationCount:29})
    }
  }
}catch(error){failure=error.message;console.error(error.stack||failure)}finally{fs.writeFileSync(opts.evidence,JSON.stringify({phase,checks,failure:failure||null},null,2),{flag:'wx'})}
if(failure)process.exitCode=1
