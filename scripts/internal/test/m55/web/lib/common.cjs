'use strict'

const fs = require('node:fs')
const path = require('node:path')

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

async function waitUntil(predicate, timeoutMs, label, intervalMs = 50) {
  const start = Date.now()
  let lastError
  for (;;) {
    try {
      const value = await predicate()
      if (value) return value
    } catch (error) {
      lastError = error
    }
    if (Date.now() - start >= timeoutMs) {
      const suffix = lastError ? `；最后错误：${lastError.message}` : ''
      throw new Error(`等待超时（${timeoutMs} ms）：${label}${suffix}`)
    }
    await sleep(intervalMs)
  }
}

function resolvePlaywright() {
  const candidates = [
    process.env.WT_PLAYWRIGHT_MODULE,
    process.env.PLAYWRIGHT_MODULE,
    'C:\\AboutPATH\\node_global\\node_modules\\@playwright\\cli\\node_modules\\playwright',
    'playwright',
  ].filter(Boolean)
  const tried = []
  for (const candidate of candidates) {
    try {
      const resolved = require.resolve(candidate)
      tried.push(resolved)
      return { module: require(resolved), path: resolved }
    } catch (error) {
      tried.push(candidate)
    }
  }
  throw new Error(
    '找不到 Playwright。设置 WT_PLAYWRIGHT_MODULE（或 PLAYWRIGHT_MODULE）指向已安装的 playwright 目录/包。'
    + ` 已尝试：${tried.join(' | ')}`,
  )
}

function chromeExecutableCandidates() {
  const candidates = [
    process.env.WT_CHROMIUM_EXECUTABLE,
    process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE,
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
    process.env.LOCALAPPDATA ? path.join(process.env.LOCALAPPDATA, 'Google', 'Chrome', 'Application', 'chrome.exe') : '',
  ]
  return candidates.filter(Boolean)
}

/**
 * 先环境变量，再系统 Chrome；都不存在时才交给 Playwright 自带浏览器解析。
 * 不因为缺少某个 chromium-xxxx 缓存而直接判环境失败。
 */
async function launchBrowser(chromium, { headed = false, executablePath } = {}) {
  const explicit = executablePath || chromeExecutableCandidates().find((file) => fs.existsSync(file))
  const base = { headless: !headed }
  if (explicit) {
    try {
      const browser = await chromium.launch({ ...base, executablePath: explicit })
      return { browser, executablePath: explicit }
    } catch (error) {
      if (executablePath) throw error
      // 环境变量/系统 Chrome 启动失败时，再试 Playwright 默认解析。
    }
  }
  const browser = await chromium.launch(base)
  return { browser, executablePath: null }
}

function describeError(error) {
  if (!error) return String(error)
  return error.stack || error.message || String(error)
}

function jsonClone(value) {
  return value === undefined ? undefined : JSON.parse(JSON.stringify(value))
}

module.exports = { sleep, waitUntil, resolvePlaywright, launchBrowser, describeError, jsonClone }
