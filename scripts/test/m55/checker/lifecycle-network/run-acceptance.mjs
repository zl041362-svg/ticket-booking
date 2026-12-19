// M5.5 核销台正式验收 · 生命周期与网络失败支线（lifecycle-network）
// 被测对象：2be69eb 独立构建（run-2be69eb\dist-2be69eb），仅连接本机 mock（127.0.0.1:18132）。
// 本脚本只写 lifecycle-network 目录；共享 fixture/harness/dist 只读。
//
// 运行：node run-acceptance.mjs [--only=A,B,...] [--out=results.json]
// 依赖：全局 playwright-core、fixture 媒体、run-2be69eb\harness\mock-server.mjs。
// 模拟相机声明：shim 只验证页面/接口逻辑；device 是 Chromium 假设备；均不代表真实手机亮码，不算 T10。

import fs from 'node:fs'
import path from 'node:path'
import os from 'node:os'
import net from 'node:net'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { startMockServer, MOCK_ACCOUNTS, MOCK_TICKETS } from '../harness/mock-server.mjs'
import {
  launchCameraFixture, fixtureSnapshot, fixtureSetFrame,
  fixtureRevokePermission, fixtureSetVisibility, resolvePlaywrightCoreDir,
} from '../../fixture/camera-fixture.mjs'
import {
  attachCheckerRequestLedger, dropNextConfirmResponse,
} from '../../fixture/request-ledger.mjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const RUN = path.resolve(HERE, '..')
const CORE = path.resolve(HERE, '..', '..', 'fixture')
const PNG = path.join(CORE, 'media', 'png')
const PNG_D = path.join(HERE, 'media', 'valid-d.png') // 共享媒体无票 D 图；本支线用 zxing-wasm 自产的模拟票 D 二维码（虚构票码）
const Y4M_BLANK = path.join(CORE, 'media', 'blank-loop.y4m')
const SHOTS = path.join(HERE, 'screenshots')
const EVIDENCE = path.join(HERE, 'evidence')
const PORT = 18132
const HOST = '127.0.0.1'
const BUILD_INFO = JSON.parse(fs.readFileSync(path.join(RUN, 'build-info.json'), 'utf8').replace(/^\uFEFF/, ''))

const ONLY = (() => {
  const arg = process.argv.find((item) => item.startsWith('--only='))
  return arg ? arg.slice(7).split(',').map((item) => item.trim().toUpperCase()).filter(Boolean) : null
})()
const OUT_ARG = (() => {
  const arg = process.argv.find((item) => item.startsWith('--out='))
  return arg ? arg.slice(6) : null
})()
const OUT_FILE = path.resolve(HERE, OUT_ARG || 'results.json')

fs.mkdirSync(SHOTS, { recursive: true })
fs.mkdirSync(EVIDENCE, { recursive: true })

const BANNER = {
  shim: 'M5.5 模拟相机（受控 shim：canvas.captureStream 合成流，不是真实摄像头）',
  device: 'M5.5 模拟相机（假设备：Chromium fake device + Y4M，不是真实摄像头）',
}

const LEDGER_KINDS = ['preview', 'confirm', 'lookup']
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

// ---------- 基础工具 ----------

function sha256(file) {
  return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex').toUpperCase()
}

function verifyBuild() {
  const checks = []
  for (const [rel, expected] of Object.entries(BUILD_INFO.files || {})) {
    const file = path.join(RUN, rel)
    const exists = fs.existsSync(file)
    const actual = exists ? sha256(file) : null
    checks.push({ file: rel.replace(/\\/g, '/'), exists, expected, actual, match: actual === expected })
  }
  return checks
}

function aliasOf(ticketCode) {
  for (const [alias, code] of Object.entries(MOCK_TICKETS)) if (code === ticketCode) return alias
  return null
}

function aliasesOf(codes) {
  return (codes || []).map((code) => aliasOf(code) || 'UNKNOWN')
}

async function portIsFree(port, host) {
  return await new Promise((resolve) => {
    const socket = net.connect({ port, host })
    const finish = (free) => { try { socket.destroy() } catch { /* ignore */ } resolve(free) }
    socket.setTimeout(700)
    socket.once('connect', () => finish(false))
    socket.once('timeout', () => finish(true))
    socket.once('error', () => finish(true))
  })
}

function clip(value, max = 700) {
  const text = typeof value === 'string' ? value : JSON.stringify(value)
  if (text == null) return String(value)
  return text.length > max ? `${text.slice(0, max)}…` : text
}

// 在每次页面导航时注入固定测试角标；只用于截图，不属于业务代码。
function bannerInitScript(text) {
  function ensure() {
    if (!document.body) return
    let el = document.getElementById('m55-sim-banner')
    if (!el) {
      el = document.createElement('div')
      el.id = 'm55-sim-banner'
      el.style.cssText = 'position:fixed;left:12px;bottom:12px;z-index:2147483647;background:#fff3c4;border:2px solid #d9b64a;padding:6px 10px;font:14px sans-serif;color:#333;pointer-events:none;max-width:72vw;'
      document.body.appendChild(el)
    }
    el.textContent = text
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', ensure, { once: true })
  else ensure()
}

async function ensureBanner(page, mode) {
  const text = BANNER[mode]
  try {
    await page.evaluate((content) => {
      let el = document.getElementById('m55-sim-banner')
      if (!el) {
        el = document.createElement('div')
        el.id = 'm55-sim-banner'
        el.style.cssText = 'position:fixed;left:12px;bottom:12px;z-index:2147483647;background:#fff3c4;border:2px solid #d9b64a;padding:6px 10px;font:14px sans-serif;color:#333;pointer-events:none;max-width:72vw;'
        document.body.appendChild(el)
      }
      el.textContent = content
    }, text)
  } catch { /* 页面正在关闭时忽略 */ }
}

// ---------- 证据摘要 ----------

function summarizeEvents(events) {
  const byType = {}
  let pageStopEvents = 0
  let fixtureStopEvents = 0
  for (const event of events) {
    byType[event.type] = (byType[event.type] || 0) + 1
    if (event.type === 'track:stop' && event.by === 'page') pageStopEvents += 1
    if (event.type === 'track:stop' && event.by === 'fixture') fixtureStopEvents += 1
  }
  return {
    total: events.length,
    byType,
    pageStopEvents,
    fixtureStopEvents,
    getUserMediaCalls: events.filter((e) => e.type === 'getUserMedia:call').map((e) => ({ seq: e.seq, mode: e.mode, constraints: e.constraints })),
    getUserMediaResults: events.filter((e) => e.type === 'getUserMedia:result').map((e) => ({ seq: e.seq, result: e.result, streamId: e.streamId || null, error: e.error?.name || null })),
    streamsCreated: events.filter((e) => e.type === 'stream:created').map((e) => ({ streamId: e.streamId, source: e.source, trackIds: e.trackIds })),
    tracksCreated: events.filter((e) => e.type === 'track:created').map((e) => ({ trackId: e.trackId, kind: e.kind, source: e.source, label: e.label })),
    trackStops: events.filter((e) => e.type === 'track:stop').map((e) => ({ trackId: e.trackId, by: e.by, source: e.source, stopCalls: e.stopCalls, readyState: e.readyState })),
    trackEnded: events.filter((e) => e.type === 'track:ended').map((e) => ({ trackId: e.trackId, readyState: e.readyState })),
    permissionRevokes: events.filter((e) => e.type === 'permission:revoke').length,
    visibilityEvents: events.filter((e) => e.type === 'visibility').map((e) => e.visibilityState),
  }
}

function summarizeSnapshot(snapshot) {
  if (!snapshot) return null
  return {
    simulated: snapshot.simulated,
    visibilityState: snapshot.visibilityState,
    visibilitySimulated: snapshot.visibilitySimulated,
    gumCallCount: snapshot.gumCallCount,
    gumCalls: snapshot.gumCalls.map((call) => ({
      seq: call.seq, mode: call.mode, result: call.result,
      error: call.error?.name || null, errorMessage: call.error?.message || null,
      audio: call.constraints?.audio, video: call.constraints?.video,
    })),
    activeTracks: snapshot.activeTracks,
    liveVideoTracks: snapshot.liveVideoTracks,
    trackStopCalls: snapshot.trackStopCalls,
    pageStopCalls: snapshot.pageStopCalls,
    fixtureStopCalls: snapshot.fixtureStopCalls,
    tracks: snapshot.tracks.map((track) => ({
      id: track.id, kind: track.kind, source: track.source, readyState: track.readyState,
      stopCalls: track.stopCalls, pageStopCalls: track.pageStopCalls,
      fixtureStopCalls: track.fixtureStopCalls, endedEvents: track.endedEvents,
    })),
    streams: snapshot.streams.map((stream) => ({ id: stream.id, source: stream.source, active: stream.active })),
    lastError: snapshot.lastError,
    shim: snapshot.shim,
    token: undefined,
  }
}

function compactState(state) {
  return {
    tickets: state.tickets.map((ticket) => ({
      alias: ticket.alias, status: ticket.status, orderNo: ticket.orderNo,
      requestId: ticket.requestId, redemptionNo: ticket.redemptionNo,
    })),
    orders: state.orders.map((order) => ({ ...order })),
    redemptions: state.redemptions.map((item) => ({
      key: item.key, redemptionNo: item.receipt?.redemptionNo,
      ticketCode: item.receipt?.ticketCode, requestId: item.receipt?.requestId,
      usedCount: item.receipt?.usedCount, ticketCount: item.receipt?.ticketCount,
      replayed: item.receipt?.replayed,
    })),
    activeTokens: state.activeTokens,
  }
}

function mockCountsSummary(counts) {
  return {
    previewCalls: counts.previewCalls,
    confirmCalls: counts.confirmCalls,
    confirmBackend2xx: counts.confirmBackend2xx,
    lookupCalls: counts.lookupCalls,
    lookupBackend2xx: counts.lookupBackend2xx,
    loginCalls: counts.loginCalls,
    logoutCalls: counts.logoutCalls,
    confirmRequestIds: counts.confirmRequestIds,
    lookupRequestIds: counts.lookupRequestIds,
    ticketCodesTouched: aliasesOf(counts.ticketCodesTouched),
  }
}

function ledgerSummarySafe(ledger) {
  if (!ledger) return null
  const summary = ledger.summary()
  return { ...summary, confirmRequestIds: [...summary.confirmRequestIds], lookupRequestIds: [...summary.lookupRequestIds] }
}

// ---------- 用例记录 ----------

function newCase(id, def) {
  return {
    id,
    name: def.name,
    category: def.category,
    cameraMode: def.mode,
    simulatedCamera: true,
    cameraNote: def.mode === 'shim'
      ? '受控 shim（canvas.captureStream 合成流）页面逻辑模拟'
      : 'Chromium 假采集设备 + Y4M（真实 getUserMedia/权限/轨道，不打开物理摄像头）',
    status: 'running',
    pass: true,
    failureReasons: [],
    assertions: [],
    notes: [],
    screenshots: [],
    screenshotChecks: [],
    phaseCounts: {},
    phaseTexts: {},
    media: {},
    startedAt: null,
    endedAt: null,
  }
}

function record(c, name, expected, actual, pass) {
  const item = { name, expected, actual, pass: !!pass }
  c.assertions.push(item)
  if (!pass) {
    c.pass = false
    if (!c.failureReasons.includes(name)) c.failureReasons.push(name)
  }
  return !!pass
}

function eq(c, name, actual, expected) {
  return record(c, name, expected, actual, JSON.stringify(actual) === JSON.stringify(expected))
}

function ok(c, name, condition, expected, actual) {
  return record(c, name, expected, actual, condition)
}

function textHas(c, name, text, needle) {
  return record(c, name, `包含「${needle}」`, clip(text, 900), typeof text === 'string' && text.includes(needle))
}

// ---------- 页面操作 ----------

function noPasswords(value) {
  // 递归移除任何 password 字段，避免口令进入证据文件（mock 口令本来就是虚构值）。
  if (Array.isArray(value)) return value.map(noPasswords)
  if (value && typeof value === 'object') {
    const output = {}
    for (const [key, item] of Object.entries(value)) {
      if (/password/i.test(key)) continue
      output[key] = noPasswords(item)
    }
    return output
  }
  return value
}

function writeEvidence(id, payload) {
  const file = path.join(EVIDENCE, `${id}.json`)
  fs.writeFileSync(file, JSON.stringify(noPasswords(payload), null, 2), 'utf8')
  return file
}

async function bodyText(page) {
  return page.locator('body').innerText()
}

async function shot(env, c, label) {
  const page = env.page
  const mode = env.fixture.meta.mode
  await ensureBanner(page, mode)
  const filename = `${c.id}-${label}-模拟相机-${mode === 'device' ? '假设备' : 'shim'}.png`
  const file = path.join(SHOTS, filename)
  await page.screenshot({ path: file, fullPage: true })
  const bytes = fs.readFileSync(file)
  const pngMagic = bytes.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))
  c.screenshots.push(path.relative(HERE, file).replace(/\\/g, '/'))
  c.screenshotChecks.push({ file: filename, bytes: bytes.length, pngMagic })
  return file
}

