// Verify the desktop view after the user actually marked a message on WeChat.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import {createRequire} from 'node:module'
const require=createRequire(import.meta.url)
const {resolvePlaywright,launchBrowser}=require('../m55/web/lib/common.cjs')
const handoffPath=path.resolve(process.argv[2]),origin=new URL(process.argv[3]),expected=Number(process.argv[4])
assert.equal(origin.hostname,'127.0.0.1');assert(Number.isSafeInteger(expected)&&expected>=0)
const info=JSON.parse(fs.readFileSync(handoffPath,'utf8')),folder=path.dirname(handoffPath)
const browser=(await launchBrowser(resolvePlaywright().module.chromium)).browser
try{
  const page=await browser.newPage({viewport:{width:1280,height:900}})
  await page.goto(origin.href+'#/login?to=messages');await page.getByLabel('用户名').fill(info.shared);await page.getByLabel('密码').fill(info.password)
  await page.getByRole('button',{name:'登录',exact:true}).click();await page.waitForURL(/#\/messages$/)
  const heading=page.getByRole('heading',{name:new RegExp(`站内消息.*未读 ${expected}$`)})
  await heading.waitFor();const text=await heading.innerText()
  await page.screenshot({path:path.join(folder,'U09电脑同步未读.png'),fullPage:true})
  fs.writeFileSync(path.join(folder,'U09电脑同步未读.json'),JSON.stringify({passed:true,expected,displayed:text},null,2),{flag:'wx'})
  console.log('PASS desktop message unread count synchronized')
}finally{await browser.close()}
