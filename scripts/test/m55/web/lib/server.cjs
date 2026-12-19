'use strict'

const fs = require('node:fs')
const http = require('node:http')
const net = require('node:net')
const path = require('node:path')
const { spawn } = require('node:child_process')
const { sleep, waitUntil } = require('./common.cjs')

function assertInside(parent, target, label) {
  const rel = path.relative(path.resolve(parent), path.resolve(target))
  if (!rel || rel.startsWith('..') || path.isAbsolute(rel)) {
    throw new Error(`${label} 必须位于 ${parent} 之内：${target}`)
  }
}

function assertPortFree(port) {
  return new Promise((resolve, reject) => {
    const server = net.createServer()
    server.once('error', (error) => {
      if (error.code === 'EADDRINUSE') {
        reject(new Error(`端口 ${port} 已被占用。请用环境变量或 CLI 换端口；本工具不会结束其他进程。`))
      } else {
        reject(error)
      }
    })
    server.once('listening', () => server.close(() => resolve()))
    server.listen(port, '127.0.0.1')
  })
}

async function waitForHttp(url, { timeoutMs = 30000, child } = {}) {
  await waitUntil(async () => {
    if (child && child.exitCode !== null) {
      throw new Error(`Vite 进程已退出，exit code ${child.exitCode}`)
    }
    try {
      const response = await fetch(url, { signal: AbortSignal.timeout(1500) })
      return response.ok
    } catch {
      return false
    }
  }, timeoutMs, `等待 ${url} 就绪`, 150)
}

function collectOutput(child) {
  const chunks = []
  const push = (chunk) => {
    chunks.push(String(chunk))
    if (chunks.join('').length > 2_000_000) chunks.shift()
  }
  child.stdout?.on('data', push)
  child.stderr?.on('data', push)
  return () => chunks.join('')
}

function stopChild(child) {
  return new Promise((resolve) => {
    if (!child || child.exitCode !== null) return resolve()
    let settled = false
    const finish = () => {
      if (settled) return
      settled = true
      resolve()
    }
    child.once('exit', finish)
    try { child.kill() } catch { finish() }
    setTimeout(finish, 4000).unref()
  })
}

async function startVite({ appDir, configFile, port, env = {}, logFile }) {
  await assertPortFree(port)
  const viteBin = path.join(appDir, 'node_modules', 'vite', 'bin', 'vite.js')
  if (!fs.existsSync(viteBin)) throw new Error(`找不到现有 Vite：${viteBin}（不自动安装依赖）`)
  const child = spawn(process.execPath, [
    viteBin, '--config', configFile, '--host', '127.0.0.1', '--port', String(port), '--strictPort',
  ], {
    cwd: appDir,
    env: { ...process.env, ...env, NO_COLOR: '1', FORCE_COLOR: '0' },
    stdio: ['ignore', 'pipe', 'pipe'],
    windowsHide: true,
  })
  const output = collectOutput(child)
  const url = `http://127.0.0.1:${port}/`
  try {
    await waitForHttp(url, { timeoutMs: 45000, child })
  } catch (error) {
    const log = output()
    await stopChild(child)
    if (logFile) fs.writeFileSync(logFile, log)
    throw new Error(`${error.message}\n--- Vite 输出 ---\n${log.slice(-4000)}`)
  }
  return {
    kind: 'vite', url, port, child, output,
    async stop() {
      await stopChild(child)
      if (logFile) fs.writeFileSync(logFile, output())
    },
  }
}

async function buildVite({ appDir, configFile, port, env = {}, logFile }) {
  const viteBin = path.join(appDir, 'node_modules', 'vite', 'bin', 'vite.js')
  if (!fs.existsSync(viteBin)) throw new Error(`找不到现有 Vite：${viteBin}（不自动安装依赖）`)
  const child = spawn(process.execPath, [viteBin, 'build', '--config', configFile], {
    cwd: appDir,
    env: { ...process.env, ...env, NO_COLOR: '1', FORCE_COLOR: '0', TOURIST_TEST_PORT: String(port) },
    stdio: ['ignore', 'pipe', 'pipe'],
    windowsHide: true,
  })
  const output = collectOutput(child)
  const code = await new Promise((resolve, reject) => {
    child.once('error', reject)
    child.once('exit', (exitCode) => resolve(exitCode))
  })
  if (logFile) fs.writeFileSync(logFile, output())
  return { code, output: output() }
}

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.wasm': 'application/wasm',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
}

function startStaticServer({ rootDir, port, label = 'static' }) {
  return new Promise((resolve, reject) => {
    const server = http.createServer((request, response) => {
      try {
        const url = new URL(request.url, 'http://127.0.0.1')
        let rel = decodeURIComponent(url.pathname)
        if (rel === '/') rel = '/index.html'
        const file = path.resolve(rootDir, `.${rel}`)
        const relative = path.relative(rootDir, file)
        if (relative.startsWith('..') || path.isAbsolute(relative)) {
          response.writeHead(403).end('forbidden')
          return
        }
        if (!fs.existsSync(file) || !fs.statSync(file).isFile()) {
          response.writeHead(404).end('not found')
          return
        }
        response.writeHead(200, {
          'Content-Type': mime[path.extname(file).toLowerCase()] || 'application/octet-stream',
          'Cache-Control': 'no-store',
        })
        fs.createReadStream(file).pipe(response)
      } catch (error) {
        response.writeHead(500).end(String(error.message))
      }
    })
    server.once('error', reject)
    server.listen(port, '127.0.0.1', () => {
      const url = `http://127.0.0.1:${port}/`
      resolve({
        kind: label, url, port,
        async stop() {
          await new Promise((done) => server.close(done))
        },
      })
    })
  })
}

module.exports = { assertInside, assertPortFree, buildVite, startStaticServer, startVite, stopChild, waitForHttp, sleep }
