// M5.5 核销台正式验收 · 浏览器二维码主线支线（qr-mainline）
// 被测对象：2be69eb 独立构建 dist-2be69eb（只读），共享 mock-server.mjs（127.0.0.1:18131）。
// 相机全部为模拟相机：device=Chromium 假采集设备 + Y4M；shim=canvas.captureStream 合成流。
// 模拟相机只验证页面/接口逻辑，不代表真实手机亮码，不算 T10。真实 T10 由用户稍后现场验。
// 本脚本只写 qr-mainline/（screenshots、evidence、results.json）；浏览器 profile 由共享夹具建在 fixture/.profiles/qr2be-*。
//
// 用法：node run-qr-mainline.mjs [--cases=A,B,...] [--batch=<批次名>]
// 可复跑：旧证据须保留，每个新批次使用独立输出目录；mock 状态每个用例 resetState()。
//   - 默认输出到 qr-mainline/ 顶层（仅当 screenshots/、evidence/ 为空时允许）；
//   - --batch=final-xxxx 输出到 qr-mainline/batches/<批次名>/，供复测/留档，不覆盖旧证据。

import fs from 'node:fs'
import net from 'node:net'
import path from 'node:path'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { startMockServer, MOCK_ACCOUNTS, MOCK_TICKETS } from '../harness/mock-server.mjs'
import { launchCameraFixture, fixtureSetFrame, fixtureSnapshot } from '../../fixture/camera-fixture.mjs'
import { attachCheckerRequestLedger } from '../../fixture/request-ledger.mjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const RUN = path.resolve(HERE, '..')
const CORE = path.resolve(HERE, '..', '..', 'fixture')
const MEDIA = path.join(CORE, 'media')
const PNG_DIR = path.join(MEDIA, 'png')
const argv = process.argv.slice(2)
const batchArg = argv.find((item) => item.startsWith('--batch='))
const BATCH = batchArg ? batchArg.slice('--batch='.length).replace(/[^A-Za-z0-9._-]/g, '_') || 'batch' : null
const OUT_ROOT = BATCH ? path.join(HERE, 'batches', BATCH) : HERE
const SHOTS = path.join(OUT_ROOT, 'screenshots')
const EVIDENCE = path.join(OUT_ROOT, 'evidence')
const RESULTS_FILE = path.join(OUT_ROOT, 'results.json')
const BUILD_DIR = path.join(RUN, 'dist-2be69eb')
const BUILD_INFO_FILE = path.join(RUN, 'build-info.json')
const VALID_D_PNG = path.join(HERE, 'assets', 'd-media', 'png', 'valid-d.png')
const HOST = '127.0.0.1'
const PORT = 18131
const ORIGIN = `http://${HOST}:${PORT}`
const PROFILE_PREFIX = 'qr2be'

const T = MOCK_TICKETS
const ORDER = {
  AB: 'TB-00000000000000000000000000000001',
  CD: 'TB-00000000000000000000000000000002',
}
const REQUEST_PATTERN = /^[A-Za-z0-9_-]{1,64}$/
const REQUEST_ID_PATTERN = /^m23-rd-[A-Za-z0-9]{12}$/
const MODE_LABEL = {
  device: '假设备（Chromium fake device + Y4M）',
  shim: '受控 shim（canvas.captureStream 合成流）',
}
const png = (name) => path.join(PNG_DIR, `${name}.png`)
const y4m = (name) => path.join(MEDIA, `${name}.y4m`)

const casesArg = argv.find((item) => item.startsWith('--cases='))
const ONLY_CASES = casesArg ? casesArg.slice('--cases='.length).split(',').map((s) => s.trim()).filter(Boolean) : null

// ---------- 输出与安全工具 ----------
function sha256File(file) {
  return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex').toUpperCase()
}

function sanitizeString(text) {
  let out = String(text)
  for (const account of Object.values(MOCK_ACCOUNTS)) {
    // 报告与证据只写 CHK-A / CHK-B，不写口令；mock 口令/账号均为虚构测试值。
    if (account.password) out = out.split(account.password).join('[MOCK_PASSWORD_REDACTED]')
    if (account.username) out = out.split(account.username).join(`CHK-${account.key}`)
  }
  return out
}

function writeJson(file, value) {
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, sanitizeString(JSON.stringify(value, null, 2)), 'utf8')
}

function toSafe(value) {
  if (value === undefined) return null
  try { return JSON.parse(JSON.stringify(value)) } catch { return String(value) }
}

function prepareOutput() {
  for (const dir of [SHOTS, EVIDENCE]) {
    const resolved = path.resolve(dir)
    if (!resolved.startsWith(HERE + path.sep)) throw new Error(`拒绝清理支线目录之外的路径：${resolved}`)
    if (fs.existsSync(resolved) && fs.readdirSync(resolved).length > 0) {
      throw new Error(`输出目录已有证据，请为复测另建批次目录：${resolved}`)
    }
    fs.mkdirSync(resolved, { recursive: true })
  }
}

function pngInfo(file) {
  const buf = fs.readFileSync(file)
  const sigOk = buf.length > 24
    && buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4e && buf[3] === 0x47
    && buf[4] === 0x0d && buf[5] === 0x0a && buf[6] === 0x1a && buf[7] === 0x0a
  const ihdrOk = sigOk && buf.toString('ascii', 12, 16) === 'IHDR'
  return {
    sigOk, ihdrOk,
    width: ihdrOk ? buf.readUInt32BE(16) : null,
    height: ihdrOk ? buf.readUInt32BE(20) : null,
    bytes: buf.length,
  }
}

function portInUse(port) {
  return new Promise((resolve) => {
    const socket = net.createConnection({ host: HOST, port })
    let settled = false
    const finish = (value) => {
      if (settled) return
      settled = true
      socket.destroy()
      resolve(value)
    }
    socket.setTimeout(900)
    socket.once('connect', () => finish(true))
    socket.once('timeout', () => finish(false))
    socket.once('error', () => finish(false))
  })
}

// ---------- 断言 ----------
function check(c, id, description, pass, expected, actual) {
  const assertion = { id, description, expected: toSafe(expected), actual: toSafe(actual), pass: Boolean(pass) }
  c.assertions.push(assertion)
  console.log(`[${c.id}] ${assertion.pass ? 'PASS' : 'FAIL'} ${id} — ${description}`)
  if (!assertion.pass) console.log(`        expected=${JSON.stringify(assertion.expected)} actual=${JSON.stringify(assertion.actual)}`)
  return assertion.pass
}

function checkEq(c, id, description, expected, actual) {
  const same = JSON.stringify(toSafe(expected)) === JSON.stringify(toSafe(actual))
  return check(c, id, description, same, expected, actual)
}

function checkIncludes(c, id, description, haystack, needle) {
  const contains = String(haystack ?? '').includes(needle)
  return check(c, id, description, contains, `包含「${needle}」`, contains ? `已包含「${needle}」` : `未包含「${needle}」`)
}

function ticketStatus(state, alias) {
  return state.tickets.find((ticket) => ticket.alias === alias)?.status ?? null
}

function orderProgress(state, orderNo) {
  const order = state.orders.find((item) => item.orderNo === orderNo)
  return order ? { usedCount: order.usedCount, ticketCount: order.ticketCount } : null
}

// ---------- 用例框架 ----------
// 注意：mock 只能在确认端口空闲之后启动（在 main 内），否则端口检查会把自己算成占用者。
let server = null
let results = null

function newCaseRecord(def) {
  const usesCamera = def.camera !== undefined ? def.camera : Boolean(def.mode)
  return {
    id: def.id,
    title: def.title,
    mode: def.mode || null,
    modeLabel: usesCamera ? MODE_LABEL[def.mode] : '未启用摄像头',
    simulatedCamera: usesCamera,
    status: 'running',
    assertions: [],
    screenshots: [],
    fixtures: [],
    browsers: [],
    fixtureSnapshots: [],
    bannerChecks: [],
    externalRequests: [],
    pageErrors: [],
    consoleErrors: [],
    stepRecords: [],
    startedAt: new Date().toISOString(),
  }
}

let profileCounter = 0

async function launch(c, options) {
  const mode = options.mode
  const profileId = `${PROFILE_PREFIX}-${c.id.toLowerCase()}-${mode}-${Date.now().toString(36)}-${++profileCounter}`
  const fixture = await launchCameraFixture({
    mode,
    y4mPath: options.y4m ? y4m(options.y4m) : undefined,
    permission: options.permission || (mode === 'device' ? 'granted' : 'prompt'),
    origin: ORIGIN,
    profileId,
    headless: true,
    shim: mode === 'shim' ? { behavior: 'grant', permissionState: 'prompt', ...(options.shim || {}) } : undefined,
  })
  c.fixtures.push(fixture)
  c.fixture = fixture
  c.page = fixture.page
  c.browsers.push({
    mode,
    y4m: fixture.meta.y4m,
    browserVersion: fixture.meta.browserVersion,
    chromePath: fixture.meta.chromePath,
    playwrightCore: fixture.meta.playwrightCore,
    profileId,
    startedAt: fixture.meta.startedAt,
  })
  fixture.page.on('request', (request) => {
    try {
      const url = request.url()
      if (!url.startsWith(ORIGIN) && !url.startsWith('data:') && !url.startsWith('blob:')) {
        c.externalRequests.push(url)
      }
    } catch { /* ignore */ }
  })
  fixture.page.on('pageerror', (error) => c.pageErrors.push(String(error?.stack || error)))
  fixture.page.on('console', (message) => {
    if (message.type() === 'error') c.consoleErrors.push(message.text())
  })
  if (options.instrument) await fixture.context.addInitScript(installFrameProbe)
  return fixture
}

async function ensureBanner(c) {
  // 只有真正启用相机的用例才要求/注入角标；手输、导图用例虽用 shim 浏览器夹具但从不开启摄像头。
  if (!c.simulatedCamera) return
  const text = `M5.5 模拟相机（${MODE_LABEL[c.mode]}；不是真实手机/摄像头，不代表 T10）`
  const ok = await c.page.evaluate((label) => {
    let el = document.getElementById('m55-sim-banner')
    if (!el) {
      el = document.createElement('div')
      el.id = 'm55-sim-banner'
      el.style.cssText = 'position:fixed;left:12px;bottom:12px;z-index:2147483647;background:#fff3c4;border:2px solid #d9b64a;padding:6px 10px;font:14px sans-serif;color:#333;max-width:82vw;'
      document.body.appendChild(el)
    }
    el.textContent = label
    return Boolean(el.isConnected && el.textContent.includes('模拟相机') && (el.textContent.includes('假设备') || el.textContent.includes('shim')))
  }, text)
  c.bannerChecks.push({ text, ok, at: new Date().toISOString() })
  if (!ok) throw new Error(`模拟相机角标注入/校验失败：${text}`)
}

async function openAndLogin(c) {
  const page = c.page
  await page.setViewportSize({ width: 1360, height: 960 })
  await page.goto(ORIGIN, { waitUntil: 'domcontentloaded' })
  c.ledger = attachCheckerRequestLedger(page)
  await login(c)
}

async function login(c) {
  const page = c.page
  await page.getByRole('button', { name: '核销台', exact: true }).click()
  await page.getByLabel('核销员账号').fill(MOCK_ACCOUNTS.A.username)
  await page.getByLabel('口令').fill(MOCK_ACCOUNTS.A.password)
  await page.getByRole('button', { name: '进入核销台', exact: true }).click()
  await page.getByText('当前核销员：').waitFor({ timeout: 8000 })
  await page.getByRole('button', { name: '开启摄像头扫码', exact: true }).waitFor({ timeout: 5000 })
}

