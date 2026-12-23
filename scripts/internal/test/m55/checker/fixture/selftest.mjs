// M5.5 核销台验收 · 夹具自检
// 只启动自己的临时回环静态页和夹具浏览器，不连业务后端、不碰数据库、不打开物理摄像头。
// 结果写入 fixture/selftest/，用于证明夹具本身可用，不代表核销台验收通过。

import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import { once } from 'node:events'
import { fileURLToPath } from 'node:url'
import {
  launchCameraFixture, resolveReaderModule, fixtureSnapshot, fixtureSetFrame,
  fixtureSetBehavior, fixtureRevokePermission, fixtureSetVisibility,
  resolveChromeExecutable, browserVersionOf,
} from './camera-fixture.mjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const MEDIA = path.join(HERE, 'media')
const OUT = path.join(HERE, 'selftest')
const PROBE_HTML = fs.readFileSync(path.join(HERE, 'probe.html'), 'utf8')
const MANIFEST = JSON.parse(fs.readFileSync(path.join(MEDIA, 'manifest.json'), 'utf8'))

const reader = await resolveReaderModule()
const wasm = fs.readFileSync(path.resolve(HERE, '..', '..', '..', '..', '..', '..', 'admin-web', 'public', 'zxing', 'zxing_reader.wasm'))
reader.prepareZXingModule({ overrides: { wasmBinary: wasm } })

function dataUrlToBuffer(dataUrl) {
  return Buffer.from(String(dataUrl).split(',')[1] || '', 'base64')
}

async function decodeQr(dataUrl) {
  const buffer = dataUrlToBuffer(dataUrl)
  const results = await reader.readBarcodes(new Uint8Array(buffer), {
    formats: ['QRCode'], tryHarder: true, maxNumberOfSymbols: 8, textMode: 'Plain',
  })
  return results.filter((item) => item.isValid).map((item) => String(item.text).trim()).filter(Boolean)
}

function imageFile(name) {
  return path.join(MEDIA, 'png', `${name}.png`)
}

function videoFile(name) {
  return path.join(MEDIA, `${name}.y4m`)
}

function trackSummary(snapshot) {
  return {
    gumCallCount: snapshot.gumCallCount,
    activeTracks: snapshot.activeTracks,
    liveVideoTracks: snapshot.liveVideoTracks,
    trackStopCalls: snapshot.trackStopCalls,
    pageStopCalls: snapshot.pageStopCalls,
    fixtureStopCalls: snapshot.fixtureStopCalls,
    tracks: snapshot.tracks.map((track) => ({
      kind: track.kind, source: track.source, readyState: track.readyState,
      stopCalls: track.stopCalls, pageStopCalls: track.pageStopCalls,
      fixtureStopCalls: track.fixtureStopCalls, endedEvents: track.endedEvents,
    })),
    calls: snapshot.gumCalls.map((call) => ({ seq: call.seq, result: call.result, error: call.error?.name || null, mode: call.mode })),
    lastError: snapshot.lastError,
    simulated: snapshot.simulated,
    fixtureMode: snapshot.meta?.mode,
    simulatedCamera: snapshot.meta?.simulatedCamera,
  }
}

function check(condition, message) {
  if (!condition) throw new Error(message)
}

