// M5.5 核销台验收 · Chromium/Playwright 模拟相机夹具
// 只测试，不进入正式业务源码。所有页内注入统一标记 simulated: true。
//
// 两种模式：
//   device —— Chromium 假采集设备（--use-fake-device-for-media-stream + Y4M 文件）。
//             走真实 getUserMedia / 浏览器权限 / MediaStreamTrack；不打开物理摄像头。
//   shim   —— 页内 canvas.captureStream 合成 MediaStream，可切画面、制造无设备、
//             占用、权限拒绝、晚到授权和撤回。只证明页面逻辑，不证明硬件或浏览器权限。
//
// 关键证据都由页内挂接记录，不读 DOM selector：
//   window.__M55_CAMERA_FIXTURE__.snapshot()

import fs from 'node:fs'
import path from 'node:path'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const require = createRequire(import.meta.url)

export const DEFAULT_REPO = process.env.TICKET_REPO
  || path.resolve(HERE, '..', '..', '..', '..', '..', '..')
export const FIXTURE_ROOT = path.resolve(HERE, '..')

function fileExists(file) {
  try { return fs.statSync(file).isFile() } catch { return false }
}

export function resolvePlaywrightCoreDir() {
  const candidates = [
    process.env.M55_PLAYWRIGHT_CORE,
    'C:/AboutPATH/node_global/node_modules/@playwright/cli/node_modules/playwright-core',
    path.join(process.env.APPDATA || '', 'npm', 'node_modules', '@playwright', 'cli', 'node_modules', 'playwright-core'),
  ].filter(Boolean)
  for (const candidate of candidates) {
    if (fs.existsSync(path.join(candidate, 'package.json'))) return candidate
  }
  throw new Error('未找到全局 playwright-core；可用 M55_PLAYWRIGHT_CORE 指向 playwright-core 目录。')
}

export function resolvePlaywrightCore() {
  return require(resolvePlaywrightCoreDir())
}

export function resolveChromeExecutable() {
  const explicit = [process.env.M55_CHROME, process.env.CHROME_PATH].filter(Boolean)
  for (const file of explicit) { if (fileExists(file)) return file }
  const roots = [
    process.env.PLAYWRIGHT_BROWSERS_PATH,
    path.join(process.env.LOCALAPPDATA || '', 'ms-playwright'),
  ].filter(Boolean)
  const builds = []
  for (const root of roots) {
    if (!fs.existsSync(root)) continue
    for (const name of fs.readdirSync(root)) {
      if (!/^chromium-\d+$/.test(name)) continue
      for (const rel of ['chrome-win64/chrome.exe', 'chrome-win/chrome.exe']) {
        const file = path.join(root, name, rel)
        if (fileExists(file)) builds.push({ file, build: Number(name.split('-')[1]) })
      }
    }
  }
  builds.sort((a, b) => b.build - a.build)
  if (builds.length) return builds[0].file
  throw new Error('未找到 Chromium 可执行文件；可用 M55_CHROME 指向 chrome.exe。')
}

export function resolveWriterModule() {
  const moduleFile = path.join(DEFAULT_REPO, 'admin-web', 'node_modules', 'zxing-wasm', 'dist', 'es', 'writer', 'index.js')
  if (!fileExists(moduleFile)) throw new Error(`未找到复用依赖 zxing-wasm：${moduleFile}`)
  return import(new URL(`file:///${moduleFile.replace(/\\/g, '/')}`).href)
}

export function resolveReaderModule() {
  const moduleFile = path.join(DEFAULT_REPO, 'admin-web', 'node_modules', 'zxing-wasm', 'dist', 'es', 'reader', 'index.js')
  if (!fileExists(moduleFile)) throw new Error(`未找到复用依赖 zxing-wasm：${moduleFile}`)
  return import(new URL(`file:///${moduleFile.replace(/\\/g, '/')}`).href)
}