async function shot(c, name, { camera = false } = {}) {
  if (camera && !name.includes('模拟相机')) throw new Error(`模拟相机截图文件名必须含「模拟相机」：${name}`)
  if (camera) await ensureBanner(c)
  const file = path.join(SHOTS, `${name}.png`)
  await c.page.screenshot({ path: file, fullPage: true })
  const info = pngInfo(file)
  if (!info.sigOk || !info.ihdrOk) throw new Error(`截图不是真实 PNG：${name}`)
  const record = {
    name,
    file: path.relative(HERE, file).replace(/\\/g, '/'),
    bytes: info.bytes,
    width: info.width,
    height: info.height,
    pngSignatureOk: info.sigOk,
    sha256: sha256File(file),
    simulatedCameraBanner: camera ? c.bannerChecks.at(-1)?.ok === true : null,
  }
  c.screenshots.push(record)
  console.log(`[${c.id}] screenshot ${record.file} (${record.width}x${record.height}, ${record.bytes} bytes)`)
  return record
}

const bodyText = (c) => c.page.locator('body').innerText()
const previewText = (c) => c.page.locator('section.preview-panel').innerText()
const resultText = (c) => c.page.locator('section.result-panel').innerText()

async function waitPreview(c, timeout = 15000) {
  await c.page.getByRole('heading', { name: '票面预览', exact: true }).waitFor({ timeout })
  return previewText(c)
}

async function waitSuccess(c, timeout = 8000) {
  await c.page.getByRole('heading', { name: '核销成功', exact: true }).waitFor({ timeout })
  return resultText(c)
}

async function progressText(c) {
  return (await c.page.locator('.result-panel .progress').innerText()).trim()
}

async function startCamera(c) {
  await c.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).click()
  await c.page.getByRole('button', { name: '停止扫码', exact: true }).waitFor({ timeout: 6000 })
}

async function clickConfirm(c) {
  await c.page.getByRole('button', { name: '确认核销', exact: true }).click()
}

async function clickScanNext(c) {
  await c.page.getByRole('button', { name: '扫描下一张', exact: true }).click()
}

async function recordSnapshot(c, label) {
  const snapshot = await fixtureSnapshot(c.page)
  c.fixtureSnapshots.push({ label, at: new Date().toISOString(), snapshot })
  return snapshot
}

function assertCountsMatchLedger(c, id = 'counts-vs-ledger') {
  const mock = server.counts()
  const ledger = c.ledger.summary()
  checkEq(c, id, '页面请求账本与 mock 访问日志一致（preview/confirm/lookup）',
    { preview: mock.previewCalls, confirm: mock.confirmCalls, lookup: mock.lookupCalls },
    { preview: ledger.previewIssued, confirm: ledger.confirmIssued, lookup: ledger.lookupIssued })
  checkEq(c, `${id}-request-ids`, 'confirm 请求号集合与 mock 记录一致', mock.confirmRequestIds, ledger.confirmRequestIds)
}

function assertNoExternal(c) {
  checkEq(c, 'mock-only', '页面未向 mock 之外发起任何请求（无真实后端/外部网络）', [], c.externalRequests)
  check(c, 'sim-banner', '相机角标已注入（仅相机用例要求固定测试角标）',
    !c.simulatedCamera || (c.bannerChecks.length > 0 && c.bannerChecks.every((item) => item.ok)),
    c.simulatedCamera ? 'banner ok' : '未启用摄像头，无角标要求',
    c.simulatedCamera ? c.bannerChecks.map((item) => item.ok) : 'n/a')
}

function compactMediaSnapshot(snapshot) {
  if (!snapshot) return null
  return {
    simulated: snapshot.simulated,
    mode: snapshot.meta?.mode,
    y4m: snapshot.meta?.y4m,
    secureContext: snapshot.secureContext,
    gumCallCount: snapshot.gumCallCount,
    gumConstraints: (snapshot.gumCalls || []).map((call) => ({ seq: call.seq, mode: call.mode, constraints: call.constraints, result: call.result, error: call.error || null })),
    activeTracks: snapshot.activeTracks,
    liveVideoTracks: snapshot.liveVideoTracks,
    trackStopCalls: snapshot.trackStopCalls,
    pageStopCalls: snapshot.pageStopCalls,
    fixtureStopCalls: snapshot.fixtureStopCalls,
    tracks: (snapshot.tracks || []).map((track) => ({
      id: track.id, kind: track.kind, source: track.source, label: track.label,
      createdAt: track.createdAt, stopCalls: track.stopCalls, pageStopCalls: track.pageStopCalls,
      fixtureStopCalls: track.fixtureStopCalls, endedEvents: track.endedEvents, stopAt: track.stopAt,
      readyState: track.readyState,
    })),
    streams: (snapshot.streams || []).map((stream) => ({ id: stream.id, source: stream.source, createdAt: stream.createdAt, active: stream.active })),
    shim: snapshot.shim,
    controlOps: snapshot.controlOps,
    lastError: snapshot.lastError,
  }
}

function compactMockState(state) {
  return {
    simulatedMock: state.simulatedMock,
    tickets: state.tickets.map((ticket) => ({
      alias: ticket.alias, ticketCode: ticket.ticketCode, orderNo: ticket.orderNo,
      ordinal: ticket.ordinal, ticketCount: ticket.ticketCount, status: ticket.status,
      requestId: ticket.requestId, redemptionNo: ticket.redemptionNo,
    })),
    orders: state.orders,
    redemptions: state.redemptions,
    counts: state.counts,
  }
}

async function writeCaseEvidence(c) {
  const dir = path.join(EVIDENCE, c.id)
  const evidence = {
    case: c.id, title: c.title, mode: c.mode, simulatedCamera: c.simulatedCamera,
    status: c.status, error: c.error || null,
    startedAt: c.startedAt, endedAt: c.endedAt, durationMs: c.durationMs,
    assertions: c.assertions,
    screenshots: c.screenshots,
    failureScreenshot: c.failureScreenshot || null,
    mock: server.snapshot(),
    ledger: { summary: c.ledger?.summary?.() || null, entries: c.ledger?.snapshot?.() || [] },
    fixtureSnapshots: c.fixtureSnapshots,
    finalFixtureSnapshot: c.finalFixtureSnapshot || null,
    fixtures: c.fixtures.map((fixture) => ({ meta: fixture.meta, events: fixture.getEvents() })),
    runtimes: c.browsers,
    bannerChecks: c.bannerChecks,
    externalRequests: c.externalRequests,
    pageErrors: c.pageErrors,
    consoleErrors: c.consoleErrors,
    stepRecords: c.stepRecords,
    probe: c.probe || null,
    probeAnalysis: c.probeAnalysis || null,
    finalBodyText: c.finalBodyText || null,
  }
  writeJson(path.join(dir, 'case-evidence.json'), evidence)
}

function caseForResults(c) {
  return {
    id: c.id,
    title: c.title,
    mode: c.mode,
    modeLabel: c.modeLabel,
    simulatedCamera: c.simulatedCamera,
    status: c.status,
    error: c.error || null,
    startedAt: c.startedAt,
    endedAt: c.endedAt,
    durationMs: c.durationMs,
    assertions: c.assertions,
    counts: server.counts(),
    mockState: compactMockState(server.snapshot()),
    ledger: { summary: c.ledger?.summary?.() || null },
    mediaSnapshots: c.fixtureSnapshots.map((item) => ({ label: item.label, at: item.at, snapshot: compactMediaSnapshot(item.snapshot) })),
    screenshots: c.screenshots,
    evidenceFile: path.relative(HERE, path.join(EVIDENCE, c.id, 'case-evidence.json')).replace(/\\/g, '/'),
    runtimes: c.browsers,
    browserVersions: [...new Set(c.browsers.map((item) => item.browserVersion).filter(Boolean))],
    bannerChecks: c.bannerChecks,
    externalRequests: c.externalRequests,
    pageErrors: c.pageErrors,
    consoleErrors: c.consoleErrors,
    stepRecords: c.stepRecords,
    probeAnalysis: c.probeAnalysis || null,
  }
}

async function executeCase(def) {
  const c = newCaseRecord(def)
  server.resetState()
  console.log(`\n=== ${c.id} ${c.title} [${c.mode ? `模拟相机/${c.mode}` : '无相机'}] ===`)
  try {
    await def.run(c)
  } catch (error) {
    c.error = String(error?.stack || error)
    c.status = 'failed'
    console.error(`[${c.id}] ERROR ${c.error}`)
  }
  try { if (c.page) c.finalBodyText = await bodyText(c) } catch { /* page may be gone */ }
  try { if (c.page) c.finalFixtureSnapshot = await fixtureSnapshot(c.page) } catch { /* ignore */ }
  if (c.status !== 'failed') {
    c.status = c.assertions.length > 0 && c.assertions.every((item) => item.pass) ? 'passed' : 'failed'
  }
  if (c.status === 'failed' && c.page) {
    try {
      await ensureBanner(c)
      const dir = path.join(EVIDENCE, c.id)
      fs.mkdirSync(dir, { recursive: true })
      const file = path.join(dir, `${c.id}-FAILURE-${c.simulatedCamera ? '模拟相机-' : ''}截图.png`)
      await c.page.screenshot({ path: file, fullPage: true })
      c.failureScreenshot = path.relative(HERE, file).replace(/\\/g, '/')
    } catch (error) { c.failureScreenshotError = String(error) }
  }
  c.endedAt = new Date().toISOString()
  c.durationMs = Date.parse(c.endedAt) - Date.parse(c.startedAt)
  await writeCaseEvidence(c)
  try { c.ledger?.dispose?.() } catch { /* ignore */ }
  for (const fixture of [...c.fixtures].reverse()) {
    try { await fixture.close() } catch { /* ignore */ }
  }
  c.fixtures = []
  return c
}

// ---------- 取帧周期探针（用例 J） ----------
// 只读包装浏览器原型：记录从 HTMLVideoElement 调用的 drawImage、所有 getImageData、350ms setTimeout。
// 不修改业务代码、不改共享夹具，只在本用例的浏览器上下文里生效。
function installFrameProbe() {
  if (window.__M55_FRAME_PROBE__) return
  const probe = {
    startedAt: Date.now(),
    patched: { drawImagePatched: false, getImageDataPatched: false, setTimeoutPatched: false },
    drawImage: [],
    getImageData: [],
    timers: [],
  }
  window.__M55_FRAME_PROBE__ = probe
  try {
    const proto = window.CanvasRenderingContext2D && CanvasRenderingContext2D.prototype
    if (proto) {
      const originalDrawImage = proto.drawImage
      proto.drawImage = function patchedDrawImage(source, ...rest) {
        try {
          if (source instanceof HTMLVideoElement) {
            probe.drawImage.push({
              t: performance.now(),
              wallAt: Date.now(),
              videoWidth: source.videoWidth,
              videoHeight: source.videoHeight,
              readyState: source.readyState,
              paused: source.paused,
              canvasWidth: this.canvas.width,
              canvasHeight: this.canvas.height,
              sourceTag: 'HTMLVideoElement',
            })
          }
        } catch { /* probe must not break page */ }
        return originalDrawImage.call(this, source, ...rest)
      }
      const originalGetImageData = proto.getImageData
      proto.getImageData = function patchedGetImageData(...args) {
        const record = {
          t: performance.now(),
          wallAt: Date.now(),
          args: args.slice(0, 4),
          canvasWidth: this.canvas.width,
          canvasHeight: this.canvas.height,
        }
        const result = originalGetImageData.apply(this, args)
        probe.getImageData.push(record)
        return result
      }
      probe.patched.drawImagePatched = true
      probe.patched.getImageDataPatched = true
    }
    const originalSetTimeout = window.setTimeout
    window.setTimeout = function patchedSetTimeout(handler, delay, ...args) {
      try {
        if (delay === 350) {
          probe.timers.push({
            t: performance.now(),
            wallAt: Date.now(),
            delay,
            stack: String(new Error().stack || '').split('\n').slice(1, 6).join(' | ').slice(0, 600),
          })
        }
      } catch { /* probe must not break page */ }
      return originalSetTimeout.call(window, handler, delay, ...args)
    }
    probe.patched.setTimeoutPatched = true
  } catch (error) {
    probe.patchError = String(error)
  }
}