async function openFixture(env, config) {
  const mode = config.mode || 'shim'
  const profileId = `life2be-${env.c.id.toLowerCase()}-${env.profileSuffix}`
  const fixture = await launchCameraFixture({
    headless: true,
    viewport: { width: 1360, height: 960 },
    origin: env.origin,
    ...config,
    profileId,
  })
  env.fixture = fixture
  env.page = fixture.page
  await fixture.context.addInitScript(bannerInitScript, BANNER[mode])
  env.c.fixtureMeta = { ...fixture.meta }
  env.c.profileId = profileId
  if (!results.meta.browserVersion) {
    results.meta.browserVersion = fixture.meta.browserVersion
    results.meta.chromePath = fixture.meta.chromePath
  }
  return fixture
}

async function startDesk(env, c, options) {
  const {
    mode, y4m = null, permission = 'prompt', shim = null, account = 'A', frame = null,
  } = options
  await openFixture(env, {
    mode,
    ...(y4m ? { y4m } : {}),
    permission,
    ...(mode === 'shim' ? { shim: shim || { behavior: 'grant', permissionState: 'prompt' } } : {}),
  })
  await env.page.goto(env.origin, { waitUntil: 'domcontentloaded' })
  await ensureBanner(env.page, mode)
  env.ledger = attachCheckerRequestLedger(env.page)
  await loginDesk(env, account)
  if (frame) await fixtureSetFrame(env.page, path.isAbsolute(frame) ? frame : path.join(PNG, frame))
  c.cameraMode = mode
  c.media.bannerText = BANNER[mode]
}

async function submitLogin(env, key) {
  const page = env.page
  const account = MOCK_ACCOUNTS[key]
  await page.getByLabel('核销员账号').fill(account.username)
  await page.getByLabel('口令').fill(account.password)
  await page.getByRole('button', { name: '进入核销台' }).click()
  await page.getByText('当前核销员：').waitFor({ timeout: 10000 })
  await page.getByText(account.username, { exact: true }).first().waitFor({ timeout: 5000 })
}

async function loginDesk(env, key) {
  await env.page.getByRole('button', { name: '核销台', exact: true }).click()
  await env.page.getByLabel('核销员账号').waitFor({ timeout: 8000 })
  await submitLogin(env, key)
}

async function startScan(env) {
  await env.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).click()
}

async function waitLive(env, minGum = 1, timeout = 15000) {
  await env.page.waitForFunction((min) => {
    const snapshot = window.__M55_CAMERA_FIXTURE__?.snapshot()
    return !!snapshot && snapshot.gumCallCount >= min && snapshot.activeTracks >= 1
  }, minGum, { timeout })
}

async function waitGumResolved(env, timeout = 10000) {
  await env.page.waitForFunction(() => {
    const snapshot = window.__M55_CAMERA_FIXTURE__?.snapshot()
    return !!snapshot && snapshot.gumCalls.length > 0 && snapshot.gumCalls.some((call) => call.result === 'resolved')
  }, null, { timeout })
}

async function waitNoPreviewHeading(env) {
  await env.page.getByRole('heading', { name: '票面预览' }).waitFor({ state: 'detached', timeout: 5000 })
}

async function waitReplay(env, timeout = 15000) {
  await env.page.getByRole('heading', { name: '重放结果（首次凭证）' }).waitFor({ timeout })
  await env.page.getByText('按原请求标识查询到已提交的凭证，本次没有重复核销。').waitFor({ timeout: 5000 })
  await env.page.waitForTimeout(500)
}

async function waitSuccess(env, timeout = 15000) {
  await env.page.getByRole('heading', { name: '核销成功', exact: true }).waitFor({ timeout })
  await env.page.locator('.progress').waitFor({ timeout: 3000 })
  await env.page.waitForTimeout(400)
}

async function waitPending(env) {
  await env.page.getByRole('button', { name: '用原标识重试', exact: true }).waitFor({ timeout: 15000 })
  await env.page.getByRole('button', { name: '按原请求标识查询', exact: true }).waitFor({ timeout: 3000 })
  await env.page.getByText('确认核销失败', { exact: false }).first().waitFor({ timeout: 3000 })
  await env.page.waitForTimeout(350)
}

async function previewViaCamera(env, pngFile) {
  await fixtureSetFrame(env.page, path.isAbsolute(pngFile) ? pngFile : path.join(PNG, pngFile))
  await startScan(env)
  await env.page.getByRole('heading', { name: '票面预览' }).waitFor({ timeout: 15000 })
  await env.page.locator('.request-line code').first().waitFor({ timeout: 5000 })
  const requestId = (await env.page.locator('.request-line code').first().innerText()).trim()
  return requestId
}

async function abortNextLookup(page) {
  const pattern = '**/api/v1/checker/redemptions/by-request/**'
  let hits = 0
  const handler = async (route) => {
    hits += 1
    try { await route.abort('failed') } catch { /* route already gone */ }
  }
  await page.route(pattern, handler, { times: 1 })
  return { hits: () => hits, pattern }
}

function lookupLogEntries(entries) {
  return entries.filter((entry) => entry.kind === 'lookup').map((entry) => ({
    seq: entry.seq, account: entry.account, username: entry.username,
    requestId: entry.requestId, status: entry.status, code: entry.code || null,
    replayed: entry.replayed ?? null,
  }))
}

// ---------- 用例定义 ----------