export function browserVersionOf(file) {
  try {
    const { execFileSync } = require('node:child_process')
    return execFileSync('powershell.exe', [
      '-NoProfile', '-Command',
      `(Get-Item -LiteralPath '${file.replace(/'/g, "''")}').VersionInfo.ProductVersion`,
    ], { encoding: 'utf8', windowsHide: true }).trim()
  } catch { return '' }
}

const BASE_ARGS = [
  '--no-first-run',
  '--no-default-browser-check',
  '--disable-extensions',
  '--disable-sync',
  '--disable-component-update',
  '--disable-background-networking',
  '--disable-features=Translate,MediaRouter,OptimizationHints',
  '--autoplay-policy=no-user-gesture-required',
]

/**
 * 页内挂接。只能引用参数 config，不能引用模块外层变量。
 * 由 context.addInitScript 注入到每一次导航。
 */
function installCameraFixture(config) {
  'use strict'
  const state = {
    gumCalls: [],
    enumerateCalls: [],
    tracks: [],
    streams: [],
    controlOps: [],
    seq: 0,
    stoppingByFixture: false,
    unavailable: false,
    lastError: null,
    visibility: 'visible',
  }
  const shimState = {
    behavior: config.shim?.behavior || 'grant',
    delayMs: Number(config.shim?.delayMs || 0),
    denied: false,
    permissionState: config.shim?.permissionState || 'prompt',
    frameLabel: '',
    frameSetCount: 0,
    canvasStreams: 0,
  }
  const md = navigator.mediaDevices
  if (!md) {
    state.unavailable = true
    window.__M55_CAMERA_FIXTURE__ = {
      meta: { ...config, unavailable: true },
      snapshot: () => JSON.parse(JSON.stringify({
        meta: config,
        simulated: true,
        unavailable: true,
        secureContext: window.isSecureContext,
        gumCallCount: 0,
        gumCalls: [],
        trackStopCalls: 0,
        pageStopCalls: 0,
        fixtureStopCalls: 0,
        activeTracks: 0,
        liveVideoTracks: 0,
        tracks: [],
        streams: [],
        shim: { ...shimState },
      })),
      control: {},
    }
    return
  }

  const nativeGum = typeof md.getUserMedia === 'function' ? md.getUserMedia.bind(md) : null
  const nativeEnumerate = typeof md.enumerateDevices === 'function' ? md.enumerateDevices.bind(md) : null

  // Node 侧事件中继：页面关闭/跳走后 snapshot 不可读，仍可在 Playwright 侧核对
  // getUserMedia、track.stop、ended 的真实调用顺序。
  function relay(event) {
    try {
      if (typeof window.__m55FixtureEmit === 'function') {
        const pending = window.__m55FixtureEmit({ ...event, pageAt: Date.now() })
        if (pending && typeof pending.catch === 'function') pending.catch(() => {})
      }
    } catch { /* 页面正在卸载时绑定可能已不可用 */ }
  }

  function describeError(error) {
    return { name: error?.name || 'Error', message: error?.message || String(error) }
  }

  function permissionListeners() { return state.permissionListeners || (state.permissionListeners = new Set()) }
  function setShimPermission(next) {
    if (shimState.permissionState === next) return
    shimState.permissionState = next
    for (const listener of [...permissionListeners()]) {
      try { listener.call(permissionStatus, { type: 'change' }) } catch { /* fixture listener */ }
    }
    if (typeof permissionStatus.onchange === 'function') {
      try { permissionStatus.onchange.call(permissionStatus, { type: 'change' }) } catch { /* fixture listener */ }
    }
  }
  const permissionStatus = {
    get state() { return shimState.permissionState },
    onchange: null,
    addEventListener(type, listener) { if (type === 'change' && typeof listener === 'function') permissionListeners().add(listener) },
    removeEventListener(type, listener) { if (type === 'change') permissionListeners().delete(listener) },
    dispatchEvent(event) {
      for (const listener of [...permissionListeners()]) listener.call(permissionStatus, event)
      return true
    },
  }

  if (config.mode === 'shim' && navigator.permissions && typeof navigator.permissions.query === 'function') {
    const nativeQuery = navigator.permissions.query.bind(navigator.permissions)
    navigator.permissions.query = (descriptor) => {
      if (descriptor && descriptor.name === 'camera') return Promise.resolve(permissionStatus)
      return nativeQuery(descriptor)
    }
  }

  function registerTrack(track, source, cleanup) {
    const record = {
      id: track.id,
      kind: track.kind,
      label: track.label || '',
      source,
      createdAt: Date.now(),
      stopCalls: 0,
      pageStopCalls: 0,
      fixtureStopCalls: 0,
      endedEvents: 0,
      stopAt: null,
      track,
    }
    track.addEventListener('ended', () => {
      record.endedEvents += 1
      relay({ type: 'track:ended', trackId: record.id, kind: record.kind, readyState: track.readyState })
    })
    relay({ type: 'track:created', trackId: record.id, kind: record.kind, source, label: record.label })
    try {
      const nativeStop = track.stop.bind(track)
      track.stop = function patchedStop() {
        record.stopCalls += 1
        const by = state.stoppingByFixture ? 'fixture' : 'page'
        if (state.stoppingByFixture) record.fixtureStopCalls += 1
        else record.pageStopCalls += 1
        if (record.stopAt === null) record.stopAt = Date.now()
        try {
          return nativeStop()
        } finally {
          if (typeof cleanup === 'function' && track.readyState === 'ended') {
            try { cleanup() } catch { /* fixture cleanup */ }
          }
          relay({
            type: 'track:stop', trackId: record.id, kind: record.kind, source, by,
            stopCalls: record.stopCalls, readyState: track.readyState, stopAt: record.stopAt,
          })
        }
      }
    } catch (error) {
      record.patchError = describeError(error)
    }
    state.tracks.push(record)
    return record
  }

  function registerStream(stream, source, cleanup) {
    const record = {
      id: stream.id,
      source,
      createdAt: Date.now(),
      active: stream.active,
      tracks: [],
    }
    for (const track of stream.getTracks()) record.tracks.push(registerTrack(track, source, cleanup))
    state.streams.push(record)
    relay({ type: 'stream:created', streamId: record.id, source, trackIds: record.tracks.map((item) => item.id) })
    return record
  }

  function constraintsSummary(constraints) {
    try { return JSON.parse(JSON.stringify(constraints || null)) } catch { return { unserializable: true } }
  }

  function beginCall(constraints, mode) {
    const entry = {
      seq: ++state.seq,
      at: Date.now(),
      origin: location.origin,
      mode,
      constraints: constraintsSummary(constraints),
      result: 'pending',
    }
    state.gumCalls.push(entry)
    relay({ type: 'getUserMedia:call', seq: entry.seq, at: entry.at, origin: entry.origin, mode, constraints: entry.constraints })
    return entry
  }

  function failCall(entry, error) {
    const described = describeError(error)
    entry.result = 'rejected'
    entry.error = described
    state.lastError = { ...described, at: Date.now() }
    relay({ type: 'getUserMedia:result', seq: entry.seq, result: 'rejected', error: described })
    throw error
  }

  function nameError(name, message) {
    return new DOMException(message, name)
  }

  // ---------- shim：canvas.captureStream 合成相机 ----------
  const frame = { image: null, dataUrl: '' }
  function drawFrame(canvas) {
    const context = canvas.getContext('2d')
    if (!context) return
    context.fillStyle = '#111820'
    context.fillRect(0, 0, canvas.width, canvas.height)
    const image = frame.image
    if (image && image.complete && image.naturalWidth > 0) {
      const scale = Math.min(canvas.width / image.naturalWidth, canvas.height / image.naturalHeight)
      const width = Math.max(1, Math.floor(image.naturalWidth * scale))
      const height = Math.max(1, Math.floor(image.naturalHeight * scale))
      context.imageSmoothingEnabled = true
      context.drawImage(image, Math.floor((canvas.width - width) / 2), Math.floor((canvas.height - height) / 2), width, height)
    } else {
      context.fillStyle = '#e8eef2'
      context.font = '20px sans-serif'
      context.textAlign = 'center'
      context.fillText('M5.5 模拟相机（未设置画面）', canvas.width / 2, canvas.height / 2)
    }
  }

  function setFrame(dataUrl) {
    return new Promise((resolve, reject) => {
      if (typeof dataUrl !== 'string' || !dataUrl.startsWith('data:image/')) {
        reject(new Error('setFrame 需要图片 data URL'))
        return
      }
      const image = new Image()
      image.onload = () => {
        frame.image = image
        frame.dataUrl = dataUrl
        shimState.frameSetCount += 1
        shimState.frameLabel = `${image.naturalWidth}x${image.naturalHeight}`
        state.controlOps.push({ op: 'setFrame', at: Date.now(), size: shimState.frameLabel })
        relay({ type: 'frame:set', size: shimState.frameLabel, frameSetCount: shimState.frameSetCount })
        resolve({ width: image.naturalWidth, height: image.naturalHeight })
      }
      image.onerror = () => reject(new Error('setFrame 图片解码失败'))
      image.src = dataUrl
    })
  }

  function createSyntheticStream() {
    const canvas = document.createElement('canvas')
    canvas.width = 480
    canvas.height = 360
    canvas.setAttribute('data-m55-simulated-camera', 'true')
    drawFrame(canvas)
    const stream = canvas.captureStream(10)
    shimState.canvasStreams += 1
    const timer = setInterval(() => { drawFrame(canvas) }, 100)
    const cleanup = () => clearInterval(timer)
    return { stream, cleanup }
  }

  function finishShimGrant(entry) {
    if (shimState.denied) {
      return failCall(entry, nameError('NotAllowedError', 'M5.5 模拟相机：权限被拒绝或已撤回'))
    }
    const made = createSyntheticStream()
    const record = registerStream(made.stream, 'shim-canvas', made.cleanup)
    entry.result = 'resolved'
    entry.streamId = record.id
    setShimPermission('granted')
    relay({ type: 'getUserMedia:result', seq: entry.seq, result: 'resolved', streamId: record.id })
    return made.stream
  }

  function shimGetUserMedia(constraints) {
    const entry = beginCall(constraints, 'shim')
    const behavior = shimState.behavior
    if (behavior === 'neverResolve') return new Promise(() => {})
    if (behavior === 'notAllowed' || shimState.denied) {
      setShimPermission('denied')
      return Promise.reject(failCall(entry, nameError('NotAllowedError', 'M5.5 模拟相机：权限被拒绝')))
    }
    if (behavior === 'notFound') {
      return Promise.reject(failCall(entry, nameError('NotFoundError', 'M5.5 模拟相机：没有视频输入设备')))
    }
    if (behavior === 'notReadable') {
      return Promise.reject(failCall(entry, nameError('NotReadableError', 'M5.5 模拟相机：设备被占用或无法启动')))
    }
    if (behavior === 'security') {
      return Promise.reject(failCall(entry, nameError('SecurityError', 'M5.5 模拟相机：安全策略阻止')))
    }
    const delay = behavior === 'lateGrant' ? Math.max(0, shimState.delayMs) : 0
    if (delay === 0) {
      try { return Promise.resolve(finishShimGrant(entry)) } catch (error) { return Promise.reject(error) }
    }
    return new Promise((resolve, reject) => {
      setTimeout(() => {
        try { resolve(finishShimGrant(entry)) } catch (error) { reject(error) }
      }, delay)
    })
  }

  // ---------- 包装 getUserMedia / enumerateDevices ----------
  md.getUserMedia = async function fixtureGetUserMedia(constraints) {
    if (config.mode === 'shim') {
      // shimGetUserMedia 自己记 beginCall；这里直接透传。
      return shimGetUserMedia(constraints)
    }
    const entry = beginCall(constraints, 'device')
    try {
      if (!nativeGum) throw nameError('NotSupportedError', 'getUserMedia 不可用')
      const stream = await nativeGum(constraints)
      const record = registerStream(stream, 'device')
      entry.result = 'resolved'
      entry.streamId = record.id
      relay({ type: 'getUserMedia:result', seq: entry.seq, result: 'resolved', streamId: record.id })
      return stream
    } catch (error) {
      return failCall(entry, error)
    }
  }

  md.enumerateDevices = async function fixtureEnumerateDevices() {
    let devices
    if (config.mode === 'shim') {
      const missing = ['notFound', 'notAllowed'].includes(shimState.behavior) || shimState.denied
      devices = missing ? [] : [{
        deviceId: 'm55-simulated-camera',
        groupId: 'm55-simulated-group',
        kind: 'videoinput',
        label: 'M5.5 模拟相机（canvas 合成，不是真实设备）',
        toJSON() { return { deviceId: this.deviceId, groupId: this.groupId, kind: this.kind, label: this.label } },
      }]
    } else {
      devices = nativeEnumerate ? await nativeEnumerate() : []
    }
    state.enumerateCalls.push({
      at: Date.now(),
      mode: config.mode,
      devices: devices.map((device) => ({ kind: device.kind, label: device.label || '', deviceId: device.deviceId ? 'present' : '' })),
    })
    return devices
  }

  function snapshot() {
    const liveTracks = state.tracks.filter((record) => record.track.readyState === 'live')
    return {
      meta: config,
      simulated: true,
      unavailable: state.unavailable,
      secureContext: window.isSecureContext,
      visibilityState: document.visibilityState,
      visibilitySimulated: state.controlOps.some((entry) => entry.op === 'setVisibility'),
      gumCallCount: state.gumCalls.length,
      gumCalls: state.gumCalls.map((entry) => ({ ...entry })),
      enumerateCallCount: state.enumerateCalls.length,
      enumerateCalls: state.enumerateCalls.map((entry) => ({ ...entry, devices: entry.devices.map((d) => ({ ...d })) })),
      activeTracks: liveTracks.length,
      liveVideoTracks: liveTracks.filter((record) => record.kind === 'video').length,
      trackStopCalls: state.tracks.reduce((total, record) => total + record.stopCalls, 0),
      pageStopCalls: state.tracks.reduce((total, record) => total + record.pageStopCalls, 0),
      fixtureStopCalls: state.tracks.reduce((total, record) => total + record.fixtureStopCalls, 0),
      tracks: state.tracks.map((record) => ({
        id: record.id,
        kind: record.kind,
        label: record.label,
        source: record.source,
        createdAt: record.createdAt,
        stopCalls: record.stopCalls,
        pageStopCalls: record.pageStopCalls,
        fixtureStopCalls: record.fixtureStopCalls,
        endedEvents: record.endedEvents,
        stopAt: record.stopAt,
        readyState: record.track.readyState,
        enabled: record.track.enabled,
        muted: record.track.muted,
      })),
      streams: state.streams.map((record) => ({ id: record.id, source: record.source, createdAt: record.createdAt, active: record.active })),
      shim: { ...shimState, permissionState: shimState.permissionState },
      controlOps: state.controlOps.map((entry) => ({ ...entry })),
      lastError: state.lastError,
      capturedAt: Date.now(),
    }
  }

  function revokePermission() {
    setShimPermission('denied')
    shimState.denied = true
    const endedByFixture = []
    state.stoppingByFixture = true
    try {
      for (const record of state.tracks) {
        if (record.track.readyState === 'live') {
          try {
            record.track.stop()
            endedByFixture.push(record)
          } catch { /* fixture revoke */ }
        }
      }
    } finally {
      state.stoppingByFixture = false
    }
    state.controlOps.push({ op: 'revokePermission', at: Date.now() })
    relay({ type: 'permission:revoke', permissionState: shimState.permissionState })
    // 真实权限撤回/设备拔出会让轨道 ended 并触发 ended 事件；track.stop() 本身不派发 ended，
    // 所以这里由夹具补发一次，让产品页面的 ended 处理分支也能被测试。
    // 补发时不再标 fixtureStopping，页面在 ended 处理器里再次 stop() 会如实记在页面名下。
    for (const record of endedByFixture) {
      if (record.endedEvents === 0) {
        try { record.track.dispatchEvent(new Event('ended')) } catch { /* fixture ended */ }
      }
    }
    try { md.dispatchEvent(new Event('devicechange')) } catch { /* fixture event */ }
    return snapshot()
  }

  function setBehavior(behavior, delayMs) {
    shimState.behavior = behavior
    if (typeof delayMs === 'number') shimState.delayMs = delayMs
    state.controlOps.push({ op: 'setBehavior', behavior, delayMs: shimState.delayMs, at: Date.now() })
    return { behavior: shimState.behavior, delayMs: shimState.delayMs }
  }

  function grantPermission() {
    shimState.denied = false
    setShimPermission('granted')
    state.controlOps.push({ op: 'grantPermission', at: Date.now() })
    return snapshot()
  }

  // Headless Chromium 中 bringToFront() 不会改变 document.hidden（已实测），
  // 因此切页用 Visibility API 受控模拟：覆盖 hidden/visibilityState 并派发 visibilitychange。
  // 这是页面生命周期逻辑测试，不等同于真实标签页切换。
  function setVisibility(next) {
    state.visibility = next === 'hidden' ? 'hidden' : 'visible'
    try {
      Object.defineProperty(document, 'hidden', {
        configurable: true,
        get() { return state.visibility === 'hidden' },
      })
      Object.defineProperty(document, 'visibilityState', {
        configurable: true,
        get() { return state.visibility },
      })
    } catch { /* 若平台禁止覆盖，仍派发事件，由测试记录分歧 */ }
    state.controlOps.push({ op: 'setVisibility', visibility: state.visibility, at: Date.now() })
    relay({ type: 'visibility', visibilityState: state.visibility })
    try { document.dispatchEvent(new Event('visibilitychange')) } catch { /* fixture event */ }
    return snapshot()
  }

  window.__M55_CAMERA_FIXTURE__ = {
    meta: { ...config, simulated: true },
    snapshot,
    control: { setFrame, setBehavior, revokePermission, grantPermission, setVisibility },
  }
}