const round2 = (value) => Math.round(value * 100) / 100

function analyzeFrameProbe(probe) {
  const draws = probe.drawImage || []
  const gets = probe.getImageData || []
  const timers = probe.timers || []
  const completed = Math.min(draws.length, gets.length, timers.length)
  const cycles = []
  const issues = []
  for (let index = 0; index < completed; index += 1) {
    const draw = draws[index]
    const get = gets[index]
    const timer = timers[index]
    const cycle = {
      index: index + 1,
      drawAtMs: round2(draw.t),
      getImageDataAtMs: round2(get.t),
      timer350AtMs: round2(timer.t),
      drawToGetMs: round2(get.t - draw.t),
      getToTimerMs: round2(timer.t - get.t),
      timerToNextDrawMs: index + 1 < completed ? round2(draws[index + 1].t - timer.t) : null,
      framesTaken: 1,
      videoWidth: draw.videoWidth,
      videoHeight: draw.videoHeight,
      canvasWidth: draw.canvasWidth,
      canvasHeight: draw.canvasHeight,
    }
    cycles.push(cycle)
    if (!(draw.t <= get.t)) issues.push(`cycle ${index + 1}: getImageData 早于 drawImage`)
    if (!(get.t < timer.t)) issues.push(`cycle ${index + 1}: 350ms timer 未在 getImageData 之后登记`)
    if (index + 1 < completed && !(timer.t < draws[index + 1].t)) issues.push(`cycle ${index + 1}: 下一周期 drawImage 早于上一周期 timer（重叠）`)
  }
  const gaps = cycles.map((item) => item.timerToNextDrawMs).filter((value) => typeof value === 'number')
  const decodeDurations = cycles.map((item) => item.getToTimerMs)
  return {
    counts: {
      drawImageFromVideo: draws.length,
      getImageData: gets.length,
      timer350: timers.length,
      completedCycles: completed,
      trailingDraws: draws.length - completed,
      trailingGetImageData: gets.length - completed,
      trailingTimers: timers.length - completed,
    },
    patched: probe.patched || null,
    patchError: probe.patchError || null,
    cycles,
    minGetToTimerMs: decodeDurations.length ? Math.min(...decodeDurations) : null,
    maxGetToTimerMs: decodeDurations.length ? Math.max(...decodeDurations) : null,
    minTimerToNextDrawMs: gaps.length ? Math.min(...gaps) : null,
    issues,
    timerStacks: timers.map((timer) => ({ t: round2(timer.t), stack: timer.stack })),
  }
}

// ---------- 用例定义 ----------
const defs = []
function defineCase(meta, run) { defs.push({ ...meta, run }) }

// A. 无码画面
defineCase({
  id: 'A',
  title: '无码画面（假设备 blank-loop）：3.5 秒无误识别、提示无码、流保持，手动停止后释放',
  mode: 'device',
}, async (c) => {
  await launch(c, { mode: 'device', y4m: 'blank-loop' })
  await openAndLogin(c)
  await ensureBanner(c)
  await startCamera(c)
  await c.page.waitForTimeout(3500)

  const text = await bodyText(c)
  checkEq(c, 'A-no-preview', '无码画面不出现票面预览', 0, await c.page.locator('#preview-title').count())
  checkEq(c, 'A-no-confirm', '无码画面不出现确认核销入口', 0, await c.page.getByRole('button', { name: '确认核销', exact: true }).count())
  checkIncludes(c, 'A-hint', '出现无码提示「未识别到二维码…」', text, '未识别到二维码')
  const scanning = await c.page.getByRole('button', { name: '停止扫码', exact: true }).isVisible()
  checkEq(c, 'A-scanning', '等待 3.5 秒后相机仍处于扫码状态（显示「停止扫码」）', true, scanning)
  const snap = await recordSnapshot(c, 'A-扫码中-无码画面')
  check(c, 'A-track-live', 'video 轨道仍 live（active video track），且未采集 audio',
    snap.activeTracks >= 1 && snap.liveVideoTracks >= 1 && snap.tracks.length >= 1 && snap.tracks.every((track) => track.kind === 'video'),
    'activeTracks>=1 且全部为 video 轨',
    { activeTracks: snap.activeTracks, liveVideoTracks: snap.liveVideoTracks, kinds: snap.tracks.map((track) => track.kind) })
  const m0 = server.counts()
  checkEq(c, 'A-zero-requests', '等待 3.5 秒内 preview/confirm/lookup 均为 0',
    { preview: 0, confirm: 0, lookup: 0 },
    { preview: m0.previewCalls, confirm: m0.confirmCalls, lookup: m0.lookupCalls })
  await shot(c, 'A-模拟相机-假设备-无码画面保持扫码', { camera: true })

  await c.page.getByRole('button', { name: '停止扫码', exact: true }).click()
  await c.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).waitFor({ timeout: 5000 })
  await c.page.waitForTimeout(400)
  const after = await recordSnapshot(c, 'A-手动停止后')
  check(c, 'A-stop-release', '手动停止后 activeTracks=0、所有轨道 ended、页面 k track.stop',
    after.activeTracks === 0 && after.tracks.length >= 1 && after.tracks.every((track) => track.readyState === 'ended') && after.pageStopCalls >= 1,
    { activeTracks: 0, allEnded: true, pageStopCalls: '>=1' },
    { activeTracks: after.activeTracks, trackStates: after.tracks.map((track) => track.readyState), pageStopCalls: after.pageStopCalls })
  const stopEvents = c.fixture.getEvents().filter((event) => event.type === 'track:stop')
  check(c, 'A-stop-event', '夹具事件记录到页面调用 track.stop（readyState=ended）',
    stopEvents.some((event) => event.by === 'page' && event.readyState === 'ended'),
    'by=page, readyState=ended',
    stopEvents.map((event) => ({ by: event.by, readyState: event.readyState, trackId: event.trackId })))
  const restored = await c.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).isVisible()
  checkEq(c, 'A-ui-restored', 'UI 恢复「开启摄像头扫码」按钮', true, restored)
  await shot(c, 'A-模拟相机-假设备-停止后轨道释放', { camera: true })

  assertCountsMatchLedger(c)
  assertNoExternal(c)
})

// B. 唯一合法单票 A
defineCase({
  id: 'B',
  title: '唯一合法单票 A（假设备 valid-a-loop）：audio:false、预览后立即停流、循环帧 7 秒不重复预检、确认 1/2',
  mode: 'device',
}, async (c) => {
  await launch(c, { mode: 'device', y4m: 'valid-a-loop' })
  await openAndLogin(c)
  await ensureBanner(c)
  await startCamera(c)

  const pText = await waitPreview(c)
  const snap = await recordSnapshot(c, 'B-预览出现后立即')
  checkIncludes(c, 'B-ticket', '预览显示票 A 票码', pText, T.A)
  checkIncludes(c, 'B-ordinal', '预览显示本单票序「第 1 / 2 张」', pText, '第 1 / 2 张')
  checkIncludes(c, 'B-attraction', '预览显示景点「M5.5 模拟验收景区」', pText, 'M5.5 模拟验收景区')
  checkIncludes(c, 'B-order', '预览显示订单号 TB-…0001', pText, ORDER.AB)
  checkIncludes(c, 'B-window', '预览显示「入园时段」', pText, '入园时段')
  checkIncludes(c, 'B-status', '预览显示票状态「未使用」', pText, '未使用')
  const badge = (await c.page.locator('section.preview-panel .badge').innerText()).trim()
  checkEq(c, 'B-badge', '预览标记为「可核销」', '可核销', badge)
  checkEq(c, 'B-confirm-entry', '出现「确认核销」入口', 1, await c.page.getByRole('button', { name: '确认核销', exact: true }).count())

  checkEq(c, 'B-gum-once', '仅调用 1 次 getUserMedia', 1, snap.gumCallCount)
  const firstConstraints = snap.gumCalls[0]?.constraints || null
  check(c, 'B-audio-false', '首次 getUserMedia 的 constraints.audio === false',
    firstConstraints?.audio === false, { audio: false }, { audio: firstConstraints?.audio, hasVideo: Boolean(firstConstraints?.video) })
  check(c, 'B-video-constraint', '首次 getUserMedia 含 video 约束',
    Boolean(firstConstraints && firstConstraints.video), 'video 约束存在', firstConstraints?.video ?? null)
  check(c, 'B-audio-not-captured', '未采集音频轨（唯一轨道为 video）',
    snap.tracks.length >= 1 && snap.tracks.every((track) => track.kind === 'video'),
    '所有轨道 kind=video', snap.tracks.map((track) => track.kind))
  check(c, 'B-stop-immediately', '预览出现后流已立即停止：activeTracks=0、所有轨 ended、页面 k track.stop',
    snap.activeTracks === 0 && snap.tracks.length >= 1 && snap.tracks.every((track) => track.readyState === 'ended') && snap.pageStopCalls >= 1,
    { activeTracks: 0, allEnded: true, pageStopCalls: '>=1' },
    { activeTracks: snap.activeTracks, states: snap.tracks.map((track) => track.readyState), pageStopCalls: snap.pageStopCalls, stopCalls: snap.tracks.map((track) => track.stopCalls) })
  const stopEvents = c.fixture.getEvents().filter((event) => event.type === 'track:stop')
  check(c, 'B-stop-event', '夹具事件含页面调用 track.stop（ended）',
    stopEvents.some((event) => event.by === 'page' && event.readyState === 'ended'),
    'by=page, readyState=ended',
    stopEvents.map((event) => ({ by: event.by, readyState: event.readyState, trackId: event.trackId })))
  const firstStreamId = snap.streams[0]?.id || null
  check(c, 'B-single-stream', '仅 1 条流、1 条轨道',
    snap.streams.length === 1 && snap.tracks.length === 1,
    { streams: 1, tracks: 1 }, { streams: snap.streams.length, tracks: snap.tracks.length, streamId: firstStreamId })
  await shot(c, 'B-模拟相机-假设备-单票A预览', { camera: true })

  // 识别后保持/循环帧 7 秒，不点确认：不得再产生任何预检/确认，也不得有凭证。
  await c.page.waitForTimeout(7000)
  const holdCounts = server.counts()
  const holdState = server.snapshot()
  const holdSnap = await recordSnapshot(c, 'B-等待7秒后')
  checkEq(c, 'B-hold-counts', '识别后循环帧 7 秒不点确认：preview=1、confirm=0、lookup=0',
    { preview: 1, confirm: 0, lookup: 0 },
    { preview: holdCounts.previewCalls, confirm: holdCounts.confirmCalls, lookup: holdCounts.lookupCalls })
  checkEq(c, 'B-hold-no-receipt', '等待期间无成功凭证', 0, holdState.redemptions.length)
  checkEq(c, 'B-hold-result-absent', '等待期间不出现结果面板', 0, await c.page.locator('section.result-panel').count())
  checkEq(c, 'B-hold-gum', '等待期间 getUserMedia 仍为 1 次', 1, holdSnap.gumCallCount)
  checkEq(c, 'B-hold-preview-visible', '等待期间票面预览仍在（未自行确认）', 1, await c.page.locator('#preview-title').count())

  await clickConfirm(c)
  const rText = await waitSuccess(c)
  const progress = await progressText(c)
  const finalCounts = server.counts()
  const finalState = server.snapshot()
  checkEq(c, 'B-progress', '确认后 UI 进度为 1/2', '1/2', progress)
  checkIncludes(c, 'B-result-type', '结果标题为「核销成功」', rText, '已核销')
  checkEq(c, 'B-confirm-once', 'confirm 请求仅 1 次且后端 2xx 1 次',
    { confirm: 1, confirm2xx: 1 },
    { confirm: finalCounts.confirmCalls, confirm2xx: finalCounts.confirmBackend2xx })
  checkEq(c, 'B-receipts', '凭证 1 条', 1, finalState.redemptions.length)
  checkEq(c, 'B-mock-A-used', 'mock 票 A=USED', 'USED', ticketStatus(finalState, 'A'))
  checkEq(c, 'B-mock-B-unused', 'mock 票 B=UNUSED', 'UNUSED', ticketStatus(finalState, 'B'))
  const requestId = finalCounts.confirmRequestIds[0] || null
  check(c, 'B-request-id', '请求号仅 1 个且格式合法（m23-rd-xxxxxxxxxxxx）',
    finalCounts.confirmRequestIds.length === 1 && REQUEST_ID_PATTERN.test(requestId) && REQUEST_PATTERN.test(requestId),
    '1 个，匹配 /^m23-rd-[A-Za-z0-9]{12}$/',
    { count: finalCounts.confirmRequestIds.length, requestId })
  const receipt = finalState.redemptions[0]?.receipt || null
  check(c, 'B-receipt-request-id', '凭证 requestId 与确认请求号一致',
    receipt?.requestId === requestId, requestId, receipt?.requestId ?? null)
  check(c, 'B-result-shows-request', '结果面板显示请求标识',
    Boolean(requestId) && rText.includes(requestId), requestId, Boolean(requestId) && rText.includes(requestId))
  await shot(c, 'B-模拟相机-假设备-核销1比2', { camera: true })

  assertCountsMatchLedger(c)
  assertNoExternal(c)
})