const CASES = {
  A: {
    mode: 'device', category: 'lifecycle', name: '权限拒绝（真实 Chromium 权限层 + 假设备）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'device', y4m: Y4M_BLANK, permission: 'denied' })
      await startScan(env)
      await env.page.getByText('摄像头权限未获准，请检查浏览器授权。', { exact: false }).first().waitFor({ timeout: 12000 })
      const snapshot = await fixtureSnapshot(env.page)
      c.media.snapshotAfterDenied = summarizeSnapshot(snapshot)
      c.phaseTexts.afterDenied = await bodyText(env.page)
      const gum = snapshot.gumCalls[0] || null
      const counts = server.counts()
      const ledger = env.ledger.summary()
      c.phaseCounts.permissionDenied = {
        mock: mockCountsSummary(counts),
        ledger: { previewIssued: ledger.previewIssued, confirmIssued: ledger.confirmIssued, lookupIssued: ledger.lookupIssued },
      }
      ok(c, 'GUM 调用 1 次', snapshot.gumCallCount === 1, 1, snapshot.gumCallCount)
      ok(c, '真实权限层以 NotAllowedError 拒绝 GUM', gum?.result === 'rejected' && gum?.error?.name === 'NotAllowedError', 'rejected / NotAllowedError', gum ? `${gum.result} / ${gum.error?.name}` : null)
      ok(c, '拒绝后无活跃轨、无轨道', snapshot.activeTracks === 0 && snapshot.tracks.length === 0, { activeTracks: 0, tracks: 0 }, { activeTracks: snapshot.activeTracks, tracks: snapshot.tracks.length })
      ok(c, '拒绝后无预览标题', (await env.page.getByRole('heading', { name: '票面预览' }).count()) === 0, 0, await env.page.getByRole('heading', { name: '票面预览' }).count())
      ok(c, '拒绝后提示可见（含改用手输/图片提示）', c.phaseTexts.afterDenied.includes('可改用手输或图片识别'), '包含「可改用手输或图片识别」', clip(c.phaseTexts.afterDenied, 900))
      eq(c, '拒绝阶段 mock preview/confirm/lookup 均为 0', { preview: counts.previewCalls, confirm: counts.confirmCalls, lookup: counts.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '拒绝阶段 ledger preview/confirm/lookup 均为 0', { preview: ledger.previewIssued, confirm: ledger.confirmIssued, lookup: ledger.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })
      const manualEnabled = await env.page.getByRole('button', { name: '预览票码', exact: true }).isEnabled()
      const inputEnabled = await env.page.locator('#ticket-code').isEnabled()
      const fileEnabled = await env.page.getByRole('button', { name: '选择二维码图片', exact: true }).isEnabled()
      ok(c, '手输入口未被禁用', inputEnabled && manualEnabled, '输入框与“预览票码”均 enabled', { inputEnabled, manualEnabled })
      ok(c, '导图入口未被禁用', fileEnabled, '“选择二维码图片” enabled', fileEnabled)
      await shot(env, c, 'A1-权限拒绝提示')

      // 备用入口 1：手输合法票 C
      await env.page.locator('#ticket-code').fill(MOCK_TICKETS.C)
      await env.page.getByRole('button', { name: '预览票码', exact: true }).click()
      await env.page.getByRole('heading', { name: '票面预览' }).waitFor({ timeout: 10000 })
      const textC = await bodyText(env.page)
      c.phaseTexts.manualPreviewC = textC
      ok(c, '手输备用路径：票 C 预览成功', textC.includes('第 1 / 2 张') && textC.includes(MOCK_TICKETS.C) && textC.includes('票面预览'), '显示票 C 的票面预览（第 1 / 2 张）', clip(textC, 900))
      await env.page.getByRole('button', { name: '取消', exact: true }).click()
      await waitNoPreviewHeading(env)

      // 备用入口 2：导图合法单码图 A，自动预览
      await env.page.locator('input[type=file]').setInputFiles(path.join(PNG, 'valid-a.png'))
      await env.page.getByRole('heading', { name: '票面预览' }).waitFor({ timeout: 15000 })
      const textA = await bodyText(env.page)
      c.phaseTexts.imagePreviewA = textA
      ok(c, '导图备用路径：合法单码图自动预览成功', textA.includes('已识别 1 个票码，已自动进入预览。') && textA.includes(MOCK_TICKETS.A), '提示已识别并显示票 A 的票面预览', clip(textA, 900))
      await shot(env, c, 'A2-导图备用预览')
      const m2 = server.counts()
      const l2 = env.ledger.summary()
      eq(c, '备用路径只产生预检，不产生确认/回查', { preview: m2.previewCalls, confirm: m2.confirmCalls, lookup: m2.lookupCalls }, { preview: 2, confirm: 0, lookup: 0 })
      eq(c, '备用路径 ledger 仅 2 次预检', { preview: l2.previewIssued, confirm: l2.confirmIssued, lookup: l2.lookupIssued }, { preview: 2, confirm: 0, lookup: 0 })
      c.media.snapshotFinal = summarizeSnapshot(await fixtureSnapshot(env.page))
    },
  },

  B: {
    mode: 'shim', category: 'lifecycle', name: '无设备（shim notFound）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', shim: { behavior: 'notFound', permissionState: 'prompt' } })
      await startScan(env)
      await env.page.getByText('未发现可用摄像头。', { exact: false }).first().waitFor({ timeout: 10000 })
      const snapshot = await fixtureSnapshot(env.page)
      c.media.snapshotAfterError = summarizeSnapshot(snapshot)
      c.phaseTexts.afterError = await bodyText(env.page)
      const gum = snapshot.gumCalls[0] || null
      ok(c, 'GUM 调用 1 次', snapshot.gumCallCount === 1, 1, snapshot.gumCallCount)
      ok(c, 'GUM 以 NotFoundError 拒绝（shim）', gum?.result === 'rejected' && gum?.error?.name === 'NotFoundError', 'rejected / NotFoundError', gum ? `${gum.result} / ${gum.error?.name}` : null)
      ok(c, '无活跃轨、无轨道', snapshot.activeTracks === 0 && snapshot.tracks.length === 0, { activeTracks: 0, tracks: 0 }, { activeTracks: snapshot.activeTracks, tracks: snapshot.tracks.length })
      ok(c, '无预览', (await env.page.getByRole('heading', { name: '票面预览' }).count()) === 0, 0, await env.page.getByRole('heading', { name: '票面预览' }).count())
      textHas(c, '无设备提示正确', c.phaseTexts.afterError, '未发现可用摄像头。')
      const retry = env.page.getByRole('button', { name: '开启摄像头扫码', exact: true })
      ok(c, '“开启摄像头扫码”仍可重试且未被禁用', (await retry.count()) === 1 && await retry.isEnabled(), '存在且 enabled', { count: await retry.count(), enabled: await retry.count() ? await retry.isEnabled() : null })
      const manualEnabled = await env.page.getByRole('button', { name: '预览票码', exact: true }).isEnabled()
      const fileEnabled = await env.page.getByRole('button', { name: '选择二维码图片', exact: true }).isEnabled()
      ok(c, '手输/导图入口可用', manualEnabled && fileEnabled, { manualEnabled: true, fileEnabled: true }, { manualEnabled, fileEnabled })
      await env.page.waitForTimeout(1700)
      const afterWait = await fixtureSnapshot(env.page)
      ok(c, '1.7 秒内不自动循环 GUM', afterWait.gumCallCount === 1, 1, afterWait.gumCallCount)
      const m = server.counts()
      const l = env.ledger.summary()
      eq(c, '无设备时不产生预检/确认/回查', { preview: m.previewCalls, confirm: m.confirmCalls, lookup: m.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '无设备时 ledger 无 checker 请求', { preview: l.previewIssued, confirm: l.confirmIssued, lookup: l.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })
      await shot(env, c, 'B1-无设备提示')

      await env.page.locator('#ticket-code').fill(MOCK_TICKETS.C)
      await env.page.getByRole('button', { name: '预览票码', exact: true }).click()
      await env.page.getByRole('heading', { name: '票面预览' }).waitFor({ timeout: 10000 })
      const textC = await bodyText(env.page)
      c.phaseTexts.manualPreviewC = textC
      ok(c, '无设备后手输备用入口仍可用：票 C 预览成功', textC.includes('第 1 / 2 张') && textC.includes(MOCK_TICKETS.C), '显示票 C 的票面预览', clip(textC, 900))
      await shot(env, c, 'B2-手输备用预览')
      c.media.snapshotFinal = summarizeSnapshot(await fixtureSnapshot(env.page))
    },
  },

  C: {
    mode: 'shim', category: 'lifecycle', name: '摄像头被占用（shim notReadable）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', shim: { behavior: 'notReadable', permissionState: 'prompt' } })
      await startScan(env)
      await env.page.getByText('摄像头被占用或暂不可用。', { exact: false }).first().waitFor({ timeout: 10000 })
      const snapshot = await fixtureSnapshot(env.page)
      c.media.snapshotAfterError = summarizeSnapshot(snapshot)
      c.phaseTexts.afterError = await bodyText(env.page)
      const gum = snapshot.gumCalls[0] || null
      ok(c, 'GUM 调用 1 次', snapshot.gumCallCount === 1, 1, snapshot.gumCallCount)
      ok(c, 'GUM 以 NotReadableError 拒绝（shim）', gum?.result === 'rejected' && gum?.error?.name === 'NotReadableError', 'rejected / NotReadableError', gum ? `${gum.result} / ${gum.error?.name}` : null)
      ok(c, '无活跃轨、无轨道', snapshot.activeTracks === 0 && snapshot.tracks.length === 0, { activeTracks: 0, tracks: 0 }, { activeTracks: snapshot.activeTracks, tracks: snapshot.tracks.length })
      ok(c, '无预览', (await env.page.getByRole('heading', { name: '票面预览' }).count()) === 0, 0, await env.page.getByRole('heading', { name: '票面预览' }).count())
      textHas(c, '占用提示正确', c.phaseTexts.afterError, '摄像头被占用或暂不可用。')
      const retry = env.page.getByRole('button', { name: '开启摄像头扫码', exact: true })
      ok(c, '“开启摄像头扫码”可重试', (await retry.count()) === 1 && await retry.isEnabled(), '存在且 enabled', { count: await retry.count(), enabled: await retry.count() ? await retry.isEnabled() : null })
      const manualEnabled = await env.page.getByRole('button', { name: '预览票码', exact: true }).isEnabled()
      const fileEnabled = await env.page.getByRole('button', { name: '选择二维码图片', exact: true }).isEnabled()
      ok(c, '手输/导图入口可用', manualEnabled && fileEnabled, { manualEnabled: true, fileEnabled: true }, { manualEnabled, fileEnabled })
      await env.page.waitForTimeout(1700)
      const afterWait = await fixtureSnapshot(env.page)
      ok(c, '1.7 秒内不自动重试 GUM', afterWait.gumCallCount === 1, 1, afterWait.gumCallCount)
      const m = server.counts()
      const l = env.ledger.summary()
      eq(c, '占用时不产生预检/确认/回查', { preview: m.previewCalls, confirm: m.confirmCalls, lookup: m.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '占用时 ledger 无 checker 请求', { preview: l.previewIssued, confirm: l.confirmIssued, lookup: l.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })
      await shot(env, c, 'C1-占用提示')

      await env.page.locator('input[type=file]').setInputFiles(path.join(PNG, 'valid-b.png'))
      await env.page.getByRole('heading', { name: '票面预览' }).waitFor({ timeout: 15000 })
      const textB = await bodyText(env.page)
      c.phaseTexts.imagePreviewB = textB
      ok(c, '占用后导图备用入口仍可用：票 B 自动预览成功', textB.includes('已识别 1 个票码，已自动进入预览。') && textB.includes(MOCK_TICKETS.B), '提示已识别并显示票 B 的票面预览', clip(textB, 900))
      await shot(env, c, 'C2-导图备用预览')
      c.media.snapshotFinal = summarizeSnapshot(await fixtureSnapshot(env.page))
    },
  },

  D: {
    mode: 'shim', category: 'lifecycle', name: '迟到授权后已停止（shim lateGrant，约 1000ms）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', shim: { behavior: 'lateGrant', delayMs: 1000, permissionState: 'prompt' } })
      await startScan(env)
      await env.page.getByRole('button', { name: '停止扫码', exact: true }).waitFor({ timeout: 3000 })
      await env.page.getByRole('button', { name: '停止扫码', exact: true }).click()
      await waitGumResolved(env, 8000)
      await env.page.waitForTimeout(450)
      const snapshot = await fixtureSnapshot(env.page)
      c.media.snapshotAfterResolve = summarizeSnapshot(snapshot)
      c.phaseTexts.afterResolve = await bodyText(env.page)
      const track = snapshot.tracks[0] || null
      ok(c, 'GUM 调用 1 次且已迟到 resolve', snapshot.gumCallCount === 1 && snapshot.gumCalls[0]?.result === 'resolved', '1 次 / resolved', { gumCallCount: snapshot.gumCallCount, result: snapshot.gumCalls[0]?.result })
      ok(c, '迟到流立即释放：activeTracks=0', snapshot.activeTracks === 0, 0, snapshot.activeTracks)
      ok(c, '迟到流轨道 readyState=ended', snapshot.tracks.length === 1 && track?.readyState === 'ended', '1 条 ended 轨道', snapshot.tracks.map((item) => item.readyState))
      ok(c, '页面发起 track.stop', track && track.pageStopCalls >= 1 && snapshot.pageStopCalls >= 1, 'pageStopCalls ≥ 1', { trackPageStopCalls: track?.pageStopCalls, pageStopCalls: snapshot.pageStopCalls })
      eq(c, 'GUM 约束 audio:false', snapshot.gumCalls[0]?.constraints?.audio, false)
      ok(c, '无预览', (await env.page.getByRole('heading', { name: '票面预览' }).count()) === 0, 0, await env.page.getByRole('heading', { name: '票面预览' }).count())
      ok(c, '页面保持停止：显示“开启摄像头扫码”且无错误提示残留', (await env.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).count()) === 1 && !c.phaseTexts.afterResolve.includes('正在等待摄像头授权'), '停止态', clip(c.phaseTexts.afterResolve, 500))
      const m = server.counts()
      const l = env.ledger.summary()
      eq(c, '迟到授权停止后无预检/确认/回查', { preview: m.previewCalls, confirm: m.confirmCalls, lookup: m.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '迟到授权停止后 ledger 无 checker 请求', { preview: l.previewIssued, confirm: l.confirmIssued, lookup: l.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })
      await env.page.waitForTimeout(900)
      const later = await fixtureSnapshot(env.page)
      ok(c, '停止后 1 秒内不自动重启', later.gumCallCount === 1 && later.activeTracks === 0, { gumCallCount: 1, activeTracks: 0 }, { gumCallCount: later.gumCallCount, activeTracks: later.activeTracks })
      await shot(env, c, 'D1-迟到授权后已停止')
      c.media.snapshotFinal = summarizeSnapshot(later)
    },
  },

  E: {
    mode: 'shim', category: 'lifecycle', name: '迟到授权时页面隐藏（受控 visibility 模拟 + shim lateGrant）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', shim: { behavior: 'lateGrant', delayMs: 1000, permissionState: 'prompt' } })
      await startScan(env)
      await env.page.getByRole('button', { name: '停止扫码', exact: true }).waitFor({ timeout: 3000 })
      await fixtureSetVisibility(env.page, 'hidden') // 受控模拟切页，非真实标签页切换
      await waitGumResolved(env, 8000)
      await env.page.getByText('页面已离开前台，扫码已停止。', { exact: false }).first().waitFor({ timeout: 5000 })
      await env.page.waitForTimeout(450)
      const snapshot = await fixtureSnapshot(env.page)
      c.media.snapshotAfterResolve = summarizeSnapshot(snapshot)
      c.phaseTexts.afterResolve = await bodyText(env.page)
      const track = snapshot.tracks[0] || null
      ok(c, 'visibility 为受控模拟（visibilitySimulated=true）', snapshot.visibilitySimulated === true && snapshot.visibilityState === 'hidden', true, { visibilitySimulated: snapshot.visibilitySimulated, visibilityState: snapshot.visibilityState })
      ok(c, 'GUM 1 次且迟到 resolve', snapshot.gumCallCount === 1 && snapshot.gumCalls[0]?.result === 'resolved', '1 次 / resolved', { gumCallCount: snapshot.gumCallCount, result: snapshot.gumCalls[0]?.result })
      ok(c, '隐藏时迟到流已释放：activeTracks=0', snapshot.activeTracks === 0, 0, snapshot.activeTracks)
      ok(c, '迟到流轨道 ended', snapshot.tracks.length === 1 && track?.readyState === 'ended', '1 条 ended 轨道', snapshot.tracks.map((item) => item.readyState))
      ok(c, '页面发起 track.stop', track && track.pageStopCalls >= 1, 'pageStopCalls ≥ 1', { pageStopCalls: track?.pageStopCalls })
      eq(c, 'GUM 约束 audio:false', snapshot.gumCalls[0]?.constraints?.audio, false)
      ok(c, '无预览', (await env.page.getByRole('heading', { name: '票面预览' }).count()) === 0, 0, await env.page.getByRole('heading', { name: '票面预览' }).count())
      textHas(c, '切页停止提示正确（受控模拟）', c.phaseTexts.afterResolve, '页面已离开前台，扫码已停止。')
      const m = server.counts()
      const l = env.ledger.summary()
      eq(c, '隐藏期间无预检/确认/回查', { preview: m.previewCalls, confirm: m.confirmCalls, lookup: m.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '隐藏期间 ledger 无 checker 请求', { preview: l.previewIssued, confirm: l.confirmIssued, lookup: l.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })
      await shot(env, c, 'E1-迟到授权时页面隐藏')
      await fixtureSetVisibility(env.page, 'visible')
      await env.page.waitForTimeout(900)
      const visible = await fixtureSnapshot(env.page)
      ok(c, '恢复可见后不自动重启', visible.gumCallCount === 1 && visible.activeTracks === 0 && visible.streams.length === 1, { gumCallCount: 1, activeTracks: 0, streams: 1 }, { gumCallCount: visible.gumCallCount, activeTracks: visible.activeTracks, streams: visible.streams.length })
      await shot(env, c, 'E2-恢复可见未自动重启')
      c.media.snapshotFinal = summarizeSnapshot(visible)
    },
  },

  F: {
    mode: 'shim', category: 'lifecycle', name: '扫描中切页（受控 visibility 模拟，shim grant）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', frame: 'blank.png', shim: { behavior: 'grant', permissionState: 'prompt' } })
      await startScan(env)
      await waitLive(env)
      await env.page.getByRole('button', { name: '停止扫码', exact: true }).waitFor({ timeout: 5000 })
      const live = await fixtureSnapshot(env.page)
      c.media.snapshotScanning = summarizeSnapshot(live)
      ok(c, '扫描中：活跃轨 1、GUM 1', live.activeTracks === 1 && live.gumCallCount === 1, { activeTracks: 1, gumCallCount: 1 }, { activeTracks: live.activeTracks, gumCallCount: live.gumCallCount })
      await shot(env, c, 'F1-扫描中')
      await fixtureSetVisibility(env.page, 'hidden') // 受控模拟切页
      await env.page.getByText('页面已离开前台，扫码已停止。', { exact: false }).first().waitFor({ timeout: 5000 })
      await env.page.waitForFunction(() => window.__M55_CAMERA_FIXTURE__?.snapshot()?.activeTracks === 0, null, { timeout: 5000 })
      await env.page.waitForTimeout(300)
      const hidden = await fixtureSnapshot(env.page)
      c.media.snapshotHidden = summarizeSnapshot(hidden)
      c.phaseTexts.hidden = await bodyText(env.page)
      ok(c, 'visibility 为受控模拟', hidden.visibilitySimulated === true && hidden.visibilityState === 'hidden', true, { visibilitySimulated: hidden.visibilitySimulated, visibilityState: hidden.visibilityState })
      ok(c, '切页后停止扫码：活跃轨 0', hidden.activeTracks === 0, 0, hidden.activeTracks)
      ok(c, '切页后轨道 ended', hidden.tracks.length === 1 && hidden.tracks[0]?.readyState === 'ended', '1 条 ended 轨道', hidden.tracks.map((item) => item.readyState))
      ok(c, '页面 stop 次数 ≥ 1', hidden.pageStopCalls >= 1, '≥1', hidden.pageStopCalls)
      textHas(c, '切页停止提示正确（受控模拟）', c.phaseTexts.hidden, '页面已离开前台，扫码已停止。')
      await shot(env, c, 'F2-切页停止')

      // 隐藏期间切到合法单票 A，等 2 秒以上：不得预检/确认
      await fixtureSetFrame(env.page, path.join(PNG, 'valid-a.png'))
      await env.page.waitForTimeout(2300)
      const mHidden = server.counts()
      const lHidden = env.ledger.summary()
      eq(c, '隐藏期间切到票 A 等 2.3 秒：无预检/确认/回查', { preview: mHidden.previewCalls, confirm: mHidden.confirmCalls, lookup: mHidden.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '隐藏期间 ledger 无 checker 请求', { preview: lHidden.previewIssued, confirm: lHidden.confirmIssued, lookup: lHidden.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })
      ok(c, '隐藏期间无预览标题', (await env.page.getByRole('heading', { name: '票面预览' }).count()) === 0, 0, await env.page.getByRole('heading', { name: '票面预览' }).count())

      await fixtureSetVisibility(env.page, 'visible')
      await env.page.waitForTimeout(900)
      const visible = await fixtureSnapshot(env.page)
      c.media.snapshotVisible = summarizeSnapshot(visible)
      ok(c, '恢复可见后不自动新开流', visible.gumCallCount === 1 && visible.activeTracks === 0 && visible.streams.length === 1, { gumCallCount: 1, activeTracks: 0, streams: 1 }, { gumCallCount: visible.gumCallCount, activeTracks: visible.activeTracks, streams: visible.streams.length })
      ok(c, '恢复可见后有“开启摄像头扫码”按钮且 enabled', (await env.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).count()) === 1 && await env.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).isEnabled(), '存在且 enabled', null)
      await shot(env, c, 'F3-恢复可见未自动重启')

      await startScan(env)
      await env.page.getByRole('heading', { name: '票面预览' }).waitFor({ timeout: 15000 })
      await env.page.waitForTimeout(300)
      const reopened = await fixtureSnapshot(env.page)
      c.media.snapshotReopened = summarizeSnapshot(reopened)
      const text = await bodyText(env.page)
      c.phaseTexts.reopened = text
      ok(c, '点击开启后才产生新 GUM 和新轨道', reopened.gumCallCount === 2 && reopened.tracks.length === 2, { gumCallCount: 2, tracks: 2 }, { gumCallCount: reopened.gumCallCount, tracks: reopened.tracks.length })
      ok(c, '重新开启后识别票 A 并进入预览', text.includes(MOCK_TICKETS.A) && text.includes('第 1 / 2 张'), '票 A 预览（第 1 / 2 张）', clip(text, 900))
      const m2 = server.counts()
      eq(c, '重开后只产生 1 次预检、0 次确认', { preview: m2.previewCalls, confirm: m2.confirmCalls }, { preview: 1, confirm: 0 })
      await shot(env, c, 'F4-手动重开识别A')
    },
  },

  G: {
    mode: 'shim', category: 'lifecycle', name: '扫描中权限撤回（shim revoke，页面派发 ended）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', frame: 'blank.png', shim: { behavior: 'grant', permissionState: 'prompt' } })
      await startScan(env)
      await waitLive(env)
      await env.page.getByRole('button', { name: '停止扫码', exact: true }).waitFor({ timeout: 5000 })
      await fixtureRevokePermission(env.page)
      await env.page.getByText('摄像头已断开或权限已撤回。', { exact: false }).first().waitFor({ timeout: 5000 })
      await env.page.waitForFunction(() => window.__M55_CAMERA_FIXTURE__?.snapshot()?.activeTracks === 0, null, { timeout: 5000 })
      await env.page.waitForTimeout(350)
      const revoked = await fixtureSnapshot(env.page)
      c.media.snapshotRevoked = summarizeSnapshot(revoked)
      c.phaseTexts.revoked = await bodyText(env.page)
      ok(c, '撤回后活跃轨 0', revoked.activeTracks === 0, 0, revoked.activeTracks)
      ok(c, '撤回后轨道 ended', revoked.tracks.length === 1 && revoked.tracks[0]?.readyState === 'ended', '1 条 ended 轨道', revoked.tracks.map((item) => item.readyState))
      ok(c, '夹具 stop 记录存在', revoked.fixtureStopCalls >= 1, 'fixtureStopCalls ≥ 1', revoked.fixtureStopCalls)
      ok(c, '页面 stop 记录存在', revoked.pageStopCalls >= 1, 'pageStopCalls ≥ 1', revoked.pageStopCalls)
      ok(c, 'shim 权限被置为 denied', revoked.shim?.permissionState === 'denied' && revoked.shim?.denied === true, 'denied / denied=true', { permissionState: revoked.shim?.permissionState, denied: revoked.shim?.denied })
      textHas(c, '权限撤回提示正确', c.phaseTexts.revoked, '摄像头已断开或权限已撤回。')
      await shot(env, c, 'G1-权限撤回提示')

      await fixtureSetFrame(env.page, path.join(PNG, 'valid-a.png'))
      await env.page.waitForTimeout(2300)
      const m1 = server.counts()
      const l1 = env.ledger.summary()
      eq(c, '撤回后喂合法票 A 等 2.3 秒：无预检/确认/回查', { preview: m1.previewCalls, confirm: m1.confirmCalls, lookup: m1.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '撤回后 ledger 无 checker 请求', { preview: l1.previewIssued, confirm: l1.confirmIssued, lookup: l1.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })

      await startScan(env)
      await env.page.getByText('摄像头权限未获准，请检查浏览器授权。', { exact: false }).first().waitFor({ timeout: 8000 })
      await env.page.waitForTimeout(350)
      const denied = await fixtureSnapshot(env.page)
      c.media.snapshotReopenDenied = summarizeSnapshot(denied)
      c.phaseTexts.reopenDenied = await bodyText(env.page)
      ok(c, '重开触发第 2 次 GUM 并被拒绝', denied.gumCallCount === 2 && denied.gumCalls[1]?.result === 'rejected' && denied.gumCalls[1]?.error?.name === 'NotAllowedError', { gumCallCount: 2, secondResult: 'rejected/NotAllowedError' }, { gumCallCount: denied.gumCallCount, secondResult: `${denied.gumCalls[1]?.result}/${denied.gumCalls[1]?.error?.name}` })
      ok(c, '重开被拒后无活跃轨、无新轨道', denied.activeTracks === 0 && denied.tracks.length === 1, { activeTracks: 0, tracks: 1 }, { activeTracks: denied.activeTracks, tracks: denied.tracks.length })
      textHas(c, '重开被拒提示正确', c.phaseTexts.reopenDenied, '摄像头权限未获准，请检查浏览器授权。')
      const m2 = server.counts()
      eq(c, '重开被拒后 mock 仍无预检/确认/回查', { preview: m2.previewCalls, confirm: m2.confirmCalls, lookup: m2.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      await shot(env, c, 'G2-重开被拒')
    },
  },

  H: {
    mode: 'shim', category: 'lifecycle', name: '扫描中退出登录（shim grant）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', frame: 'blank.png', shim: { behavior: 'grant', permissionState: 'prompt' } })
      await startScan(env)
      await waitLive(env)
      await env.page.getByRole('button', { name: '停止扫码', exact: true }).waitFor({ timeout: 5000 })
      const live = await fixtureSnapshot(env.page)
      c.media.snapshotScanning = summarizeSnapshot(live)
      ok(c, '退出前：活跃轨 1、GUM 1', live.activeTracks === 1 && live.gumCallCount === 1, { activeTracks: 1, gumCallCount: 1 }, { activeTracks: live.activeTracks, gumCallCount: live.gumCallCount })
      await shot(env, c, 'H1-扫码中')
      await env.page.getByRole('button', { name: '退出登录', exact: true }).click()
      await env.page.getByRole('heading', { name: '核销员登录' }).waitFor({ timeout: 10000 })
      await env.page.waitForTimeout(350)
      const loggedOut = await fixtureSnapshot(env.page)
      c.media.snapshotLoggedOut = summarizeSnapshot(loggedOut)
      c.phaseTexts.loggedOut = await bodyText(env.page)
      ok(c, '退出登录后活跃轨 0', loggedOut.activeTracks === 0, 0, loggedOut.activeTracks)
      ok(c, '退出登录后轨道 ended', loggedOut.tracks.length === 1 && loggedOut.tracks[0]?.readyState === 'ended', '1 条 ended 轨道', loggedOut.tracks.map((item) => item.readyState))
      ok(c, '退出登录时页面发起 track.stop', loggedOut.pageStopCalls >= 1, 'pageStopCalls ≥ 1', loggedOut.pageStopCalls)
      ok(c, '已退回登录表单', c.phaseTexts.loggedOut.includes('核销员登录') && (await env.page.getByRole('button', { name: '进入核销台', exact: true }).count()) === 1, '显示核销员登录表单', clip(c.phaseTexts.loggedOut, 600))
      await env.page.waitForTimeout(800)
      const m1 = server.counts()
      const l1 = env.ledger.summary()
      eq(c, '退出后 mock 无预检/确认/回查', { preview: m1.previewCalls, confirm: m1.confirmCalls, lookup: m1.lookupCalls }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '退出后 ledger 无 checker 请求', { preview: l1.previewIssued, confirm: l1.confirmIssued, lookup: l1.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })
      eq(c, '退出调用 logout 1 次', m1.logoutCalls, 1)
      await shot(env, c, 'H2-退出后登录表单')

      await submitLogin(env, 'A')
      await env.page.waitForTimeout(900)
      const relogin = await fixtureSnapshot(env.page)
      c.media.snapshotRelogin = summarizeSnapshot(relogin)
      c.phaseTexts.relogin = await bodyText(env.page)
      ok(c, '同账号重登后 GUM 不自动增加（仍 1）', relogin.gumCallCount === 1, 1, relogin.gumCallCount)
      ok(c, '同账号重登后无活跃轨、无新流', relogin.activeTracks === 0 && relogin.streams.length === 1, { activeTracks: 0, streams: 1 }, { activeTracks: relogin.activeTracks, streams: relogin.streams.length })
      await shot(env, c, 'H3-重登未自动开流')

      await startScan(env)
      await waitLive(env, 2)
      await env.page.waitForTimeout(300)
      const restarted = await fixtureSnapshot(env.page)
      c.media.snapshotRestarted = summarizeSnapshot(restarted)
      ok(c, '点击开启后才新开流：GUM 2、轨道 2、活跃 1', restarted.gumCallCount === 2 && restarted.tracks.length === 2 && restarted.activeTracks === 1, { gumCallCount: 2, tracks: 2, activeTracks: 1 }, { gumCallCount: restarted.gumCallCount, tracks: restarted.tracks.length, activeTracks: restarted.activeTracks })
      await shot(env, c, 'H4-手动重开')
    },
  },

  I: {
    mode: 'device', category: 'lifecycle', name: '关闭页面（真实浏览器生命周期，device 假设备 blank-loop）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'device', y4m: Y4M_BLANK, permission: 'granted', frame: 'blank.png' })
      await startScan(env)
      await waitLive(env)
      await env.page.getByRole('button', { name: '停止扫码', exact: true }).waitFor({ timeout: 5000 })
      await env.page.waitForTimeout(600) // 等 video.play() 完成、扫码循环进入稳定态再取证
      const live = await fixtureSnapshot(env.page)
      c.media.snapshotLive = summarizeSnapshot(live)
      ok(c, '关闭前：device 假设备活跃轨 1', live.activeTracks === 1 && live.tracks[0]?.source === 'device' && live.tracks[0]?.readyState === 'live', { activeTracks: 1, source: 'device', readyState: 'live' }, { activeTracks: live.activeTracks, source: live.tracks[0]?.source, readyState: live.tracks[0]?.readyState })
      await shot(env, c, 'I1-关闭前直播')
      const eventMark = env.fixture.events.length
      const mockMark = server.currentSequence()
      const ledgerMark = env.ledger.mark()
      const closed = new Promise((resolve) => env.page.once('close', resolve))
      try {
        await env.page.close({ runBeforeUnload: true })
      } catch (error) {
        c.notes.push(`page.close 返回错误：${error.message}`)
      }
      await Promise.race([closed, sleep(4000)])
      ok(c, 'page.close 后页面 isClosed=true', env.page.isClosed(), true, env.page.isClosed())
      await sleep(2300)
      const events = env.fixture.events.slice(eventMark)
      c.media.eventsAfterClose = summarizeEvents(events)
      const pageStops = events.filter((event) => event.type === 'track:stop' && event.by === 'page')
      ok(c, '关闭时 fixture.events 有页面发起的 track:stop', pageStops.length >= 1, '≥1', pageStops.map((event) => ({ by: event.by, readyState: event.readyState, source: event.source })))
      ok(c, 'track:stop 时 readyState=ended', pageStops.some((event) => event.readyState === 'ended'), 'ended', pageStops.map((event) => event.readyState))
      const eventEnded = events.filter((event) => event.type === 'track:ended')
      c.notes.push(`关闭后 track:ended 事件数：${eventEnded.length}（track.stop() 按规范不派发 ended）`)
      const mockAfter = server.logSince(mockMark).filter((entry) => LEDGER_KINDS.includes(entry.kind))
      eq(c, '关闭后 2.3 秒 mock 无新增 preview/confirm/lookup', mockAfter.map((entry) => entry.kind), [])
      const ledgerAfter = env.ledger.since(ledgerMark)
      eq(c, '关闭后 ledger 无新增 checker 请求', ledgerAfter.map((entry) => entry.kind), [])
      let evaluateError = null
      try { await env.page.evaluate(() => 1) } catch (error) { evaluateError = String(error.message || error) }
      ok(c, '关闭后页面对象不可再操作（evaluate 抛错）', evaluateError !== null, '抛错', clip(evaluateError || '', 300))
      let snapshotError = null
      try { await fixtureSnapshot(env.page) } catch (error) { snapshotError = String(error.message || error) }
      ok(c, '关闭后页内快照不可读（用 fixture.events + mock 证据）', snapshotError !== null, '抛错', clip(snapshotError || '', 300))
      c.media.closeSnapshotError = snapshotError
    },
  },

  J: {
    mode: 'shim', category: 'lifecycle', name: '迟到授权时关闭页面（shim lateGrant，关闭后新页面重登）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', shim: { behavior: 'lateGrant', delayMs: 1000, permissionState: 'prompt' } })
      await shot(env, c, 'J1-迟到授权等待中')
      const eventMark = env.fixture.events.length
      const mockMark = server.currentSequence()
      const ledgerMark = env.ledger.mark()
      await startScan(env)
      const closed = new Promise((resolve) => env.page.once('close', resolve))
      try {
        await env.page.close({ runBeforeUnload: true })
      } catch (error) {
        c.notes.push(`page.close 返回错误：${error.message}`)
      }
      await Promise.race([closed, sleep(4000)])
      ok(c, 'page.close 后页面 isClosed=true', env.page.isClosed(), true, env.page.isClosed())
      await sleep(2300) // 超过 lateGrant 1000ms
      const events = env.fixture.events.slice(eventMark)
      c.media.eventsAfterClose = summarizeEvents(events)
      const created = events.filter((event) => event.type === 'stream:created' || event.type === 'track:created')
      eq(c, '关闭后未创建 stream/track（无迟到流）', created.map((event) => event.type), [])
      ok(c, '关闭前已发出 getUserMedia 调用', events.some((event) => event.type === 'getUserMedia:call'), true, events.filter((event) => event.type === 'getUserMedia:call').length)
      const residual = events.filter((event) => event.type === 'track:stop' || event.type === 'track:ended')
      eq(c, '无轨道残留事件（未生成轨道）', residual.map((event) => event.type), [])
      const mockAfter = server.logSince(mockMark).filter((entry) => LEDGER_KINDS.includes(entry.kind))
      eq(c, '关闭后 2.3 秒 mock 无 preview/confirm/lookup', mockAfter.map((entry) => entry.kind), [])
      eq(c, '关闭后 ledger 无 checker 请求', env.ledger.since(ledgerMark).map((entry) => entry.kind), [])
      let snapshotError = null
      try { await fixtureSnapshot(env.page) } catch (error) { snapshotError = String(error.message || error) }
      ok(c, '关闭后页内快照不可读（用 side events + mock 证据）', snapshotError !== null, '抛错', clip(snapshotError || '', 300))
      c.notes.push('关闭后无法读取页内 fixtureSnapshot，使用 fixture.events 与 mock/ledger 证据。')

      // 新页面：同一浏览器上下文，重新登录，不应自动开摄像头
      const newPageMark = env.fixture.events.length
      const newPage = await env.fixture.context.newPage()
      env.page = newPage
      await newPage.goto(env.origin, { waitUntil: 'domcontentloaded' })
      await ensureBanner(newPage, 'shim')
      const newLedger = attachCheckerRequestLedger(newPage)
      await loginDesk(env, 'A')
      await newPage.waitForTimeout(900)
      const newSnapshot = await fixtureSnapshot(newPage)
      c.media.snapshotNewPage = summarizeSnapshot(newSnapshot)
      c.media.newPageLedger = newLedger.summary()
      ok(c, '新页面重登后不自动开摄像头（GUM=0）', newSnapshot.gumCallCount === 0, 0, newSnapshot.gumCallCount)
      ok(c, '新页面无活跃轨、无轨道', newSnapshot.activeTracks === 0 && newSnapshot.tracks.length === 0, { activeTracks: 0, tracks: 0 }, { activeTracks: newSnapshot.activeTracks, tracks: newSnapshot.tracks.length })
      const newEvents = env.fixture.events.slice(newPageMark)
      const newGum = newEvents.filter((event) => event.type === 'getUserMedia:call')
      eq(c, '新页面生命周期内无 getUserMedia 调用', newGum.length, 0)
      const newSummary = newLedger.summary()
      eq(c, '新页面 ledger 无 checker 请求', { preview: newSummary.previewIssued, confirm: newSummary.confirmIssued, lookup: newSummary.lookupIssued }, { preview: 0, confirm: 0, lookup: 0 })
      const text = await bodyText(newPage)
      c.phaseTexts.newPage = text
      textHas(c, '新页面已登录同账号且为停止态', text, '当前核销员：')
      ok(c, '新页面显示“开启摄像头扫码”按钮', (await newPage.getByRole('button', { name: '开启摄像头扫码', exact: true }).count()) === 1, 1, await newPage.getByRole('button', { name: '开启摄像头扫码', exact: true }).count())
      await shot(env, c, 'J2-新页面重登未自动开流')
      c.media.newPageLedgerFull = newLedger.summary()
    },
  },

  K: {
    mode: 'shim', category: 'network', name: '确认已提交但页面响应丢失（drop confirm response → 自动回查）',
    blocks: ['M', 'N', 'O'],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', frame: 'valid-a.png', shim: { behavior: 'grant', permissionState: 'prompt' } })
      const requestId = await previewViaCamera(env, 'valid-a.png')
      c.requestId = requestId
      const textBefore = await bodyText(env.page)
      c.phaseTexts.beforeConfirm = textBefore
      ok(c, '确认前页面显示请求标识', requestId.length >= 8 && textBefore.includes(requestId), requestId, requestId)
      ok(c, '识别票 A 并显示 1/2 票序', textBefore.includes(MOCK_TICKETS.A) && textBefore.includes('第 1 / 2 张'), '票 A，第 1 / 2 张', clip(textBefore, 700))
      const ledgerMark = env.ledger.mark()
      const drop = await dropNextConfirmResponse(env.page, { ledger: env.ledger })
      await env.page.getByRole('button', { name: '确认核销', exact: true }).click()
      const hit = await drop.hit(15000)
      c.dropHit = { status: hit.status, requestId: hit.requestId, ticketCode: hit.ticketCode, replayed: hit.body?.replayed }
      await waitReplay(env)
      const textAfter = await bodyText(env.page)
      c.phaseTexts.afterRecovery = textAfter
      const progress = await env.page.locator('.progress').innerText()
      const mock = server.counts()
      const ledgerFull = env.ledger.summary()
      const ledgerSince = env.ledger.summary(ledgerMark)
      const state = server.snapshot()
      c.phaseCounts.afterRecovery = { mock: mockCountsSummary(mock), ledgerSinceDrop: ledgerSince, ledgerFull }
      eq(c, '后端确认实际 201 且响应被丢弃', { status: hit.status, requestId: hit.requestId }, { status: 201, requestId }, { status: hit.status, requestId: hit.requestId })
      eq(c, '页面显示“重放结果（首次凭证）”', await env.page.getByRole('heading', { name: '重放结果（首次凭证）' }).count(), 1)
      eq(c, '页面不显示“核销成功”二次确认', await env.page.getByRole('heading', { name: '核销成功', exact: true }).count(), 0)
      textHas(c, '显示自动回查说明', textAfter, '按原请求标识查询到已提交的凭证，本次没有重复核销。')
      eq(c, '进度为 1/2', progress, '1/2')
      eq(c, 'mock confirmCalls=1', mock.confirmCalls, 1)
      eq(c, 'mock confirmBackend2xx=1', mock.confirmBackend2xx, 1)
      eq(c, 'mock lookupCalls=1', mock.lookupCalls, 1)
      eq(c, 'mock lookupBackend2xx=1', mock.lookupBackend2xx, 1)
      eq(c, 'mock confirmRequestIds 为该请求号', mock.confirmRequestIds, [requestId])
      eq(c, 'mock lookupRequestIds 为该请求号', mock.lookupRequestIds, [requestId])
      eq(c, 'ledger confirmIssued=1', ledgerSince.confirmIssued, 1)
      eq(c, 'ledger confirmPageResponses=0', ledgerSince.confirmPageResponses, 0)
      eq(c, 'ledger lookupIssued=1', ledgerSince.lookupIssued, 1)
      eq(c, 'ledger lookupPageResponses=1', ledgerSince.lookupPageResponses, 1)
      eq(c, 'ledger droppedResponses=1', ledgerSince.droppedResponses, 1)
      eq(c, 'ledger confirmRequestIds 为该请求号', ledgerSince.confirmRequestIds, [requestId])
      eq(c, 'ledger lookupRequestIds 为该请求号', ledgerSince.lookupRequestIds, [requestId])
      eq(c, 'mock 票 A 状态 USED', state.tickets.find((ticket) => ticket.alias === 'A')?.status, 'USED')
      eq(c, 'mock 订单 1 进度 1/2', { used: state.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000001')?.usedCount, total: state.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000001')?.ticketCount }, { used: 1, total: 2 })
      eq(c, 'mock 仅 1 条凭证（无第二凭证）', state.redemptions.length, 1)
      eq(c, 'mock 确认日志仅 1 条且为首次提交', server.logSince(0).filter((entry) => entry.kind === 'confirm').map((entry) => ({ status: entry.status, replayed: entry.replayed, requestId: entry.requestId })), [{ status: 201, replayed: false, requestId }])
      eq(c, 'mock 回查日志仅 1 条且命中', server.logSince(0).filter((entry) => entry.kind === 'lookup').map((entry) => ({ account: entry.account, status: entry.status, replayed: entry.replayed, requestId: entry.requestId })), [{ account: 'A', status: 200, replayed: true, requestId }])
      ok(c, '回查命中凭证与票一致', hit.body?.requestId === requestId && hit.body?.ticketCode === MOCK_TICKETS.A, 'requestId/ticketCode 一致', { requestId: hit.body?.requestId, ticketCode: hit.body?.ticketCode })
      await shot(env, c, 'K1-丢响应自动回查重放')
    },
  },

  L: {
    mode: 'shim', category: 'network', name: '确认未落单（请求未到 mock）→ 回查 404 → 用原标识重试',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', frame: 'valid-b.png', shim: { behavior: 'grant', permissionState: 'prompt' } })
      const requestId = await previewViaCamera(env, 'valid-b.png')
      c.requestId = requestId
      ok(c, '识别票 B 并显示第 2 / 2 张', (await bodyText(env.page)).includes(MOCK_TICKETS.B) && (await bodyText(env.page)).includes('第 2 / 2 张'), '票 B，第 2 / 2 张', null)
      const ledgerMark = env.ledger.mark()
      let abortHits = 0
      const confirmPattern = '**/api/v1/checker/redemptions/confirm'
      await env.page.route(confirmPattern, async (route) => {
        abortHits += 1
        try { await route.abort('failed') } catch { /* ignore */ }
      }, { times: 1 })
      await env.page.getByRole('button', { name: '确认核销', exact: true }).click()
      await waitPending(env)
      const textPending = await bodyText(env.page)
      c.phaseTexts.pending = textPending
      const mock1 = server.counts()
      const ledger1 = env.ledger.summary(ledgerMark)
      const state1 = server.snapshot()
      c.phaseCounts.afterAbort = { mock: mockCountsSummary(mock1), ledgerSinceFailedConfirm: ledger1 }
      eq(c, '首次确认被路由中止（未到后端）', abortHits, 1)
      eq(c, '首次确认后 mock confirmCalls=0', mock1.confirmCalls, 0)
      eq(c, '自动回查 1 次且 404', { calls: mock1.lookupCalls, backend2xx: mock1.lookupBackend2xx }, { calls: 1, backend2xx: 0 })
      eq(c, '失败后票 B 仍为 UNUSED', state1.tickets.find((ticket) => ticket.alias === 'B')?.status, 'UNUSED')
      eq(c, '页面显示“用原标识重试”按钮', await env.page.getByRole('button', { name: '用原标识重试', exact: true }).count(), 1)
      eq(c, '页面显示“按原请求标识查询”按钮', await env.page.getByRole('button', { name: '按原请求标识查询', exact: true }).count(), 1)
      textHas(c, '提示未查到凭证可用原标识重试', textPending, '未查到该请求标识的核销凭证。可用原请求标识重试，不会重复核销。')
      eq(c, 'ledger 首次 confirmIssued=1', ledger1.confirmIssued, 1)
      eq(c, 'ledger 首次 confirm 未到后端（status=null）', env.ledger.since(ledgerMark).find((entry) => entry.kind === 'confirm')?.status ?? null, null)
      eq(c, 'ledger 回查 lookupIssued=1 且页面响应 404', { lookupIssued: ledger1.lookupIssued, lookupStatus: env.ledger.since(ledgerMark).find((entry) => entry.kind === 'lookup')?.status }, { lookupIssued: 1, lookupStatus: 404 })
      eq(c, 'ledger 两次请求 requestId 均一致（当前仅首次）', env.ledger.since(ledgerMark).filter((entry) => entry.kind === 'confirm').map((entry) => entry.requestId), [requestId])
      await shot(env, c, 'L1-确认未落单待重试')

      await env.page.getByRole('button', { name: '用原标识重试', exact: true }).click()
      await waitSuccess(env)
      const textSuccess = await bodyText(env.page)
      c.phaseTexts.success = textSuccess
      const mock2 = server.counts()
      const ledger2 = env.ledger.summary(ledgerMark)
      const ledgerEntries = env.ledger.since(ledgerMark)
      const state2 = server.snapshot()
      const confirmsAfter = ledgerEntries.filter((entry) => entry.kind === 'confirm')
      const progress = await env.page.locator('.progress').innerText()
      c.phaseCounts.afterRetry = { mock: mockCountsSummary(mock2), ledgerSinceFailedConfirm: ledger2 }
      eq(c, '页面显示“核销成功”', await env.page.getByRole('heading', { name: '核销成功', exact: true }).count(), 1)
      eq(c, '进度为 1/2（本单仅确认 B）', progress, '1/2')
      eq(c, 'mock 仅 1 次成功确认（confirmCalls=1）', mock2.confirmCalls, 1)
      eq(c, 'mock confirmBackend2xx=1', mock2.confirmBackend2xx, 1)
      eq(c, 'mock 回查仍只有 1 次（404）', { calls: mock2.lookupCalls, backend2xx: mock2.lookupBackend2xx }, { calls: 1, backend2xx: 0 })
      eq(c, 'mock confirmRequestIds 为该请求号', mock2.confirmRequestIds, [requestId])
      eq(c, 'mock lookupRequestIds 为该请求号', mock2.lookupRequestIds, [requestId])
      eq(c, 'mock 票 B 状态 USED', state2.tickets.find((ticket) => ticket.alias === 'B')?.status, 'USED')
      eq(c, 'mock 票 B 绑定该请求号', state2.tickets.find((ticket) => ticket.alias === 'B')?.requestId, requestId)
      eq(c, 'mock 订单 1 进度 1/2（本单仅确认 B）', { used: state2.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000001')?.usedCount, total: state2.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000001')?.ticketCount }, { used: 1, total: 2 })
      eq(c, 'mock 仅 1 条凭证', state2.redemptions.length, 1)
      eq(c, 'ledger 两次 confirm 均同 requestId', confirmsAfter.map((entry) => entry.requestId), [requestId, requestId])
      eq(c, 'ledger 第一次 confirm 无后端响应、第二次 201', confirmsAfter.map((entry) => ({ status: entry.status, pageResponseSeen: entry.pageResponseSeen, error: entry.error || null })), [{ status: null, pageResponseSeen: false, error: 'net::ERR_FAILED' }, { status: 201, pageResponseSeen: true, error: null }])
      eq(c, 'ledger confirmIssued=2、confirmPageResponses=1', { issued: ledger2.confirmIssued, pageResponses: ledger2.confirmPageResponses }, { issued: 2, pageResponses: 1 })
      eq(c, 'ledger lookupIssued=1、lookupPageResponses=1', { issued: ledger2.lookupIssued, pageResponses: ledger2.lookupPageResponses }, { issued: 1, pageResponses: 1 })
      eq(c, 'ledger confirmRequestIds 唯一且为该请求号', ledger2.confirmRequestIds, [requestId])
      eq(c, '页面核销凭证 requestId 为该请求号', (await env.page.locator('.result-grid code').allInnerTexts()).includes(requestId), true)
      await shot(env, c, 'L2-原标识重试成功')
    },
  },

  M: {
    mode: 'shim', category: 'network', name: '确认丢响应后切到“场次查询”再返回“核销台”恢复（同账号）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', frame: 'valid-b.png', shim: { behavior: 'grant', permissionState: 'prompt' } })
      const requestId = await previewViaCamera(env, 'valid-b.png')
      c.requestId = requestId
      const ledgerMark = env.ledger.mark()
      const lookupAbort = await abortNextLookup(env.page)
      const drop = await dropNextConfirmResponse(env.page, { ledger: env.ledger })
      await env.page.getByRole('button', { name: '确认核销', exact: true }).click()
      const hit = await drop.hit(15000)
      c.dropHit = { status: hit.status, requestId: hit.requestId }
      await waitPending(env)
      await env.page.waitForTimeout(250)
      const pendingText = await bodyText(env.page)
      c.phaseTexts.pending = pendingText
      const mock1 = server.counts()
      const ledger1 = env.ledger.summary(ledgerMark)
      const state1 = server.snapshot()
      c.phaseCounts.afterDropAndAbortedLookup = { mock: mockCountsSummary(mock1), ledgerSinceDrop: ledger1, lookupAbortHits: lookupAbort.hits() }
      eq(c, '确认后端 201 且响应被丢弃', { status: hit.status, requestId: hit.requestId }, { status: 201, requestId }, { status: hit.status, requestId: hit.requestId })
      eq(c, '第一次自动回查被路由丢弃（未到 mock）', lookupAbort.hits(), 1)
      eq(c, 'mock 此时 confirmCalls=1、lookupCalls=0', { confirm: mock1.confirmCalls, lookup: mock1.lookupCalls }, { confirm: 1, lookup: 0 })
      eq(c, 'ledger 此时 confirmIssued=1、lookupIssued=1（被弃）', { confirmIssued: ledger1.confirmIssued, confirmPageResponses: ledger1.confirmPageResponses, lookupIssued: ledger1.lookupIssued, lookupPageResponses: ledger1.lookupPageResponses }, { confirmIssued: 1, confirmPageResponses: 0, lookupIssued: 1, lookupPageResponses: 0 })
      eq(c, '待确认期间票 B 已 USED', state1.tickets.find((ticket) => ticket.alias === 'B')?.status, 'USED')
      eq(c, '页面显示待确认重试按钮', await env.page.getByRole('button', { name: '用原标识重试', exact: true }).count(), 1)
      eq(c, '页面暂未显示凭证结果', await env.page.getByRole('heading', { name: '重放结果（首次凭证）' }).count(), 0)
      await shot(env, c, 'M1-待确认状态')

      // 真实 UI：切到“场次查询”再回“核销台”，CheckerDesk 卸载重挂
      await env.page.getByRole('button', { name: '场次查询', exact: true }).click()
      await env.page.getByRole('heading', { name: '场次查询' }).waitFor({ state: 'visible', timeout: 5000 })
      await env.page.waitForTimeout(350)
      eq(c, '切到“场次查询”后 CheckerDesk 已卸载', await env.page.getByRole('heading', { name: '核销台' }).count(), 0)
      await env.page.getByRole('button', { name: '核销台', exact: true }).click()
      await env.page.getByRole('heading', { name: '核销台' }).waitFor({ state: 'visible', timeout: 5000 })
      await waitReplay(env)
      const recoveredText = await bodyText(env.page)
      c.phaseTexts.recovered = recoveredText
      const mock2 = server.counts()
      const ledgerAll = env.ledger.summary()
      const ledgerEntries = env.ledger.snapshot()
      const state2 = server.snapshot()
      const progress = await env.page.locator('.progress').innerText()
      c.phaseCounts.afterReturn = { mock: mockCountsSummary(mock2), ledgerAll, lookupAbortHits: lookupAbort.hits() }
      eq(c, '返回后自动查回并显示“重放结果（首次凭证）”', await env.page.getByRole('heading', { name: '重放结果（首次凭证）' }).count(), 1)
      eq(c, '不显示“核销成功”二次确认', await env.page.getByRole('heading', { name: '核销成功', exact: true }).count(), 0)
      textHas(c, '显示自动回查说明', recoveredText, '按原请求标识查询到已提交的凭证，本次没有重复核销。')
      eq(c, '进度为 1/2（本单仅确认 B）', progress, '1/2')
      textHas(c, '恢复结果 requestId 为原请求号', recoveredText, requestId)
      eq(c, 'confirm 仍只有 1 次（mock）', mock2.confirmCalls, 1)
      eq(c, 'mock 最终 lookup 命中 1 次', { calls: mock2.lookupCalls, backend2xx: mock2.lookupBackend2xx }, { calls: 1, backend2xx: 1 })
      eq(c, 'mock confirmRequestIds / lookupRequestIds 同一请求号', { confirm: mock2.confirmRequestIds, lookup: mock2.lookupRequestIds }, { confirm: [requestId], lookup: [requestId] })
      eq(c, 'ledger confirmIssued=1（无第二次确认）', ledgerAll.confirmIssued, 1)
      eq(c, 'ledger lookupIssued=2（一次丢弃、一次成功）', ledgerAll.lookupIssued, 2)
      eq(c, 'ledger lookupPageResponses=1（仅成功那次）', ledgerAll.lookupPageResponses, 1)
      eq(c, 'ledger lookupRequestIds 均为原请求号', ledgerAll.lookupRequestIds, [requestId])
      eq(c, 'ledger confirmRequestIds 为原请求号', ledgerAll.confirmRequestIds, [requestId])
      eq(c, 'ledger 请求种类（不混入额外 checker 请求）', ledgerEntries.map((entry) => entry.kind), ['preview', 'confirm', 'lookup', 'lookup'])
      eq(c, 'mock 票 B USED、订单 1 为 1/2（本单仅确认 B）', { ticket: state2.tickets.find((ticket) => ticket.alias === 'B')?.status, used: state2.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000001')?.usedCount, total: state2.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000001')?.ticketCount }, { ticket: 'USED', used: 1, total: 2 })
      eq(c, 'mock 仅 1 条凭证', state2.redemptions.length, 1)
      await shot(env, c, 'M2-切页返回自动恢复')
    },
  },

  N: {
    mode: 'shim', category: 'network', name: '丢响应后退出并同账号重登自动恢复（票 C，新 reset）',
    blocks: ['O'],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', frame: 'valid-c.png', shim: { behavior: 'grant', permissionState: 'prompt' } })
      const requestId = await previewViaCamera(env, 'valid-c.png')
      c.requestId = requestId
      const textPreview = await bodyText(env.page)
      ok(c, '识别票 C 并显示第 1 / 2 张', textPreview.includes(MOCK_TICKETS.C) && textPreview.includes('第 1 / 2 张'), '票 C，第 1 / 2 张', clip(textPreview, 700))
      const ledgerMark = env.ledger.mark()
      const lookupAbort = await abortNextLookup(env.page)
      const drop = await dropNextConfirmResponse(env.page, { ledger: env.ledger })
      await env.page.getByRole('button', { name: '确认核销', exact: true }).click()
      const hit = await drop.hit(15000)
      await waitPending(env)
      await env.page.waitForTimeout(250)
      const mock1 = server.counts()
      const ledger1 = env.ledger.summary(ledgerMark)
      c.phaseCounts.beforeLogout = { mock: mockCountsSummary(mock1), ledgerSinceDrop: ledger1, lookupAbortHits: lookupAbort.hits() }
      eq(c, '确认后端 201 且响应被丢弃', hit.status, 201)
      eq(c, '第一次自动回查被丢弃', lookupAbort.hits(), 1)
      ok(c, '待确认时票 C 已 USED、订单 2 为 1/2', server.snapshot().tickets.find((ticket) => ticket.alias === 'C')?.status === 'USED' && server.snapshot().orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000002')?.usedCount === 1, 'USED / 1 of 2', null)
      await shot(env, c, 'N1-待确认状态')

      await env.page.getByRole('button', { name: '退出登录', exact: true }).click()
      await env.page.getByRole('heading', { name: '核销员登录' }).waitFor({ timeout: 10000 })
      await env.page.waitForTimeout(350)
      const mLoggedOut = server.counts()
      eq(c, '退出调用 logout 1 次', mLoggedOut.logoutCalls, 1)
      eq(c, '退出后 mock 无新增 confirm/lookup', { confirm: mLoggedOut.confirmCalls, lookup: mLoggedOut.lookupCalls }, { confirm: 1, lookup: 0 })
      await shot(env, c, 'N2-退出后登录表单')

      await submitLogin(env, 'A')
      await waitReplay(env)
      const recoveredText = await bodyText(env.page)
      c.phaseTexts.recovered = recoveredText
      const mock2 = server.counts()
      const ledgerAll = env.ledger.summary()
      const state2 = server.snapshot()
      const progress = await env.page.locator('.progress').innerText()
      c.phaseCounts.afterRelogin = { mock: mockCountsSummary(mock2), ledgerAll, lookupAbortHits: lookupAbort.hits() }
      eq(c, '同账号重登后自动恢复并显示“重放结果（首次凭证）”', await env.page.getByRole('heading', { name: '重放结果（首次凭证）' }).count(), 1)
      eq(c, '不显示“核销成功”二次确认', await env.page.getByRole('heading', { name: '核销成功', exact: true }).count(), 0)
      textHas(c, '显示自动回查说明', recoveredText, '按原请求标识查询到已提交的凭证，本次没有重复核销。')
      eq(c, '进度为 1/2', progress, '1/2')
      textHas(c, '恢复凭证 requestId 为原请求号', recoveredText, requestId)
      textHas(c, '恢复内容只属于 CHK-A', recoveredText, MOCK_ACCOUNTS.A.username)
      ok(c, '页面不出现 CHK-B 账号内容', !recoveredText.includes(MOCK_ACCOUNTS.B.username), '不含 CHK-B', recoveredText.includes(MOCK_ACCOUNTS.B.username))
      eq(c, 'confirm 仍 1 次（mock）', mock2.confirmCalls, 1)
      eq(c, 'mock confirmBackend2xx=1', mock2.confirmBackend2xx, 1)
      eq(c, 'mock 最终 lookup 命中 1 次', { calls: mock2.lookupCalls, backend2xx: mock2.lookupBackend2xx }, { calls: 1, backend2xx: 1 })
      eq(c, 'mock 两次登录、一次退出', { login: mock2.loginCalls, logout: mock2.logoutCalls }, { login: 2, logout: 1 })
      eq(c, 'mock confirmRequestIds / lookupRequestIds 同一请求号', { confirm: mock2.confirmRequestIds, lookup: mock2.lookupRequestIds }, { confirm: [requestId], lookup: [requestId] })
      eq(c, 'ledger confirmIssued=1、lookupIssued=2、lookupPageResponses=1', { confirm: ledgerAll.confirmIssued, lookupIssued: ledgerAll.lookupIssued, lookupPageResponses: ledgerAll.lookupPageResponses }, { confirm: 1, lookupIssued: 2, lookupPageResponses: 1 })
      eq(c, 'mock 票 C USED、订单 2 为 1/2', { ticket: state2.tickets.find((ticket) => ticket.alias === 'C')?.status, used: state2.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000002')?.usedCount, total: state2.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000002')?.ticketCount }, { ticket: 'USED', used: 1, total: 2 })
      eq(c, 'mock 仅 1 条凭证', state2.redemptions.length, 1)
      await shot(env, c, 'N3-重登自动恢复')
    },
  },

  O: {
    mode: 'shim', category: 'network', name: '账号不同不串数据：A 待确认 → 登录 B 不串 → 重新登录 A 恢复（票 D，新 reset）',
    blocks: [],
    async run(env, c) {
      await startDesk(env, c, { mode: 'shim', frame: PNG_D, shim: { behavior: 'grant', permissionState: 'prompt' } })
      const requestId = await previewViaCamera(env, PNG_D)
      c.requestId = requestId
      const ledgerMark = env.ledger.mark()
      const lookupAbort = await abortNextLookup(env.page)
      const drop = await dropNextConfirmResponse(env.page, { ledger: env.ledger })
      await env.page.getByRole('button', { name: '确认核销', exact: true }).click()
      const hit = await drop.hit(15000)
      await waitPending(env)
      await env.page.waitForTimeout(250)
      eq(c, '确认后端 201 且响应被丢弃', hit.status, 201)
      eq(c, 'A 的第一次自动回查被丢弃', lookupAbort.hits(), 1)
      eq(c, 'A 待确认时 mock confirmCalls=1、lookupCalls=0', { confirm: server.counts().confirmCalls, lookup: server.counts().lookupCalls }, { confirm: 1, lookup: 0 })
      ok(c, 'A 待确认时票 D USED、订单 2 为 1/2', server.snapshot().tickets.find((ticket) => ticket.alias === 'D')?.status === 'USED' && server.snapshot().orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000002')?.usedCount === 1, 'USED / 1 of 2（票 D 属订单 2）', server.snapshot().tickets.find((ticket) => ticket.alias === 'D')?.status)
      await shot(env, c, 'O1-A待确认状态')

      await env.page.getByRole('button', { name: '退出登录', exact: true }).click()
      await env.page.getByRole('heading', { name: '核销员登录' }).waitFor({ timeout: 10000 })
      const ledgerMarkB = env.ledger.mark()
      const mockMarkB = server.currentSequence()
      await submitLogin(env, 'B')
      await env.page.waitForTimeout(1600)
      const bText = await bodyText(env.page)
      c.phaseTexts.loggedInB = bText
      const mockB = server.counts()
      const ledgerAfterBLogin = env.ledger.summary(ledgerMarkB)
      const ledgerAllB = env.ledger.summary()
      c.phaseCounts.loggedInB = { mock: mockCountsSummary(mockB), ledgerSinceBLogin: ledgerAfterBLogin, ledgerAll: ledgerAllB, lookupAbortHits: lookupAbort.hits() }
      textHas(c, 'B 登录成功且为当前账号', bText, MOCK_ACCOUNTS.B.username)
      ok(c, 'B 的核销台不显示 A 的凭证/待确认', !bText.includes(requestId) && !bText.includes('重放结果') && !bText.includes('确认核销失败') && !bText.includes('确认核销成功'), '无 A 请求号、无凭证结果、无待确认', clip(bText, 900))
      ok(c, 'B 的核销台不显示 A 票 D 的内容', !bText.includes(MOCK_TICKETS.D), '不含票 D', bText.includes(MOCK_TICKETS.D))
      ok(c, 'B 登录后不显示 A 账号', !bText.includes(MOCK_ACCOUNTS.A.username), '不含 CHK-A', bText.includes(MOCK_ACCOUNTS.A.username))
      eq(c, 'B 登录后 mock 无新增 lookup/confirm', { lookup: server.logSince(mockMarkB).filter((entry) => entry.kind === 'lookup').length, confirm: server.logSince(mockMarkB).filter((entry) => entry.kind === 'confirm').length }, { lookup: 0, confirm: 0 })
      eq(c, 'B 登录后 ledger 无新增 lookup/confirm', { lookup: ledgerAfterBLogin.lookupIssued, confirm: ledgerAfterBLogin.confirmIssued }, { lookup: 0, confirm: 0 })
      eq(c, 'mock 至今 lookup 日志均为 A（无 B 身份回查）', lookupLogEntries(server.logSince(0)).map((entry) => entry.account), [])
      eq(c, 'ledger 至今仅 1 次 lookup（A 被丢弃那次）', ledgerAllB.lookupIssued, 1)
      eq(c, 'B 登录未触发额外 confirm', mockB.confirmCalls, 1)
      await shot(env, c, 'O2-B账号无A数据')

      await env.page.getByRole('button', { name: '退出登录', exact: true }).click()
      await env.page.getByRole('heading', { name: '核销员登录' }).waitFor({ timeout: 10000 })
      await submitLogin(env, 'A')
      await waitReplay(env)
      const recoveredText = await bodyText(env.page)
      c.phaseTexts.recoveredA = recoveredText
      const mockFinal = server.counts()
      const ledgerFinal = env.ledger.summary()
      const stateFinal = server.snapshot()
      const logsFinal = server.logSince(0)
      const progress = await env.page.locator('.progress').innerText()
      c.phaseCounts.finalA = { mock: mockCountsSummary(mockFinal), ledgerFinal, lookupAbortHits: lookupAbort.hits() }
      eq(c, '重新登录 A 后恢复“重放结果（首次凭证）”', await env.page.getByRole('heading', { name: '重放结果（首次凭证）' }).count(), 1)
      textHas(c, '显示自动回查说明', recoveredText, '按原请求标识查询到已提交的凭证，本次没有重复核销。')
      eq(c, '进度为 1/2', progress, '1/2')
      textHas(c, '恢复凭证 requestId 为 A 的原请求号', recoveredText, requestId)
      textHas(c, '当前账号恢复为 CHK-A', recoveredText, MOCK_ACCOUNTS.A.username)
      ok(c, '不出现 CHK-B 内容', !recoveredText.includes(MOCK_ACCOUNTS.B.username), '不含 CHK-B', recoveredText.includes(MOCK_ACCOUNTS.B.username))
      eq(c, 'mock 最终 confirmCalls=1（无第二次确认）', mockFinal.confirmCalls, 1)
      eq(c, 'mock 最终 lookup 命中 1 次', { calls: mockFinal.lookupCalls, backend2xx: mockFinal.lookupBackend2xx }, { calls: 1, backend2xx: 1 })
      eq(c, 'mock 登录 3 次、退出 2 次', { login: mockFinal.loginCalls, logout: mockFinal.logoutCalls }, { login: 3, logout: 2 })
      eq(c, 'mock confirmRequestIds / lookupRequestIds 同一请求号', { confirm: mockFinal.confirmRequestIds, lookup: mockFinal.lookupRequestIds }, { confirm: [requestId], lookup: [requestId] })
      eq(c, 'mock 所有 lookup 均以 A 身份且仅 1 条（无 B 身份回查）', lookupLogEntries(logsFinal).map((entry) => ({ account: entry.account, status: entry.status, requestId: entry.requestId })), [{ account: 'A', status: 200, requestId }])
      eq(c, 'ledger 最终 confirmIssued=1、lookupIssued=2、lookupPageResponses=1', { confirm: ledgerFinal.confirmIssued, lookupIssued: ledgerFinal.lookupIssued, lookupPageResponses: ledgerFinal.lookupPageResponses }, { confirm: 1, lookupIssued: 2, lookupPageResponses: 1 })
      eq(c, 'mock 票 D USED、订单 2 为 1/2（票 D 属订单 2）', { ticket: stateFinal.tickets.find((ticket) => ticket.alias === 'D')?.status, used: stateFinal.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000002')?.usedCount, total: stateFinal.orders.find((order) => order.orderNo === 'TB-00000000000000000000000000000002')?.ticketCount }, { ticket: 'USED', used: 1, total: 2 })
      eq(c, 'mock 仅 1 条凭证', stateFinal.redemptions.length, 1)
      await shot(env, c, 'O3-重新登录A恢复')
    },
  },
}

const ORDER = ['A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', 'M', 'N', 'O']

// ---------- 运行器 ----------

let server = null
const results = {
  meta: {
    line: 'lifecycle-network',
    title: 'M5.5 核销台正式验收 · 生命周期与网络失败',
    commit: BUILD_INFO.commit,
    buildInfo: BUILD_INFO,
    buildFileVerification: [],
    independentBuildDir: path.relative(RUN, path.join(RUN, 'dist-2be69eb')).replace(/\\/g, '/'),
    mockOnly: true,
    realBackendConnected: false,
    port: PORT,
    host: HOST,
    simulatedCameraNotice: '所有相机用例均为模拟相机：shim 只验证页面/接口逻辑，device 为 Chromium 假采集设备；均不代表真实手机亮码，不算 T10；真实 T10 由用户稍后现场验。',
    lifecycleModelNotice: '切页/隐藏为相机夹具的受控 Visibility API 模拟（非真实标签页切换）；退出登录、关闭页面为真实 UI/浏览器生命周期；权限拒绝为真实 Chromium 权限层（假设备）；无设备/占用/迟到授权/权限撤回为 shim 页面逻辑模拟。',
    node: process.version,
    npm: BUILD_INFO.npm,
    os: `${os.platform()} ${os.release()} ${os.arch()}`,
    nodeExecutable: process.execPath,
    playwrightCore: null,
    timezone: 'Asia/Shanghai',
    startedAt: new Date().toISOString(),
    endedAt: null,
    only: ONLY,
  },
  cases: [],
  skipped: [],
  defects: [],
  summary: { total: 0, passed: 0, failed: 0, skipped: 0 },
}

function writeResults() {
  results.meta.endedAt = new Date().toISOString()
  fs.writeFileSync(OUT_FILE, JSON.stringify(noPasswords(results), null, 2), 'utf8')
}

function buildSkipReasons(failedCase) {
  const blocks = CASES[failedCase.id]?.blocks || []
  const selected = (id) => !ONLY || ONLY.includes(id)
  return blocks.filter(selected).map((id) => ({
    id,
    reason: `${failedCase.id} 未通过：按要求停止依赖该链路的写作用例`,
  }))
}

async function main() {
  if (!(await portIsFree(PORT, HOST))) {
    throw new Error(`端口 ${PORT} 已被占用，按约定停止执行，不终止其他进程。`)
  }
  results.meta.buildFileVerification = verifyBuild()
  try {
    const coreDir = resolvePlaywrightCoreDir()
    const corePackage = JSON.parse(fs.readFileSync(path.join(coreDir, 'package.json'), 'utf8'))
    results.meta.playwrightCore = { dir: coreDir, version: corePackage.version }
  } catch (error) {
    results.meta.playwrightCore = { error: String(error?.message || error) }
  }
  console.log(`[lifecycle-network] port ${PORT} free; starting mock-only server`)
  server = await startMockServer({ port: PORT })
  const profileSuffix = `${Date.now().toString(36)}-${crypto.randomBytes(2).toString('hex')}`

  try {
    let skipMap = new Map()
    for (const id of ORDER) {
      if (ONLY && !ONLY.includes(id)) continue
      const def = CASES[id]
      if (skipMap.has(id)) {
        const skipped = {
          id,
          name: def.name,
          cameraMode: def.mode,
          reason: skipMap.get(id),
          at: new Date().toISOString(),
        }
        results.skipped.push(skipped)
        console.log(`[skip] ${id} ${def.name} — ${skipped.reason}`)
        writeResults()
        continue
      }
      const c = newCase(id, def)
      c.startedAt = new Date().toISOString()
      c.status = 'running'
      results.cases.push(c)
      server.resetState()
      const env = {
        c,
        origin: server.url,
        profileSuffix,
        fixture: null,
        page: null,
        ledger: null,
      }
      let finalSnapshot = null
      let finalEvents = null
      try {
        await def.run(env, c)
        c.status = 'done'
      } catch (error) {
        c.pass = false
        c.status = 'error'
        c.error = String(error?.stack || error)
        if (!c.failureReasons.length) c.failureReasons.push('用例执行异常（见 error）')
        try { await shot(env, c, 'failure') } catch { /* page may be closed */ }
        try { c.phaseTexts.failure = await bodyText(env.page) } catch { /* page may be closed */ }
        console.error(`[case ${id}] ERROR: ${error?.message || error}`)
      } finally {
        try { finalSnapshot = await fixtureSnapshot(env.page) } catch (error) { c.media.finalSnapshotError = String(error?.message || error) }
        try { finalEvents = env.fixture ? env.fixture.getEvents() : null } catch { /* ignore */ }
        c.endedAt = new Date().toISOString()
        c.eventsSummary = finalEvents ? summarizeEvents(finalEvents) : null
        if (finalSnapshot) c.media.snapshotFinal = summarizeSnapshot(finalSnapshot)
        try { c.counts = { mock: mockCountsSummary(server.counts()), ledger: ledgerSummarySafe(env.ledger) } } catch (error) { c.countsError = String(error?.message || error) }
        // 证据文件：账本、原始事件、mock 日志、最终快照
        try {
          const evidencePayload = {
            case: c,
            fixtureMeta: env.fixture?.meta || null,
            ledger: env.ledger ? env.ledger.snapshot() : null,
            events: finalEvents,
            mockLog: server.logSince(0),
            mockSnapshot: server.snapshot(),
            finalSnapshot,
          }
          const file = writeEvidence(id, evidencePayload)
          c.evidencePath = path.relative(HERE, file).replace(/\\/g, '/')
        } catch (error) {
          c.notes.push(`写证据文件失败：${error.message}`)
        }
        if (c.status === 'running') c.status = 'done'
        try { env.ledger?.dispose?.() } catch { /* ignore */ }
        try { await env.fixture?.close() } catch { /* ignore */ }
        if (!c.pass) {
          results.defects.push({
            id,
            name: c.name,
            reasons: [...c.failureReasons],
            error: c.error || null,
            screenshot: c.screenshots[c.screenshots.length - 1] || null,
            evidence: c.evidencePath || null,
          })
          for (const skip of buildSkipReasons(c)) if (!skipMap.has(skip.id)) skipMap.set(skip.id, skip.reason)
        }
      }
      console.log(`[${c.pass ? 'PASS' : 'FAIL'}] ${id} ${def.name} — assertions ${c.assertions.filter((a) => a.pass).length}/${c.assertions.length}${c.pass ? '' : ` failed: ${c.failureReasons.join(' | ')}`}`)
      writeResults()
    }
  } finally {
    const cases = results.cases
    results.summary = {
      total: cases.length,
      passed: cases.filter((item) => item.pass).length,
      failed: cases.filter((item) => !item.pass).length,
      skipped: results.skipped.length,
    }
    writeResults()
    if (server) await server.close()
    results.meta.endedAt = new Date().toISOString()
    writeResults()
    console.log(`[lifecycle-network] done: ${results.summary.passed} passed, ${results.summary.failed} failed, ${results.summary.skipped} skipped -> ${OUT_FILE}`)
  }
}

main().catch(async (error) => {
  console.error('[lifecycle-network] fatal:', error?.stack || error)
  try { if (server) await server.close() } catch { /* ignore */ }
  process.exitCode = 1
})