async function main() {
  fs.mkdirSync(OUT, { recursive: true })
  const server = http.createServer((request, response) => {
    if (request.url === '/probe' || request.url === '/probe.html') {
      response.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' })
      response.end(PROBE_HTML)
      return
    }
    response.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' })
    response.end('not found')
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const port = server.address().port
  const origin = `http://127.0.0.1:${port}`
  const startedAt = new Date().toISOString()
  const chromePath = resolveChromeExecutable()
  const summary = {
    title: 'M5.5 核销台验收夹具自检（不是业务验收）',
    simulatedCamera: true,
    note: 'Chromium 假设备 + Y4M 与 canvas.captureStream 受控 shim 均为模拟相机；未打开物理摄像头，未连接业务后端或数据库。',
    startedAt,
    origin,
    browser: { path: chromePath, version: browserVersionOf(chromePath) },
    cases: [],
    passed: 0,
    failed: 0,
    errors: [],
  }

  async function record(name, body) {
    const started = Date.now()
    try {
      const detail = await body()
      summary.cases.push({ name, status: 'passed', durationMs: Date.now() - started, ...detail })
      summary.passed += 1
      console.log(`PASS ${name}`)
    } catch (error) {
      summary.cases.push({ name, status: 'failed', durationMs: Date.now() - started, error: String(error?.stack || error) })
      summary.failed += 1
      console.error(`FAIL ${name}: ${error?.message || error}`)
    }
  }

  // ---------- 1. 真实 chromium 假相机：识别画面、权限、track.stop ----------
  const deviceVideos = [
    { name: 'blank-loop', expect: [] },
    { name: 'valid-a-loop', expect: [MANIFEST.ticketCodes.A] },
    { name: 'multi-ab-loop', expect: [MANIFEST.ticketCodes.A, MANIFEST.ticketCodes.B] },
    { name: 'multi-aa-loop', expect: [MANIFEST.ticketCodes.A, MANIFEST.ticketCodes.A] },
    { name: 'non-ticket-loop', expect: [MANIFEST.nonTicketText] },
  ]

  let currentDevice = null
  for (const item of deviceVideos) {
    await record(`device/${item.name}`, async () => {
      currentDevice = await launchCameraFixture({
        mode: 'device', y4mPath: videoFile(item.name), permission: 'granted', origin,
        profileId: 'selftest-device', headless: true,
      })
      const { page, meta, close } = currentDevice
      await page.goto(`${origin}/probe`, { waitUntil: 'domcontentloaded' })
      await page.waitForFunction(() => Boolean(window.__M55_CAMERA_FIXTURE__))
      const before = trackSummary(await fixtureSnapshot(page))
      check(before.fixtureMode === 'device' && before.simulated && before.simulatedCamera, '模拟相机标记缺失')
      const opened = await page.evaluate(() => window.probe.open())
      if (!opened.ok) throw new Error(`device 模式打开失败：${JSON.stringify(opened.error)}`)
      const live = await fixtureSnapshot(page)
      const permissionState = await page.evaluate(() => window.probe.permissionState())
      const captured = await page.evaluate(() => window.probe.capture(450))
      const decoded = await decodeQr(captured)
      const screenshotRel = `device-${item.name}.png`
      fs.writeFileSync(path.join(OUT, screenshotRel), dataUrlToBuffer(captured))
      const expectedSorted = [...item.expect].sort()
      const decodedSorted = [...decoded].sort()
      check(JSON.stringify(decodedSorted) === JSON.stringify(expectedSorted), `解码不符：期望 ${JSON.stringify(expectedSorted)}，实际 ${JSON.stringify(decodedSorted)}`)
      check(live.activeTracks === 1 && live.liveVideoTracks === 1, `应有一条活跃视频轨，实际 ${live.activeTracks}`)
      check(live.gumCallCount === 1, `getUserMedia 应调用 1 次，实际 ${live.gumCallCount}`)
      const stoppedCount = await page.evaluate(() => window.probe.stop())
      await page.waitForTimeout(180)
      const afterStop = await fixtureSnapshot(page)
      check(stoppedCount === 1, `probe.stop 应停止 1 条轨道，实际 ${stoppedCount}`)
      check(afterStop.activeTracks === 0, `stop 后仍有 ${afterStop.activeTracks} 条活跃轨`)
      check(afterStop.pageStopCalls >= 1, '没有记录到页面调用的 track.stop')
      check(afterStop.tracks.every((track) => track.readyState === 'ended'), 'stop 后轨道不全是 ended')
      const after = trackSummary(afterStop)
      await close()
      currentDevice = null
      return {
        mode: 'device', simulatedCamera: true, video: item.name, y4m: path.relative(MEDIA, videoFile(item.name)).replace(/\\/g, '/'),
        expectedTexts: expectedSorted, decodedTexts: decodedSorted, permissionState,
        capturedImage: screenshotRel, metadata: { ...meta, y4m: item.name + '.y4m' },
        gum: { before, open: trackSummary(live), afterStop: after },
      }
    })
    if (currentDevice) { try { await currentDevice.close() } catch { /* ignore */ } currentDevice = null }
  }

  // ---------- 2. 真实 chromium 权限拒绝（不带 fake-ui） ----------
  await record('device/permission-denied', async () => {
    const fixture = await launchCameraFixture({
      mode: 'device', y4mPath: videoFile('valid-a-loop'), permission: 'denied', origin,
      profileId: 'selftest-device', headless: true,
    })
    try {
      const { page, close } = fixture
      await page.goto(`${origin}/probe`, { waitUntil: 'domcontentloaded' })
      await page.waitForFunction(() => Boolean(window.__M55_CAMERA_FIXTURE__))
      const permissionState = await page.evaluate(() => window.probe.permissionState())
      const opened = await page.evaluate(() => window.probe.open())
      const snapshot = await fixtureSnapshot(page)
      check(!opened.ok, '权限被拒绝时 getUserMedia 不应成功')
      check(opened.error.name === 'NotAllowedError', `期望 NotAllowedError，实际 ${opened.error.name}`)
      check(permissionState === 'denied', `浏览器权限应为 denied，实际 ${permissionState}`)
      check(snapshot.gumCallCount === 1 && snapshot.activeTracks === 0, '拒绝后不应产生轨道')
      return {
        mode: 'device', simulatedCamera: true, permissionState, opened,
        gum: trackSummary(snapshot),
      }
    } finally { await fixture.close() }
  })

  // ---------- 2b. 关闭页面：pagehide 中页面调用 stop，Playwright 侧仍能收到事件 ----------
  await record('device/page-close-stop-events', async () => {
    const fixture = await launchCameraFixture({
      mode: 'device', y4mPath: videoFile('valid-a-loop'), permission: 'granted', origin,
      profileId: 'selftest-device', headless: true,
    })
    try {
      const { page, close } = fixture
      await page.goto(`${origin}/probe`, { waitUntil: 'domcontentloaded' })
      await page.waitForFunction(() => Boolean(window.__M55_CAMERA_FIXTURE__))
      const opened = await page.evaluate(() => window.probe.open())
      check(opened.ok, `关闭用例前打开失败：${JSON.stringify(opened.error)}`)
      const beforeClose = trackSummary(await fixtureSnapshot(page))
      await page.close({ runBeforeUnload: true })
      await new Promise((resolve) => setTimeout(resolve, 250))
      const events = fixture.getEvents()
      const stops = events.filter((event) => event.type === 'track:stop')
      check(stops.length >= 1, `关闭页面后未收到 track:stop 事件：${JSON.stringify(events.map((event) => event.type))}`)
      check(stops.every((event) => event.by === 'page'), '关闭页面释放应记在页面名下')
      check(stops.every((event) => event.readyState === 'ended'), '关闭页面后轨道应为 ended')
      await close()
      return { mode: 'device', simulatedCamera: true, beforeClose, afterClose: { events } }
    } catch (error) {
      try { await fixture.close() } catch { /* ignore */ }
      throw error
    }
  })

  // ---------- 2c. 切页：headless 中真实标签切换不改 hidden，夹具受控覆盖并派发事件 ----------
  await record('shim/visibility-override', async () => {
    const fixture = await launchCameraFixture({
      mode: 'shim', permission: 'prompt', profileId: 'selftest-shim', headless: true,
      shim: { behavior: 'grant', permissionState: 'prompt' },
    })
    try {
      const { page, close } = fixture
      await page.goto(`${origin}/probe`, { waitUntil: 'domcontentloaded' })
      await page.waitForFunction(() => Boolean(window.__M55_CAMERA_FIXTURE__))
      await fixtureSetFrame(page, imageFile('valid-a'))
      const opened = await page.evaluate(() => window.probe.open())
      check(opened.ok, '切页用例前打开失败')
      const before = await fixtureSnapshot(page)
      await fixtureSetVisibility(page, 'hidden')
      const hiddenState = await page.evaluate(() => ({ hidden: document.hidden, state: document.visibilityState }))
      const hidden = await fixtureSnapshot(page)
      await fixtureSetVisibility(page, 'visible')
      const visible = await fixtureSnapshot(page)
      check(before.visibilityState === 'visible' && before.visibilitySimulated === false, '初始可见状态不符')
      check(hiddenState.hidden === true && hiddenState.state === 'hidden', '切页模拟后 document.hidden/visibilityState 未变')
      check(hidden.visibilitySimulated === true && visible.visibilityState === 'visible', '切页模拟标记或恢复可见失败')
      check(hidden.gumCallCount === 1 && visible.gumCallCount === 1, '切页模拟不应自行调用 getUserMedia')
      await close()
      return {
        mode: 'shim', simulatedCamera: true, before: { visibilityState: before.visibilityState, simulated: before.visibilitySimulated },
        hidden: { ...hiddenState, simulated: hidden.visibilitySimulated, gumCallCount: hidden.gumCallCount, activeTracks: hidden.activeTracks },
        visible: { visibilityState: visible.visibilityState, simulated: visible.visibilitySimulated, gumCallCount: visible.gumCallCount, activeTracks: visible.activeTracks },
        events: fixture.getEvents().filter((event) => event.type === 'visibility'),
        note: '切页为 Visibility API 受控模拟，只证明页面生命周期逻辑；真实标签页切换与系统级权限撤回留现场或后续补证。',
      }
    } finally { await fixture.close() }
  })

  // ---------- 3. shim：无设备/占用/晚到授权/换码/撤回/重开 ----------
  await record('shim/errors-late-grant-switch-revoke', async () => {
    const fixture = await launchCameraFixture({
      mode: 'shim', permission: 'prompt', profileId: 'selftest-shim', headless: true,
      shim: { behavior: 'notFound', delayMs: 0, permissionState: 'prompt' },
    })
    try {
      const { page, close } = fixture
      await page.goto(`${origin}/probe`, { waitUntil: 'domcontentloaded' })
      await page.waitForFunction(() => Boolean(window.__M55_CAMERA_FIXTURE__))
      await fixtureSetFrame(page, imageFile('valid-a'))

      // 无设备
      let opened = await page.evaluate(() => window.probe.open())
      check(!opened.ok && opened.error.name === 'NotFoundError', `无设备应抛 NotFoundError，实际 ${JSON.stringify(opened)}`)
      const afterNotFound = trackSummary(await fixtureSnapshot(page))

      // 占用
      await fixtureSetBehavior(page, 'notReadable')
      opened = await page.evaluate(() => window.probe.open())
      check(!opened.ok && opened.error.name === 'NotReadableError', `占用应抛 NotReadableError，实际 ${JSON.stringify(opened)}`)
      const afterBusy = trackSummary(await fixtureSnapshot(page))

      // 晚到授权：先 pending，后 resolve
      await fixtureSetBehavior(page, 'lateGrant', 650)
      await page.evaluate(() => window.probe.beginOpen())
      await page.waitForTimeout(120)
      const pending = await fixtureSnapshot(page)
      check(pending.gumCallCount === 3 && pending.gumCalls[2].result === 'pending', '晚到授权应在查询时仍为 pending')
      check(pending.activeTracks === 0, '晚到授权未到时应没有轨道')
      opened = await page.evaluate(() => window.probe.awaitOpen())
      check(opened.ok, `晚到授权最终应成功：${JSON.stringify(opened.error)}`)
      const granted = await fixtureSnapshot(page)
      check(granted.activeTracks === 1 && granted.gumCalls[2].result === 'resolved', '晚到授权后应有一条活跃轨道')
      const currentPermission = await page.evaluate(() => window.probe.permissionState())
      check(currentPermission === 'granted', `shim 授权后权限状态应为 granted，实际 ${currentPermission}`)

      // 动态切画面：A → B，同一轨道不必重开
      const frameA = await decodeQr(await page.evaluate(() => window.probe.capture(420)))
      check(JSON.stringify(frameA) === JSON.stringify([MANIFEST.ticketCodes.A]), `初始画面应为 A，实际 ${JSON.stringify(frameA)}`)
      await fixtureSetFrame(page, imageFile('valid-b'))
      const frameB = await decodeQr(await page.evaluate(() => window.probe.capture(450)))
      check(JSON.stringify(frameB) === JSON.stringify([MANIFEST.ticketCodes.B]), `切换后画面应为 B，实际 ${JSON.stringify(frameB)}`)
      const afterSwitch = await fixtureSnapshot(page)
      check(afterSwitch.gumCallCount === 3 && afterSwitch.activeTracks === 1, '切画面不应重新调用 getUserMedia')

      // 页面主动停止
      const stopped = await page.evaluate(() => window.probe.stop())
      await page.waitForTimeout(150)
      const afterPageStop = await fixtureSnapshot(page)
      check(stopped === 1 && afterPageStop.activeTracks === 0, '页面 stop 后应无活跃轨')
      check(afterPageStop.pageStopCalls === 1 && afterPageStop.fixtureStopCalls === 0, '页面主动 stop 应单独计数')

      // 再开一条流，由夹具模拟“权限撤回”：轨道应 ended，且 stop 记在夹具而不是页面
      await fixtureSetBehavior(page, 'grant')
      opened = await page.evaluate(() => window.probe.open())
      check(opened.ok, '重开模拟相机应成功')
      const reopened = await fixtureSnapshot(page)
      check(reopened.gumCallCount === 4 && reopened.activeTracks === 1 && reopened.pageStopCalls === 1, '重开后计数不符')
      await page.evaluate(() => window.probe.watchEnded())
      const afterRevokeRaw = await fixtureRevokePermission(page)
      await page.waitForTimeout(150)
      const afterRevoke = await fixtureSnapshot(page)
      const probeEnded = await page.evaluate(() => window.probe.endedCount())
      check(probeEnded >= 1, `夹具撤回权限应向页面派发 ended 事件，实际 ${probeEnded}`)
      check(afterRevoke.activeTracks === 0, '撤回后应无活跃轨')
      check(afterRevoke.fixtureStopCalls >= 1, '撤回应记录夹具停止轨道')
      check(afterRevoke.pageStopCalls === 1, '撤回不应被误记为页面 stop')
      check(afterRevoke.tracks.every((track) => track.readyState === 'ended'), '撤回后轨道应 ended')
      check(afterRevoke.shim.permissionState === 'denied', '撤回后 shim 权限应为 denied')
      const afterRevokePermission = await page.evaluate(() => window.probe.permissionState())
      opened = await page.evaluate(() => window.probe.open())
      check(!opened.ok && opened.error.name === 'NotAllowedError', `撤回后重开应 NotAllowedError，实际 ${JSON.stringify(opened)}`)

      const finalSnapshot = await fixtureSnapshot(page)
      check(finalSnapshot.gumCallCount === 5, `撤回后重开应再计一次 getUserMedia（期望 5），实际 ${finalSnapshot.gumCallCount}`)
      return {
        mode: 'shim', simulatedCamera: true,
        afterNotFound, afterBusy,
        lateGrant: { pending: trackSummary(pending), granted: trackSummary(granted) },
        switchedFrames: { first: frameA, second: frameB, gumCallsAfterSwitch: afterSwitch.gumCallCount },
        afterPageStop: trackSummary(afterPageStop),
        afterRevoke: { ...trackSummary(afterRevokeRaw), pageStopCalls: afterRevoke.pageStopCalls, fixtureStopCalls: afterRevoke.fixtureStopCalls, permissionState: afterRevokePermission, endedEventsSeenByProbe: probeEnded },
        reopenAfterRevoke: opened,
        note: '无设备、占用、晚到授权、权限撤回由 canvas.captureStream shim 模拟，只证明页面逻辑；不代表真实浏览器权限/硬件行为。',
      }
    } finally { await fixture.close() }
  })

  // 全部结束才关闭临时静态服务器；主动断开 keep-alive，避免 Node 等残留连接。
  server.closeAllConnections?.()
  await new Promise((resolve) => server.close(resolve))
  summary.finishedAt = new Date().toISOString()
  summary.trackStopEvidence = {
    meaning: 'stopCalls = 轨道 stop() 调用总数；pageStopCalls 为页面/应用发起，fixtureStopCalls 为夹具模拟权限撤回时发起。readyState=ended 才算真正结束。',
    deviceChecks: '每个 device 用例在 stop 前后各拍一次 snapshot，断言 activeTracks=0、所有轨 ended、pageStopCalls>=1。',
  }
  fs.writeFileSync(path.join(OUT, 'selftest-results.json'), JSON.stringify(summary, null, 2), 'utf8')
  console.log(`\n夹具自检：${summary.passed} 通过，${summary.failed} 失败。结果 ${path.join(OUT, 'selftest-results.json')}`)
  if (summary.failed > 0) process.exitCode = 1
}

main().catch((error) => {
  console.error(error)
  process.exitCode = 1
})