// C. 同单两张 A→B（shim 动态切帧）
defineCase({
  id: 'C',
  title: '同单两张 A→B（受控 shim 动态切帧）：不点「扫描下一张」不重开；新 GUM/新流；confirm 2 次请求号独立；2/2',
  mode: 'shim',
}, async (c) => {
  await launch(c, { mode: 'shim' })
  await openAndLogin(c)
  await ensureBanner(c)
  await fixtureSetFrame(c.page, png('valid-a'))
  await startCamera(c)

  const aText = await waitPreview(c)
  checkIncludes(c, 'C-A-preview', 'A 票预览（第 1 / 2 张）', aText, '第 1 / 2 张')
  checkIncludes(c, 'C-A-ticket', 'A 票预览显示票 A', aText, T.A)
  checkIncludes(c, 'C-A-badge', 'A 票预览可核销', aText, '可核销')
  const sAfterA = await recordSnapshot(c, 'C-A票预览后')
  check(c, 'C-A-stop', 'A 识别后流立即停止',
    sAfterA.activeTracks === 0 && sAfterA.tracks.length >= 1 && sAfterA.tracks.every((track) => track.readyState === 'ended') && sAfterA.pageStopCalls >= 1,
    { activeTracks: 0, allEnded: true, pageStopCalls: '>=1' },
    { activeTracks: sAfterA.activeTracks, states: sAfterA.tracks.map((track) => track.readyState), pageStopCalls: sAfterA.pageStopCalls })
  const gumAfterA = sAfterA.gumCallCount
  checkEq(c, 'C-A-gum-once', 'A 票识别时 getUserMedia 仅 1 次', 1, gumAfterA)

  await clickConfirm(c)
  await waitSuccess(c)
  checkEq(c, 'C-A-progress', 'A 确认成功后 UI 显示 1/2', '1/2', await progressText(c))
  const stateAfterA = server.snapshot()
  checkEq(c, 'C-A-used', 'A 确认后 mock 票 A=USED、B=UNUSED', { A: 'USED', B: 'UNUSED' }, { A: ticketStatus(stateAfterA, 'A'), B: ticketStatus(stateAfterA, 'B') })

  // 不点「扫描下一张」等 2 秒：不得自动重开相机、不得有新预览
  await c.page.waitForTimeout(2000)
  const sWait = await recordSnapshot(c, 'C-A确认后等待2秒未点扫描下一张')
  const waitCounts = server.counts()
  checkEq(c, 'C-no-auto-gum', 'A 确认后不点「扫描下一张」等 2 秒：getUserMedia 次数不增加', gumAfterA, sWait.gumCallCount)
  checkEq(c, 'C-no-new-preview', '等待 2 秒无新预览请求', 1, waitCounts.previewCalls)
  const waitUi = { resultPanels: await c.page.locator('section.result-panel').count(), previewPanels: await c.page.locator('section.preview-panel').count(), progress: await progressText(c) }
  check(c, 'C-no-auto-preview', '等待 2 秒结果面板仍在、无新票面预览',
    waitUi.resultPanels === 1 && waitUi.previewPanels === 0 && waitUi.progress === '1/2',
    { resultPanels: 1, previewPanels: 0, progress: '1/2' }, waitUi)

  // 切到 B，点「扫描下一张」→ 必须新开 GUM/新流
  await fixtureSetFrame(c.page, png('valid-b'))
  await clickScanNext(c)
  const bText = await waitPreview(c)
  checkIncludes(c, 'C-B-preview', 'B 票预览（第 2 / 2 张）', bText, '第 2 / 2 张')
  checkIncludes(c, 'C-B-ticket', 'B 票预览显示票 B', bText, T.B)
  checkIncludes(c, 'C-B-not-A', 'B 票预览不显示票 A（防错票）', bText.includes(T.A) ? '包含 A（错误）' : '未包含 A', '未包含 A')
  checkIncludes(c, 'C-B-badge', 'B 票预览可核销', bText, '可核销')
  const sB = await recordSnapshot(c, 'C-B票预览后')
  checkEq(c, 'C-B-new-gum', '点击「扫描下一张」后产生新的 getUserMedia（共 2 次）', 2, sB.gumCallCount)
  const streamIds = sB.streams.map((stream) => stream.id)
  const trackIds = sB.tracks.map((track) => track.id)
  check(c, 'C-B-new-stream-track', '新流/新轨道：streams≥2、tracks≥2 且 ID 互不相同',
    streamIds.length >= 2 && new Set(streamIds).size === streamIds.length
      && trackIds.length >= 2 && new Set(trackIds).size === trackIds.length,
    { uniqueStreams: '>=2', uniqueTracks: '>=2' },
    { streamIds, trackIds })
  check(c, 'C-B-stop', 'B 识别后流再次立即停止',
    sB.activeTracks === 0 && sB.tracks.length >= 2 && sB.tracks.every((track) => track.readyState === 'ended') && sB.pageStopCalls >= 2,
    { activeTracks: 0, allEnded: true, pageStopCalls: '>=2' },
    { activeTracks: sB.activeTracks, states: sB.tracks.map((track) => track.readyState), pageStopCalls: sB.pageStopCalls })
  await shot(c, 'C-模拟相机-shim-B票预览2比2', { camera: true })

  await clickConfirm(c)
  await waitSuccess(c)
  const progress = await progressText(c)
  const finalCounts = server.counts()
  const finalState = server.snapshot()
  checkEq(c, 'C-progress', 'B 确认后 UI 进度为 2/2', '2/2', progress)
  checkEq(c, 'C-final-counts', 'preview=2、confirm=2、lookup=0',
    { preview: 2, confirm: 2, lookup: 0 },
    { preview: finalCounts.previewCalls, confirm: finalCounts.confirmCalls, lookup: finalCounts.lookupCalls })
  check(c, 'C-request-ids', '两个 confirm 请求号都存在、互不相等且格式合法',
    finalCounts.confirmRequestIds.length === 2
      && finalCounts.confirmRequestIds[0] !== finalCounts.confirmRequestIds[1]
      && finalCounts.confirmRequestIds.every((id) => REQUEST_ID_PATTERN.test(id) && REQUEST_PATTERN.test(id)),
    '2 个互不相等的 m23-rd-xxxxxxxxxxxx',
    finalCounts.confirmRequestIds)
  checkEq(c, 'C-mock-used', 'mock 两票 A/B 均 USED', { A: 'USED', B: 'USED' }, { A: ticketStatus(finalState, 'A'), B: ticketStatus(finalState, 'B') })
  checkEq(c, 'C-receipts', '凭证 2 条', 2, finalState.redemptions.length)
  checkEq(c, 'C-order-progress', '订单 TB-…0001 usedCount=2（2 张）', { usedCount: 2, ticketCount: 2 }, orderProgress(finalState, ORDER.AB))
  const receiptRequestIds = finalState.redemptions.map((item) => item.receipt.requestId)
  check(c, 'C-receipt-request-ids', '两张凭证的 requestId 与两个 confirm 请求号一一对应',
    receiptRequestIds.length === 2 && [...receiptRequestIds].sort().join('|') === [...finalCounts.confirmRequestIds].sort().join('|'),
    finalCounts.confirmRequestIds, receiptRequestIds)

  // B 确认后保持 B 重复帧 2.2 秒：不得再自动预检/确认
  await c.page.waitForTimeout(2200)
  const holdCounts = server.counts()
  const sHold = await recordSnapshot(c, 'C-B确认后保持B帧等待2.2秒')
  checkEq(c, 'C-hold-counts', 'B 确认后保持重复帧 2.2 秒不再预检/确认',
    { preview: 2, confirm: 2, lookup: 0 },
    { preview: holdCounts.previewCalls, confirm: holdCounts.confirmCalls, lookup: holdCounts.lookupCalls })
  checkEq(c, 'C-hold-gum', 'B 确认后不自动重开相机（getUserMedia 仍为 2 次）', 2, sHold.gumCallCount)
  checkEq(c, 'C-hold-progress', '结果仍为 2/2', '2/2', await progressText(c))
  await shot(c, 'C-模拟相机-shim-核销2比2', { camera: true })

  assertCountsMatchLedger(c)
  assertNoExternal(c)
})

