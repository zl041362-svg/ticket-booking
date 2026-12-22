// Exercise the real browser permission layer against the physical-test backend.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import {createRequire} from 'node:module'
const require=createRequire(import.meta.url)
const {resolvePlaywright,launchBrowser}=require('../m55/web/lib/common.cjs')
const handoff=path.resolve(process.argv[2]);const info=JSON.parse(fs.readFileSync(handoff,'utf8'))
assert.equal(new URL(info.adminWeb).hostname,'127.0.0.1')
const out=path.dirname(handoff)
let browser, context, result
try{
  browser=(await launchBrowser(resolvePlaywright().module.chromium)).browser
  context=await browser.newContext({viewport:{width:1280,height:900}})
  const page=await context.newPage();await page.goto(info.adminWeb);page.setDefaultTimeout(12000)
  const cdp=await context.newCDPSession(page)
  const target=(await cdp.send('Target.getTargetInfo')).targetInfo
  await cdp.send('Browser.setPermission',{permission:{name:'camera'},setting:'denied',origin:info.adminWeb,browserContextId:target.browserContextId})
  const permission=await page.evaluate(async()=>(await navigator.permissions.query({name:'camera'})).state)
  assert.equal(permission,'denied')
  await page.getByRole('button',{name:'核销台',exact:true}).click()
  await page.getByLabel('核销员账号').fill(info.checker);await page.getByLabel('口令').fill(info.password)
  await page.getByRole('button',{name:'进入核销台'}).click()
  await page.getByRole('button',{name:'开启摄像头扫码'}).click()
  await page.getByText(/摄像头权限未获准/).waitFor()
  const fallback={manual:await page.getByLabel('电子票码').isEnabled(),image:await page.getByRole('button',{name:'选择二维码图片'}).isEnabled()}
  assert(fallback.manual&&fallback.image)
  const active=await page.evaluate(()=>!!document.querySelector('video')?.srcObject?.getTracks().some(t=>t.readyState==='live'))
  assert.equal(active,false)
  await page.screenshot({path:path.join(out,'实体权限拒绝.png'),fullPage:true,mask:[page.locator('input')]})
  result={permission,fallback,active,passed:true};console.log('PASS real Chromium camera permission denial and fallback controls')
}catch(error){result={passed:false,error:error.message};console.error(error.message);process.exitCode=1}
finally{if(browser)await browser.close();fs.writeFileSync(path.join(out,'camera-permission.json'),JSON.stringify(result,null,2),{flag:'wx'})}