/**
 * 启动一个带模拟相机的 Chromium 持久上下文。
 * @param {object} options
 * @param {'device'|'shim'} [options.mode]
 * @param {string} [options.y4mPath] device 模式使用的 Y4M 文件
 * @param {'granted'|'denied'|'prompt'} [options.permission]
 * @param {string} [options.origin] 页面 origin，用于授权/拒绝（如 http://127.0.0.1:12345）
 * @param {string} [options.profileId] 持久配置目录名（同一目录不可并发使用）
 * @param {object} [options.shim] {behavior, delayMs, permissionState}
 * @param {boolean} [options.headless]
 */
export async function launchCameraFixture(options = {}) {
  const mode = options.mode || 'shim'
  if (!['device', 'shim'].includes(mode)) throw new Error(`未知模式：${mode}`)
  const playwright = resolvePlaywrightCore()
  const chromePath = resolveChromeExecutable()
  const y4mPath = options.y4mPath ? path.resolve(options.y4mPath) : null
  if (mode === 'device' && y4mPath && !fileExists(y4mPath)) throw new Error(`Y4M 不存在：${y4mPath}`)
  const profileId = options.profileId || `m55-${mode}-${Date.now()}`
  const profileDir = path.join(FIXTURE_ROOT, '.profiles', profileId)
  fs.mkdirSync(profileDir, { recursive: true })

  const args = [...BASE_ARGS]
  if (mode === 'device') {
    args.push('--use-fake-device-for-media-stream')
    if (y4mPath) args.push(`--use-file-for-fake-video-capture=${y4mPath}`)
    // 故意不加 --use-fake-ui-for-media-stream：权限由浏览器权限层控制，
    // 这样 granted / denied 都是真实权限结果，而不是夹具自己抛错。
  }

  const context = await playwright.chromium.launchPersistentContext(profileDir, {
    headless: options.headless !== false,
    executablePath: chromePath,
    args,
    viewport: options.viewport || { width: 1280, height: 900 },
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
    acceptDownloads: false,
  })

  const pages = context.pages()
  const page = pages.find((candidate) => candidate.url() === 'about:blank') || pages[0] || await context.newPage()
  const fixtureConfig = {
    mode,
    simulated: true,
    simulatedCamera: true,
    deviceLabel: mode === 'device' ? 'Chromium fake capture device' : 'canvas.captureStream shim',
    y4m: y4mPath ? path.basename(y4mPath) : null,
    shim: { ...(options.shim || {}) },
  }

  // 页面关闭后 snapshot 读不到，这里保留 Playwright 侧事件日志。
  const events = []
  await context.exposeBinding('__m55FixtureEmit', (source, event) => {
    events.push({ ...event, nodeAt: Date.now(), pageUrl: source.page?.url() || '' })
  })
  await context.addInitScript(installCameraFixture, fixtureConfig)

  let cdp = null
  try { cdp = await context.newCDPSession(page) } catch { cdp = null }

  async function setPermission(state) {
    if (!options.origin) return { skipped: 'no-origin' }
    if (state === 'granted') {
      await context.grantPermissions(['camera'], { origin: options.origin })
      return { state }
    }
    if (state === 'prompt') {
      await context.clearPermissions()
      return { state }
    }
    if (state === 'denied') {
      await context.clearPermissions()
      if (!cdp) throw new Error('无法取得 CDP 会话，不能设置拒绝权限')
      await cdp.send('Browser.setPermission', {
        permission: { name: 'camera' },
        setting: 'denied',
        origin: options.origin,
      })
      return { state }
    }
    throw new Error(`未知权限状态：${state}`)
  }

  if (options.origin) await setPermission(options.permission || 'granted')

  const meta = {
    fixture: 'M5.5/camera-fixture',
    simulated: true,
    simulatedCamera: true,
    mode,
    y4m: y4mPath ? path.basename(y4mPath) : null,
    permissionRequested: options.origin ? (options.permission || 'granted') : 'n/a',
    origin: options.origin || null,
    browserVersion: browserVersionOf(chromePath),
    chromePath,
    playwrightCore: resolvePlaywrightCoreDir(),
    profileId,
    startedAt: new Date().toISOString(),
  }

  return {
    context, page, cdp, meta, setPermission, events,
    getEvents: () => events.map((event) => ({ ...event })),
    trackStopEvents: () => events.filter((event) => event.type === 'track:stop').map((event) => ({ ...event })),
    close: () => context.close(),
  }
}

export async function fixtureSnapshot(page) {
  return page.evaluate(() => window.__M55_CAMERA_FIXTURE__?.snapshot() || null)
}

export async function fixtureSetFrame(page, imageFile) {
  const dataUrl = `data:image/png;base64,${fs.readFileSync(imageFile).toString('base64')}`
  return page.evaluate((url) => window.__M55_CAMERA_FIXTURE__.control.setFrame(url), dataUrl)
}

export async function fixtureSetBehavior(page, behavior, delayMs) {
  return page.evaluate(([next, delay]) => window.__M55_CAMERA_FIXTURE__.control.setBehavior(next, delay), [behavior, delayMs])
}

export async function fixtureRevokePermission(page) {
  return page.evaluate(() => window.__M55_CAMERA_FIXTURE__.control.revokePermission())
}

export async function fixtureSetVisibility(page, visibility) {
  return page.evaluate((next) => window.__M55_CAMERA_FIXTURE__.control.setVisibility(next), visibility)
}

export const SIMULATED_LABEL = '模拟相机（Chromium 虚拟视频流，不是真实摄像头）'