// D. 旧票复扫
defineCase({
  id: 'D',
  title: '旧票复扫（受控 shim）：A/B 已核销后点「扫描下一张」再给 A → 预览显示不可核销，无确认入口，流仍停',
  mode: 'shim',
}, async (c) => {
  await launch(c, { mode: 'shim' })
  await openAndLogin(c)
  await ensureBanner(c)
  await fixtureSetFrame(c.page, png('valid-a'))
  await startCamera(c)
  await waitPreview(c)
  await clickConfirm(c)
  await waitSuccess(c)
  checkEq(c, 'D-setup-A-1-2', '前置：A 确认成功 1/2', '1/2', await progressText(c))
  await fixtureSetFrame(c.page, png('valid-b'))
  await clickScanNext(c)
  const bText = await waitPreview(c)
  checkIncludes(c, 'D-setup-B-ticket', '前置：B 票预览为第 2 / 2 张且票码为 B', bText, '第 2 / 2 张')
  checkIncludes(c, 'D-setup-B-code', '前置：B 票码正确', bText, T.B)
  await clickConfirm(c)
  await waitSuccess(c)
  checkEq(c, 'D-setup-2-2', '前置：B 确认成功 2/2', '2/2', await progressText(c))
  const setupCounts = server.counts()
  const setupState = server.snapshot()
  checkEq(c, 'D-setup-used', '前置：A/B 均 USED，凭证 2 条',
    { A: 'USED', B: 'USED', redemptions: 2 },
    { A: ticketStatus(setupState, 'A'), B: ticketStatus(setupState, 'B'), redemptions: setupState.redemptions.length })
  checkEq(c, 'D-setup-counts', '前置：preview=2、confirm=2', { preview: 2, confirm: 2 }, { preview: setupCounts.previewCalls, confirm: setupCounts.confirmCalls })

  // 从结果点「扫描下一张」，再次给 A 画面
  await fixtureSetFrame(c.page, png('valid-a'))
  await clickScanNext(c)
  const oldText = await waitPreview(c)
  const sOld = await recordSnapshot(c, 'D-旧票A复扫预览后')
  checkIncludes(c, 'D-old-ticket', '旧票 A 复扫预览显示票码 A', oldText, T.A)
  checkIncludes(c, 'D-old-badge', '预览标记「不可核销」', oldText, '不可核销')
  checkIncludes(c, 'D-old-notice', '显示「当前不可核销」', oldText, '当前不可核销')
  checkIncludes(c, 'D-old-status', '票状态显示「已核销」', oldText, '已核销')
  checkIncludes(c, 'D-old-code', '显示错误码 TICKET_ALREADY_USED', oldText, 'TICKET_ALREADY_USED')
  checkIncludes(c, 'D-old-ordinal', '仍显示本单票序「第 1 / 2 张」', oldText, '第 1 / 2 张')
  const oldBadge = (await c.page.locator('section.preview-panel .badge').innerText()).trim()
  checkEq(c, 'D-old-badge-text', '预览徽标文本为「不可核销」', '不可核销', oldBadge)
  checkEq(c, 'D-no-confirm-button', '旧票预览没有可点的「确认核销」按钮', 0, await c.page.getByRole('button', { name: '确认核销', exact: true }).count())
  const afterCounts = server.counts()
  const afterState = server.snapshot()
  checkEq(c, 'D-confirm-not-increased', '复扫旧票后 confirm 不增加（仍为 2）', 2, afterCounts.confirmCalls)
  checkEq(c, 'D-preview-increased', '复扫旧票产生 1 次预览请求（累计 3）', 3, afterCounts.previewCalls)
  checkEq(c, 'D-receipts-unchanged', '凭证仍为 2 条', 2, afterState.redemptions.length)
  check(c, 'D-request-ids-unchanged', 'confirm 请求号仍为原来的 2 个（未新增确认）',
    afterCounts.confirmRequestIds.length === 2
      && [...afterCounts.confirmRequestIds].sort().join('|') === [...setupCounts.confirmRequestIds].sort().join('|'),
    setupCounts.confirmRequestIds, afterCounts.confirmRequestIds)
  check(c, 'D-stream-still-stopped', '旧票识别后流仍立即停止（规则适用于唯一合法票码，即使不可核销）',
    sOld.activeTracks === 0 && sOld.tracks.length >= 1 && sOld.tracks.every((track) => track.readyState === 'ended') && sOld.pageStopCalls >= 3,
    { activeTracks: 0, allEnded: true, pageStopCalls: '>=3' },
    { activeTracks: sOld.activeTracks, states: sOld.tracks.map((track) => track.readyState), pageStopCalls: sOld.pageStopCalls })
  checkEq(c, 'D-gum-count', '复扫使用第 3 次 getUserMedia', 3, sOld.gumCallCount)
  await shot(c, 'D-模拟相机-shim-旧票A复扫不可核销', { camera: true })

  // 保持旧票画面 1.5 秒：不得自动确认
  await c.page.waitForTimeout(1500)
  const holdCounts = server.counts()
  checkEq(c, 'D-hold-counts', '旧票画面保持 1.5 秒：preview 仍为 3、confirm 仍为 2',
    { preview: 3, confirm: 2 }, { preview: holdCounts.previewCalls, confirm: holdCounts.confirmCalls })
  checkEq(c, 'D-hold-no-confirm', '旧票画面保持 1.5 秒仍无确认入口', 0, await c.page.getByRole('button', { name: '确认核销', exact: true }).count())

  assertCountsMatchLedger(c)
  assertNoExternal(c)
})

// E1 / E2. 多码（不同票 / 同码重复）
function defineMultiCodeCase(id, title, y4mName, shortLabel) {
  defineCase({ id, title, mode: 'device' }, async (c) => {
    await launch(c, { mode: 'device', y4m: y4mName })
    await openAndLogin(c)
    await ensureBanner(c)
    await startCamera(c)
    await c.page.waitForTimeout(3500)

    const text = await bodyText(c)
    checkEq(c, `${id}-no-preview`, '多码画面不出现票面预览', 0, await c.page.locator('#preview-title').count())
    checkEq(c, `${id}-no-confirm`, '多码画面不出现「确认核销」入口', 0, await c.page.getByRole('button', { name: '确认核销', exact: true }).count())
    checkIncludes(c, `${id}-hint`, '出现多码提示「检测到多个二维码…」', text, '检测到多个二维码')
    const scanning = await c.page.getByRole('button', { name: '停止扫码', exact: true }).isVisible()
    checkEq(c, `${id}-scanning`, '多码画面下相机仍在扫码（显示「停止扫码」）', true, scanning)
    const snap = await recordSnapshot(c, `${id}-扫码中-多码`)
    check(c, `${id}-track-live`, '多码画面下 video 轨道仍 live',
      snap.activeTracks >= 1 && snap.liveVideoTracks >= 1,
      'activeTracks>=1 且 liveVideoTracks>=1',
      { activeTracks: snap.activeTracks, liveVideoTracks: snap.liveVideoTracks })
    const counts = server.counts()
    checkEq(c, `${id}-zero-requests`, '多码画面下 preview/confirm/lookup 均为 0',
      { preview: 0, confirm: 0, lookup: 0 },
      { preview: counts.previewCalls, confirm: counts.confirmCalls, lookup: counts.lookupCalls })
    await shot(c, `${id}-模拟相机-假设备-${shortLabel}保持扫码`, { camera: true })

    await c.page.getByRole('button', { name: '停止扫码', exact: true }).click()
    await c.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).waitFor({ timeout: 5000 })
    await c.page.waitForTimeout(400)
    const after = await recordSnapshot(c, `${id}-手动停止后`)
    check(c, `${id}-stop-release`, '手动停止后 activeTracks=0、所有轨 ended、页面 k track.stop',
      after.activeTracks === 0 && after.tracks.length >= 1 && after.tracks.every((track) => track.readyState === 'ended') && after.pageStopCalls >= 1,
      { activeTracks: 0, allEnded: true, pageStopCalls: '>=1' },
      { activeTracks: after.activeTracks, states: after.tracks.map((track) => track.readyState), pageStopCalls: after.pageStopCalls })
    checkEq(c, `${id}-ui-restored`, 'UI 恢复「开启摄像头扫码」', true, await c.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).isVisible())
    await shot(c, `${id}-模拟相机-假设备-${shortLabel}停止后释放`, { camera: true })

    assertCountsMatchLedger(c)
    assertNoExternal(c)
  })
}
defineMultiCodeCase('E1', '多码（不同票码 A/B，假设备 multi-ab-loop）：无预览/无确认/零预检，流保持，手动停止释放', 'multi-ab-loop', '多码不同票A-B')
defineMultiCodeCase('E2', '多码（同一票码 A 重复两次，假设备 multi-aa-loop）：按多码处理，不得当单码放行', 'multi-aa-loop', '多码同码重复A-A')

// F. 非票码
defineCase({
  id: 'F',
  title: '非票码（假设备 non-ticket-loop）：提示不是电子票码，无预览/预检/确认/回查，流保持，手动停止释放',
  mode: 'device',
}, async (c) => {
  await launch(c, { mode: 'device', y4m: 'non-ticket-loop' })
  await openAndLogin(c)
  await ensureBanner(c)
  await startCamera(c)
  await c.page.waitForTimeout(3500)

  const text = await bodyText(c)
  checkEq(c, 'F-no-preview', '非票码不出现票面预览', 0, await c.page.locator('#preview-title').count())
  checkEq(c, 'F-no-confirm', '非票码不出现「确认核销」入口', 0, await c.page.getByRole('button', { name: '确认核销', exact: true }).count())
  checkIncludes(c, 'F-hint', '提示「当前二维码不是电子票码…」', text, '当前二维码不是电子票码')
  const scanning = await c.page.getByRole('button', { name: '停止扫码', exact: true }).isVisible()
  checkEq(c, 'F-scanning', '非票码画面下相机仍在扫码（显示「停止扫码」）', true, scanning)
  const snap = await recordSnapshot(c, 'F-扫码中-非票码')
  check(c, 'F-track-live', '非票码画面下 video 轨道仍 live',
    snap.activeTracks >= 1 && snap.liveVideoTracks >= 1,
    'activeTracks>=1 且 liveVideoTracks>=1',
    { activeTracks: snap.activeTracks, liveVideoTracks: snap.liveVideoTracks })
  const counts = server.counts()
  checkEq(c, 'F-zero-requests', '非票码画面下 preview/confirm/lookup 均为 0',
    { preview: 0, confirm: 0, lookup: 0 },
    { preview: counts.previewCalls, confirm: counts.confirmCalls, lookup: counts.lookupCalls })
  await shot(c, 'F-模拟相机-假设备-非票码保持扫码', { camera: true })

  await c.page.getByRole('button', { name: '停止扫码', exact: true }).click()
  await c.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).waitFor({ timeout: 5000 })
  await c.page.waitForTimeout(400)
  const after = await recordSnapshot(c, 'F-手动停止后')
  check(c, 'F-stop-release', '手动停止后 activeTracks=0、所有轨 ended、页面 k track.stop',
    after.activeTracks === 0 && after.tracks.length >= 1 && after.tracks.every((track) => track.readyState === 'ended') && after.pageStopCalls >= 1,
    { activeTracks: 0, allEnded: true, pageStopCalls: '>=1' },
    { activeTracks: after.activeTracks, states: after.tracks.map((track) => track.readyState), pageStopCalls: after.pageStopCalls })
  checkEq(c, 'F-ui-restored', 'UI 恢复「开启摄像头扫码」', true, await c.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).isVisible())
  await shot(c, 'F-模拟相机-假设备-非票码停止后释放', { camera: true })

  assertCountsMatchLedger(c)
  assertNoExternal(c)
})

// G. 手输回归
defineCase({
  id: 'G',
  title: '手输回归（不启用摄像头）：合法 C 预览/确认 1/2；非法格式客户端拦截不发请求；已核销 C 预览不可核销',
  mode: 'shim',
  camera: false,
}, async (c) => {
  await launch(c, { mode: 'shim' })
  await openAndLogin(c)

  await c.page.getByLabel('电子票码').fill(T.C)
  await c.page.getByRole('button', { name: '预览票码', exact: true }).click()
  const pText = await waitPreview(c)
  checkIncludes(c, 'G-valid-ordinal', '手输 C 预览显示「第 1 / 2 张」', pText, '第 1 / 2 张')
  checkIncludes(c, 'G-valid-ticket', '手输 C 预览显示票码 C', pText, T.C)
  checkIncludes(c, 'G-valid-status', '手输 C 预览票状态「未使用」', pText, '未使用')
  const badge = (await c.page.locator('section.preview-panel .badge').innerText()).trim()
  checkEq(c, 'G-valid-badge', '手输 C 预览可核销', '可核销', badge)
  const firstSnap = await recordSnapshot(c, 'G-手输C票预览')
  checkEq(c, 'G-gum-0-preview', '手输预览时 getUserMedia=0（未启用摄像头）', 0, firstSnap.gumCallCount)
  const m1 = server.counts()
  checkEq(c, 'G-preview-count-1', '手输预览后 preview=1、confirm=0、lookup=0',
    { preview: 1, confirm: 0, lookup: 0 },
    { preview: m1.previewCalls, confirm: m1.confirmCalls, lookup: m1.lookupCalls })
  await shot(c, 'G-手输-C票预览')

  await clickConfirm(c)
  await waitSuccess(c)
  checkEq(c, 'G-progress', '手输 C 确认后 UI 进度 1/2', '1/2', await progressText(c))
  const m2 = server.counts()
  const state2 = server.snapshot()
  checkEq(c, 'G-confirm-count', '手输 confirm=1 且后端 2xx 1 次', { confirm: 1, confirm2xx: 1 }, { confirm: m2.confirmCalls, confirm2xx: m2.confirmBackend2xx })
  checkEq(c, 'G-mock-C-used', 'mock 票 C=USED、D=UNUSED', { C: 'USED', D: 'UNUSED' }, { C: ticketStatus(state2, 'C'), D: ticketStatus(state2, 'D') })
  const requestId = m2.confirmRequestIds[0] || null
  check(c, 'G-request-id', '手输请求号仅 1 个且格式合法', m2.confirmRequestIds.length === 1 && REQUEST_ID_PATTERN.test(requestId), '1 个 m23-rd-xxxxxxxxxxxx', m2.confirmRequestIds)
  const g2 = await recordSnapshot(c, 'G-手输C票确认后')
  checkEq(c, 'G-gum-0-confirm', '手输确认后 getUserMedia 仍为 0', 0, g2.gumCallCount)
  await shot(c, 'G-手输-C票核销1比2')

  // 继续核销下一张（手输入口），输入非法格式
  await c.page.getByRole('button', { name: '继续核销下一张', exact: true }).click()
  await c.page.waitForTimeout(250)
  checkEq(c, 'G-next-cleared', '「继续核销下一张」后结果与预览清空', { result: 0, preview: 0 }, { result: await c.page.locator('section.result-panel').count(), preview: await c.page.locator('section.preview-panel').count() })
  const mark = c.ledger.mark()
  const beforeInvalid = server.counts()
  await c.page.getByLabel('电子票码').fill('ET-1234')
  await c.page.getByRole('button', { name: '预览票码', exact: true }).click()
  await c.page.getByText('票码格式无效', { exact: false }).first().waitFor({ timeout: 3000 })
  await c.page.waitForTimeout(300)
  const afterInvalid = server.counts()
  const invalidText = await bodyText(c)
  checkIncludes(c, 'G-invalid-client-message', '非法格式提示「票码格式无效」', invalidText, '票码格式无效')
  checkEq(c, 'G-invalid-no-mock-request', '非法格式不向 mock 发任何请求（preview/confirm/lookup 不变）',
    { preview: beforeInvalid.previewCalls, confirm: beforeInvalid.confirmCalls, lookup: beforeInvalid.lookupCalls },
    { preview: afterInvalid.previewCalls, confirm: afterInvalid.confirmCalls, lookup: afterInvalid.lookupCalls })
  const invalidLedger = c.ledger.summary(mark)
  checkEq(c, 'G-invalid-no-ledger-request', '非法格式在请求账本中无新增 preview/confirm/lookup', { preview: 0, confirm: 0, lookup: 0 }, { preview: invalidLedger.previewIssued, confirm: invalidLedger.confirmIssued, lookup: invalidLedger.lookupIssued })
  checkEq(c, 'G-invalid-no-preview', '非法格式不出现票面预览/确认入口', { preview: 0, confirm: 0 }, { preview: await c.page.locator('#preview-title').count(), confirm: await c.page.getByRole('button', { name: '确认核销', exact: true }).count() })

  // 已核销 C 再预览：不可核销
  await c.page.getByLabel('电子票码').fill(T.C)
  await c.page.getByRole('button', { name: '预览票码', exact: true }).click()
  const oldText = await waitPreview(c)
  checkIncludes(c, 'G-old-badge', '已核销 C 预览显示「不可核销」', oldText, '不可核销')
  checkIncludes(c, 'G-old-status', '已核销 C 预览显示「已核销」', oldText, '已核销')
  checkIncludes(c, 'G-old-code', '已核销 C 预览显示 TICKET_ALREADY_USED', oldText, 'TICKET_ALREADY_USED')
  checkEq(c, 'G-old-no-confirm', '已核销 C 预览无「确认核销」按钮', 0, await c.page.getByRole('button', { name: '确认核销', exact: true }).count())
  const m3 = server.counts()
  checkEq(c, 'G-old-counts', '已核销 C 预览后 preview=2、confirm 仍为 1、lookup=0',
    { preview: 2, confirm: 1, lookup: 0 },
    { preview: m3.previewCalls, confirm: m3.confirmCalls, lookup: m3.lookupCalls })
  const g3 = await recordSnapshot(c, 'G-手输已核销C票不可核销')
  checkEq(c, 'G-gum-0-final', '手输全程 getUserMedia=0', 0, g3.gumCallCount)
  await shot(c, 'G-手输-已核销C票不可核销')

  assertCountsMatchLedger(c)
  assertNoExternal(c)
})

// H. 导图回归
defineCase({
  id: 'H',
  title: '导图回归（不启用摄像头）：C/D 单码成功；multi-ab、multi-aa、non-ticket、blank 均拒绝且零请求；GUM 始终 0',
  mode: 'shim',
  camera: false,
}, async (c) => {
  await launch(c, { mode: 'shim' })
  await openAndLogin(c)
  const page = c.page

  async function resetAndLogin() {
    server.resetState()
    await page.reload({ waitUntil: 'domcontentloaded' })
    await login(c)
  }

  async function recordStep(label, mark, extra) {
    const mock = server.counts()
    const ledger = c.ledger.summary(mark)
    const snap = await fixtureSnapshot(page)
    checkEq(c, `H-${label}-counts`, `${label}：页面 ledger 与 mock 计数一致（preview/confirm/lookup）`,
      { preview: mock.previewCalls, confirm: mock.confirmCalls, lookup: mock.lookupCalls },
      { preview: ledger.previewIssued, confirm: ledger.confirmIssued, lookup: ledger.lookupIssued })
    checkEq(c, `H-${label}-gum`, `${label}：getUserMedia=0（不启用摄像头）`, 0, snap.gumCallCount)
    c.stepRecords.push({
      label,
      at: new Date().toISOString(),
      mockCounts: mock,
      mockLog: server.snapshot().log,
      ledgerSummary: ledger,
      ledgerEntries: c.ledger.snapshot(mark),
      gumCallCount: snap.gumCallCount,
      ...extra,
    })
  }

  const upload = (file) => page.locator('input[type=file]').setInputFiles(file)

  // H1: 共享 valid-c.png（C 票，第 1 / 2 张）
  {
    const label = 'valid-c'
    await resetAndLogin()
    const mark = c.ledger.mark()
    await upload(png('valid-c'))
    const text = await waitPreview(c)
    checkIncludes(c, 'H-valid-c-ordinal', 'valid-c：自动进入预览并显示「第 1 / 2 张」', text, '第 1 / 2 张')
    checkIncludes(c, 'H-valid-c-ticket', 'valid-c：预览票码为 C', text, T.C)
    checkIncludes(c, 'H-valid-c-status', 'valid-c：票状态「未使用」', text, '未使用')
    await shot(c, 'H-导图-valid-c单码预览')
    await clickConfirm(c)
    await waitSuccess(c)
    checkEq(c, 'H-valid-c-progress', 'valid-c：确认成功 1/2', '1/2', await progressText(c))
    const state = server.snapshot()
    checkEq(c, 'H-valid-c-used', 'valid-c：mock 票 C=USED、D=UNUSED', { C: 'USED', D: 'UNUSED' }, { C: ticketStatus(state, 'C'), D: ticketStatus(state, 'D') })
    const counts = server.counts()
    checkEq(c, 'H-valid-c-confirm-once', 'valid-c：preview=1、confirm=1、lookup=0', { preview: 1, confirm: 1, lookup: 0 }, { preview: counts.previewCalls, confirm: counts.confirmCalls, lookup: counts.lookupCalls })
    check(c, 'H-valid-c-request-id', 'valid-c：请求号格式合法', counts.confirmRequestIds.length === 1 && REQUEST_ID_PATTERN.test(counts.confirmRequestIds[0]), '1 个 m23-rd-xxxxxxxxxxxx', counts.confirmRequestIds)
    await shot(c, 'H-导图-valid-c核销1比2')
    await recordStep(label, mark, { file: 'shared fixture/media/png/valid-c.png' })
  }

  // H2: 本支线生成的 D 票图片 valid-d.png（第 2 / 2 张）
  {
    const label = 'valid-d'
    await resetAndLogin()
    const mark = c.ledger.mark()
    await upload(VALID_D_PNG)
    const text = await waitPreview(c)
    checkIncludes(c, 'H-valid-d-ordinal', 'valid-d：自动进入预览并显示「第 2 / 2 张」', text, '第 2 / 2 张')
    checkIncludes(c, 'H-valid-d-ticket', 'valid-d：预览票码为 D', text, T.D)
    checkIncludes(c, 'H-valid-d-status', 'valid-d：票状态「未使用」', text, '未使用')
    await shot(c, 'H-导图-valid-d单码预览')
    await clickConfirm(c)
    await waitSuccess(c)
    checkEq(c, 'H-valid-d-progress', 'valid-d：确认成功（订单 TB-…0002 进度 1/2）', '1/2', await progressText(c))
    const state = server.snapshot()
    checkEq(c, 'H-valid-d-used', 'valid-d：mock 票 D=USED、C=UNUSED', { C: 'UNUSED', D: 'USED' }, { C: ticketStatus(state, 'C'), D: ticketStatus(state, 'D') })
    const counts = server.counts()
    checkEq(c, 'H-valid-d-confirm-once', 'valid-d：preview=1、confirm=1、lookup=0', { preview: 1, confirm: 1, lookup: 0 }, { preview: counts.previewCalls, confirm: counts.confirmCalls, lookup: counts.lookupCalls })
    await shot(c, 'H-导图-valid-d核销1比2')
    await recordStep(label, mark, { file: 'qr-mainline/assets/d-media/png/valid-d.png（D 票虚构样本）' })
  }

  // H3..H6: 错误图片，各用新 reset 防止前一张票占用
  const errorSteps = [
    { label: 'multi-ab', file: png('multi-ab'), text: '检测到 2 个二维码', shotName: 'H-导图-multi-ab多码拒绝', desc: 'multi-ab：多码（不同票）被拒绝，无预览、零请求' },
    { label: 'multi-aa', file: png('multi-aa'), text: '检测到 2 个二维码', shotName: 'H-导图-multi-aa同码重复拒绝', desc: 'multi-aa：同码重复按多码拒绝，无预览、零请求' },
    { label: 'non-ticket', file: png('non-ticket'), text: '识别到 1 个二维码，但不是电子票码', shotName: 'H-导图-non-ticket非票码拒绝', desc: 'non-ticket：非票码被拒绝，无预览、零请求' },
    { label: 'blank', file: png('blank'), text: '未识别到二维码', shotName: 'H-导图-blank无码拒绝', desc: 'blank：无码被拒绝，无预览、零请求' },
  ]
  for (const step of errorSteps) {
    await resetAndLogin()
    const mark = c.ledger.mark()
    await upload(step.file)
    await page.getByText(step.text, { exact: false }).first().waitFor({ timeout: 15000 })
    await page.waitForTimeout(300)
    const text = await bodyText(c)
    checkIncludes(c, `H-${step.label}-hint`, step.desc, text, step.text)
    checkEq(c, `H-${step.label}-no-preview`, `${step.label}：不出现票面预览/确认入口`, { preview: 0, confirm: 0 }, { preview: await page.locator('#preview-title').count(), confirm: await page.getByRole('button', { name: '确认核销', exact: true }).count() })
    const mock = server.counts()
    checkEq(c, `H-${step.label}-zero-mock`, `${step.label}：mock 无 preview/confirm/lookup`, { preview: 0, confirm: 0, lookup: 0 }, { preview: mock.previewCalls, confirm: mock.confirmCalls, lookup: mock.lookupCalls })
    const ledger = c.ledger.summary(mark)
    checkEq(c, `H-${step.label}-zero-ledger`, `${step.label}：账本无 preview/confirm/lookup`, { preview: 0, confirm: 0, lookup: 0 }, { preview: ledger.previewIssued, confirm: ledger.confirmIssued, lookup: ledger.lookupIssued })
    await shot(c, step.shotName)
    await recordStep(step.label, mark, { file: path.relative(path.resolve(HERE, '..', '..'), step.file).replace(/\\/g, '/') })
  }

  const lastSnap = await recordSnapshot(c, 'H-最后一步blank后')
  checkEq(c, 'H-gum-always-0', '导图全程 getUserMedia 始终为 0', 0, lastSnap.gumCallCount)
  assertNoExternal(c)
})

// I. 入口锁定关系
defineCase({
  id: 'I',
  title: '入口锁定关系与角标：相机激活→手输/导图 disabled；预览/确认中/结果→相机 disabled（手输状态按实际记录）',
  mode: 'shim',
}, async (c) => {
  await launch(c, { mode: 'shim' })
  await openAndLogin(c)
  await ensureBanner(c)
  await startCamera(c)

  const input = c.page.getByLabel('电子票码')
  const previewBtn = c.page.getByRole('button', { name: '预览票码', exact: true })
  const imageBtn = c.page.getByRole('button', { name: '选择二维码图片', exact: true })
  const cameraBtn = c.page.getByRole('button', { name: '开启摄像头扫码', exact: true })

  const activeStates = {
    inputDisabled: await input.isDisabled(),
    previewBtnDisabled: await previewBtn.isDisabled(),
    imageBtnDisabled: await imageBtn.isDisabled(),
    stopScanVisible: await c.page.getByRole('button', { name: '停止扫码', exact: true }).isVisible(),
  }
  checkEq(c, 'I-camera-locks-manual', '相机激活（扫码中）时：手输输入框、预览票码、选择二维码图片均 disabled',
    { inputDisabled: true, previewBtnDisabled: true, imageBtnDisabled: true, stopScanVisible: true }, activeStates)
  await shot(c, 'I-模拟相机-shim-相机激活时手输与导图禁用', { camera: true })

  await fixtureSetFrame(c.page, png('valid-a'))
  await waitPreview(c)
  const previewStates = {
    cameraBtnDisabled: await cameraBtn.isDisabled(),
    cameraBtnVisible: await cameraBtn.isVisible(),
    stopScanCount: await c.page.getByRole('button', { name: '停止扫码', exact: true }).count(),
    inputDisabled: await input.isDisabled(),
    previewBtnDisabled: await previewBtn.isDisabled(),
    imageBtnDisabled: await imageBtn.isDisabled(),
  }
  checkEq(c, 'I-preview-locks-camera', '预览出现后相机入口 disabled 且不再显示停止扫码（预览/确认/待确认时相机禁用）',
    { cameraBtnDisabled: true, cameraBtnVisible: true, stopScanCount: 0 },
    { cameraBtnDisabled: previewStates.cameraBtnDisabled, cameraBtnVisible: previewStates.cameraBtnVisible, stopScanCount: previewStates.stopScanCount })
  c.stepRecords.push({ label: 'I-preview-entry-states', recordedActual: previewStates, note: '手输入口在预览态按源码 entryLocked 不含 preview，实际状态仅记录，不据此判失败' })
  await shot(c, 'I-模拟相机-shim-预览时相机禁用', { camera: true })

  // 延迟确认响应 1.5 秒，以便观察确认中（entryLocked）入口锁定
  let routeHit = false
  await c.page.route('**/api/v1/checker/redemptions/confirm', async (route) => {
    routeHit = true
    await new Promise((resolve) => setTimeout(resolve, 1500))
    await route.continue()
  }, { times: 1 })
  await clickConfirm(c)
  await c.page.getByRole('button', { name: '确认中…', exact: true }).waitFor({ timeout: 3000 })
  await c.page.waitForTimeout(250)
  const confirmingStates = {
    confirmingBtnDisabled: await c.page.getByRole('button', { name: '确认中…', exact: true }).isDisabled(),
    inputDisabled: await input.isDisabled(),
    previewBtnDisabled: await previewBtn.isDisabled(),
    imageBtnDisabled: await imageBtn.isDisabled(),
    cameraBtnDisabled: await cameraBtn.isDisabled(),
  }
  checkEq(c, 'I-confirming-locks-all', '确认请求在途时：确认中按钮、手输/预览、导图、相机入口全部 disabled',
    { confirmingBtnDisabled: true, inputDisabled: true, previewBtnDisabled: true, imageBtnDisabled: true, cameraBtnDisabled: true },
    confirmingStates)
  c.stepRecords.push({ label: 'I-confirming-entry-states', recordedActual: confirmingStates })
  await shot(c, 'I-模拟相机-shim-确认中入口锁定', { camera: true })

  await waitSuccess(c)
  checkEq(c, 'I-confirm-progress', '延迟确认后最终成功 1/2', '1/2', await progressText(c))
  checkEq(c, 'I-confirm-route-hit', '延迟路由确实命中确认请求（在途可观察）', true, routeHit)
  const resultStates = {
    cameraBtnDisabled: await cameraBtn.isDisabled(),
    cameraBtnVisible: await cameraBtn.isVisible(),
    inputDisabled: await input.isDisabled(),
    continueBtnCount: await c.page.getByRole('button', { name: '扫描下一张', exact: true }).count(),
  }
  checkEq(c, 'I-result-locks-camera', '结果出现后相机入口仍 disabled（结果态）',
    { cameraBtnDisabled: true, cameraBtnVisible: true },
    { cameraBtnDisabled: resultStates.cameraBtnDisabled, cameraBtnVisible: resultStates.cameraBtnVisible })
  c.stepRecords.push({ label: 'I-result-entry-states', recordedActual: resultStates, note: '结果态手输入口按实际记录，不据此判失败' })

  const finalCounts = server.counts()
  checkEq(c, 'I-counts', 'preview=1、confirm=1、lookup=0', { preview: 1, confirm: 1, lookup: 0 }, { preview: finalCounts.previewCalls, confirm: finalCounts.confirmCalls, lookup: finalCounts.lookupCalls })
  const finalSnap = await recordSnapshot(c, 'I-结果态')
  checkEq(c, 'I-gum', '全程 getUserMedia=1（相机仅开启一次）', 1, finalSnap.gumCallCount)
  checkEq(c, 'I-mock-A-used', 'mock 票 A=USED', 'USED', ticketStatus(server.snapshot(), 'A'))
  assertCountsMatchLedger(c)
  assertNoExternal(c)
})

// J. 一次仅一帧（解码取帧审计，lead 2026-12-20 追加必测点）
defineCase({
  id: 'J',
  title: '一次仅一帧（假设备 blank-loop）：动态记录扫描周期 video drawImage / getImageData / 350ms timer，验证单帧串行、无并发/积压',
  mode: 'device',
}, async (c) => {
  await launch(c, { mode: 'device', y4m: 'blank-loop', instrument: true })
  await openAndLogin(c)
  await ensureBanner(c)
  await startCamera(c)

  // 在页面内部原子地取快照：仅在“已完成周期数≥3 且 drawImage=getImageData=timer350”时返回，
  // 避免 Node 侧条件判断与 evaluate 之间刚好跨过下一次 setFrame 造成计数错位。
  const handle = await c.page.waitForFunction(() => {
    const probe = window.__M55_FRAME_PROBE__
    if (!probe) return null
    const count = probe.drawImage.length
    if (count >= 3 && probe.getImageData.length === count && probe.timers.length === count) {
      return JSON.parse(JSON.stringify(probe))
    }
    return null
  }, null, { timeout: 20000, polling: 25 })
  const probe = await handle.jsonValue()
  c.probe = probe
  const analysis = analyzeFrameProbe(probe)
  c.probeAnalysis = analysis

  check(c, 'J-probe-patched', '动态探针已挂接：CanvasRenderingContext2D.drawImage / getImageData / setTimeout',
    Boolean(probe.patched?.drawImagePatched && probe.patched?.getImageDataPatched && probe.patched?.setTimeoutPatched),
    { drawImagePatched: true, getImageDataPatched: true, setTimeoutPatched: true }, probe.patched)
  check(c, 'J-one-per-cycle', '每个解码周期从 video 只取 1 帧：video drawImage 次数 = getImageData 次数 = 350ms timer 次数（≥3 周期）',
    analysis.counts.drawImageFromVideo === analysis.counts.getImageData
      && analysis.counts.drawImageFromVideo === analysis.counts.timer350
      && analysis.counts.completedCycles >= 3
      && analysis.counts.trailingDraws === 0 && analysis.counts.trailingGetImageData === 0 && analysis.counts.trailingTimers === 0,
    '三者计数相等且已完成周期≥3',
    { counts: analysis.counts, issues: analysis.issues })
  check(c, 'J-one-get-after-draw', '每个周期 drawImage 后仅 1 次 getImageData（draw→get 间隔 0~100ms，没有一次抓多帧）',
    analysis.cycles.length >= 3 && analysis.cycles.every((cycle) => cycle.drawToGetMs >= 0 && cycle.drawToGetMs < 100),
    '每个周期 1 次 draw→1 次 getImageData',
    analysis.cycles.map((cycle) => ({ index: cycle.index, drawToGetMs: cycle.drawToGetMs })))
  check(c, 'J-timer-after-decode', '350ms setTimeout 在解码完成（await decodeTicketImage 返回）之后登记：timer 时间 > getImageData 时间',
    analysis.cycles.length >= 3 && analysis.cycles.every((cycle) => cycle.getToTimerMs > 0),
    '每个周期 getToTimerMs > 0',
    analysis.cycles.map((cycle) => ({ index: cycle.index, getToTimerMs: cycle.getToTimerMs })))
  check(c, 'J-serial-no-overlap', '周期严格串行：每一周期的 timer 都早于下一周期的 drawImage，且间隔≥250ms（无并发解码/积压/连拍）',
    analysis.cycles.length >= 3
      && analysis.cycles.slice(0, -1).every((cycle) => cycle.timerToNextDrawMs >= 250)
      && analysis.issues.length === 0,
    'timer→下一 draw 间隔≥250ms，无顺序问题',
    { minTimerToNextDrawMs: analysis.minTimerToNextDrawMs, cycles: analysis.cycles.map((cycle) => ({ index: cycle.index, timerToNextDrawMs: cycle.timerToNextDrawMs })), issues: analysis.issues })
  check(c, 'J-video-frame-source', '取帧来源为 HTMLVideoElement，帧尺寸非零（假设备 480x360 画面）',
    analysis.cycles.length >= 3 && analysis.cycles.every((cycle) => cycle.videoWidth > 0 && cycle.videoHeight > 0),
    'videoWidth>0、videoHeight>0',
    analysis.cycles.map((cycle) => ({ index: cycle.index, videoWidth: cycle.videoWidth, videoHeight: cycle.videoHeight, canvasWidth: cycle.canvasWidth, canvasHeight: cycle.canvasHeight })))
  const scanningAlive = {
    stopScanVisible: await c.page.getByRole('button', { name: '停止扫码', exact: true }).isVisible(),
    previewPanels: await c.page.locator('#preview-title').count(),
    hint: (await bodyText(c)).includes('未识别到二维码'),
  }
  checkEq(c, 'J-scanning-alive', '探针采样期间相机仍在扫码（无码画面，无票面预览）',
    { stopScanVisible: true, previewPanels: 0, hint: true }, scanningAlive)
  await shot(c, 'J-模拟相机-假设备-单帧解码周期审计', { camera: true })

  await c.page.getByRole('button', { name: '停止扫码', exact: true }).click()
  await c.page.getByRole('button', { name: '开启摄像头扫码', exact: true }).waitFor({ timeout: 5000 })
  await c.page.waitForTimeout(400)
  const after = await recordSnapshot(c, 'J-停止后')
  check(c, 'J-stop-release', '审计后手动停止：activeTracks=0、轨道 ended、页面 k track.stop',
    after.activeTracks === 0 && after.tracks.length >= 1 && after.tracks.every((track) => track.readyState === 'ended') && after.pageStopCalls >= 1,
    { activeTracks: 0, allEnded: true, pageStopCalls: '>=1' },
    { activeTracks: after.activeTracks, states: after.tracks.map((track) => track.readyState), pageStopCalls: after.pageStopCalls })
  assertCountsMatchLedger(c)
  assertNoExternal(c)
})

// ---------- 主流程 ----------
async function readBuildMeta() {
  const buildInfo = JSON.parse(stripBom(fs.readFileSync(BUILD_INFO_FILE, 'utf8')))
  const verification = []
  for (const [rel, recorded] of Object.entries(buildInfo.files || {})) {
    const file = path.join(RUN, rel)
    if (!fs.existsSync(file)) {
      verification.push({ file: rel.replace(/\\/g, '/'), recorded, actual: null, match: false })
      continue
    }
    const actual = sha256File(file)
    verification.push({ file: rel.replace(/\\/g, '/'), recorded, actual, match: actual.toUpperCase() === String(recorded).toUpperCase() })
  }
  const sharedHashes = {}
  for (const [label, file] of Object.entries({
    'harness/mock-server.mjs': path.join(RUN, 'harness', 'mock-server.mjs'),
    'fixture/camera-fixture.mjs': path.join(CORE, 'camera-fixture.mjs'),
    'fixture/request-ledger.mjs': path.join(CORE, 'request-ledger.mjs'),
    'fixture/media/manifest.json': path.join(MEDIA, 'manifest.json'),
  })) {
    sharedHashes[label] = fs.existsSync(file) ? sha256File(file) : null
  }
  return { buildInfo, verification, sharedHashes }
}

function stripBom(text) {
  return text.charCodeAt(0) === 0xFEFF ? text.slice(1) : text
}

function readJsonIfExists(file) {
  try { return JSON.parse(stripBom(fs.readFileSync(file, 'utf8'))) } catch { return null }
}

async function main() {
  if (await portInUse(PORT)) {
    const blocked = {
      meta: {
        line: 'qr-mainline',
        port: PORT,
        host: HOST,
        checkedAt: new Date().toISOString(),
        status: 'blocked',
      },
      blocker: `端口 ${HOST}:${PORT} 已被占用；按硬性要求停止，不杀其他进程、不换端口。未启动 mock，未执行任何用例。`,
      cases: [],
      summary: { total: 0, passed: 0, failed: 0, blocked: 0 },
    }
    writeJson(RESULTS_FILE, blocked)
    console.error(blocked.blocker)
    process.exitCode = 2
    return
  }

  try {
    server = await startMockServer({ port: PORT })
  } catch (error) {
    const blocked = {
      meta: { line: 'qr-mainline', port: PORT, host: HOST, checkedAt: new Date().toISOString(), status: 'blocked' },
      blocker: `端口 ${HOST}:${PORT} 启动 mock 失败（可能被占用）：${error?.message || error}。按硬性要求停止，不杀其他进程、不换端口。`,
      cases: [],
      summary: { total: 0, passed: 0, failed: 0, blocked: 0 },
    }
    writeJson(RESULTS_FILE, blocked)
    console.error(blocked.blocker)
    process.exitCode = 2
    return
  }
  prepareOutput()
  const { buildInfo, verification, sharedHashes } = await readBuildMeta()
  const defsToRun = ONLY_CASES ? defs.filter((def) => ONLY_CASES.includes(def.id)) : defs
  const startedAt = new Date().toISOString()
  results = {
    meta: {
      line: 'qr-mainline（浏览器二维码主线支线）',
      outputRoot: path.relative(HERE, OUT_ROOT).replace(/\\/g, '/') || '.',
      batch: BATCH || null,
      commit: buildInfo.commit,
      build: {
        dir: 'run-2be69eb/dist-2be69eb（git archive 2be69eb 独立构建，只读）',
        infoFile: 'run-2be69eb/build-info.json',
        builtAt: buildInfo.builtAt,
        buildNode: buildInfo.node,
        buildNpm: buildInfo.npm,
        buildVite: buildInfo.vite,
        recordedFiles: buildInfo.files,
        verification,
        allRecordedHashesMatch: verification.every((item) => item.match),
      },
      mockOnly: true,
      environment: `仅本机 ${HOST}:${PORT} 的共享 mock-server.mjs + dist-2be69eb 静态站点；未连接任何真实后端/数据库/用户服务；未另开数据库；每个用例 server.resetState() + 全新 profile。`,
      simulatedCameraDeclaration: '本支线所有相机用例均使用模拟相机（假设备=Chromium fake capture device + Y4M；受控 shim=canvas.captureStream 合成流），只验证页面/接口逻辑，不代表真实手机亮码，不算 T10；真实 T10 由用户稍后现场验。',
      simulatedCamera: {
        modes: MODE_LABEL,
        note: '所有相机截图注入固定测试角标 #m55-sim-banner，文件名含「模拟相机」。',
      },
      sharedFixtureHashes: sharedHashes,
      port: PORT,
      node: process.version,
      platform: `${process.platform} ${process.arch}`,
      startedAt,
      casesRequested: defsToRun.map((def) => def.id),
    },
    cases: [],
    summary: { total: 0, passed: 0, failed: 0, blocked: 0 },
  }
  console.log(`M5.5 qr-mainline 开始：port=${PORT} cases=${defsToRun.map((def) => def.id).join(',')}`)

  let stopReason = null
  for (const def of defsToRun) {
    if (stopReason) {
      results.cases.push({
        id: def.id,
        title: def.title,
        mode: def.mode || null,
        modeLabel: (def.camera !== undefined ? def.camera : Boolean(def.mode)) ? MODE_LABEL[def.mode] : '未启用摄像头',
        simulatedCamera: def.camera !== undefined ? def.camera : Boolean(def.mode),
        status: 'blocked', blockedReason: stopReason, assertions: [], screenshots: [], counts: null,
      })
      continue
    }
    const c = await executeCase(def)
    const caseResult = caseForResults(c)
    results.cases.push(caseResult)
    console.log(`[${c.id}] => ${c.status} (${c.assertions.filter((item) => item.pass).length}/${c.assertions.length} 断言通过, ${c.durationMs} ms)`)
    if (c.status === 'failed') {
      stopReason = `用例 ${c.id} 失败，按硬性要求停止后续互相依赖的写作用例（未继续执行）`
      console.error(`STOP LINE: ${stopReason}`)
    }
  }

  const allBrowsers = results.cases.flatMap((item) => item.runtimes || [])
  const browserVersions = [...new Set(allBrowsers.map((item) => item.browserVersion).filter(Boolean))]
  const playwrightCoreDirs = [...new Set(allBrowsers.map((item) => item.playwrightCore).filter(Boolean))]
  const playwrightVersions = playwrightCoreDirs.map((dir) => readJsonIfExists(path.join(dir, 'package.json'))?.version || null).filter(Boolean)
  const zxingPkg = readJsonIfExists(path.join(RUN, 'source', 'admin-web', 'node_modules', 'zxing-wasm', 'package.json'))
  results.meta.browsers = {
    versions: browserVersions,
    chromePath: [...new Set(allBrowsers.map((item) => item.chromePath).filter(Boolean))],
    playwrightCore: { dirs: playwrightCoreDirs, versions: playwrightVersions },
    zxingWasm: zxingPkg ? { version: zxingPkg.version } : null,
    profileCount: allBrowsers.length,
    profileIds: allBrowsers.map((item) => item.profileId),
  }
  results.meta.endedAt = new Date().toISOString()
  results.meta.simulatedCameraPolicy = '模拟相机 ≠ 真机：不覆盖真实手机亮码、真实摄像头权限/对焦/反光，不算 T10。'
  results.summary.total = results.cases.length
  results.summary.passed = results.cases.filter((item) => item.status === 'passed').length
  results.summary.failed = results.cases.filter((item) => item.status === 'failed').length
  results.summary.blocked = results.cases.filter((item) => item.status === 'blocked').length
  results.summary.assertionsTotal = results.cases.reduce((sum, item) => sum + (item.assertions?.length || 0), 0)
  results.summary.assertionsPassed = results.cases.reduce((sum, item) => sum + (item.assertions || []).filter((a) => a.pass).length, 0)
  results.summary.assertionsFailed = results.cases.reduce((sum, item) => sum + (item.assertions || []).filter((a) => !a.pass).length, 0)
  results.summary.failedCases = results.cases.filter((item) => item.status === 'failed').map((item) => item.id)
  results.summary.blockedCases = results.cases.filter((item) => item.status === 'blocked').map((item) => item.id)
  writeJson(RESULTS_FILE, results)

  console.log('\n===== 汇总 =====')
  for (const item of results.cases) {
    const passed = (item.assertions || []).filter((a) => a.pass).length
    console.log(`${item.id.padEnd(2)} ${item.status.padEnd(7)} ${passed}/${item.assertions?.length || 0} 断言  ${item.title}`)
  }
  console.log(`通过用例 ${results.summary.passed} / 失败 ${results.summary.failed} / 阻塞 ${results.summary.blocked}；断言 ${results.summary.assertionsPassed}/${results.summary.assertionsTotal}`)
  console.log(`results: ${RESULTS_FILE}`)
  if (results.summary.failed > 0) process.exitCode = 1
}

try {
  await main()
} finally {
  try { await server?.close() } catch { /* ignore */ }
}
