'use strict'

const fs = require('node:fs')
const path = require('node:path')
const { describeError, sleep, waitUntil } = require('./common.cjs')

class CaseContext {
  constructor(recorder) {
    this.recorder = recorder
    this.page = null
    this.pages = []
    this.cleanups = []
    this.skipped = ''
  }

  track(page) {
    this.page = page
    this.pages.push(page)
    return page
  }

  onCleanup(fn) {
    this.cleanups.push(fn)
  }

  async runCleanups() {
    const failures = []
    while (this.cleanups.length) {
      const fn = this.cleanups.pop()
      try {
        await fn()
      } catch (error) {
        failures.push(describeError(error))
      }
    }
    if (failures.length) this.note('cleanupErrors', failures)
  }

  step(message) {
    this.recorder.steps.push({ at: new Date().toISOString(), message })
  }

  check(condition, message) {
    this.recorder.assertions.push({ at: new Date().toISOString(), ok: Boolean(condition), message })
    if (!condition) throw new Error(`断言失败：${message}`)
    return true
  }

  equal(actual, expected, message) {
    const same = Object.is(actual, expected)
      || JSON.stringify(actual) === JSON.stringify(expected)
    return this.check(same, `${message}（实际 ${JSON.stringify(actual)}，期望 ${JSON.stringify(expected)}）`)
  }

  includes(text, part, message) {
    const haystack = String(text ?? '')
    const needle = String(part)
    const ok = haystack.includes(needle)
    const preview = haystack.length > 500 ? `${haystack.slice(0, 500)}…` : haystack
    return this.check(ok, `${message}（缺少「${needle}」；实际文本：${preview}）`)
  }

  notIncludes(text, part, message) {
    const haystack = String(text ?? '')
    return this.check(!haystack.includes(String(part)), `${message}（不应出现「${part}」）`)
  }

  note(key, value) {
    this.recorder.data[key] = value
  }

  skip(reason) {
    this.skipped = reason
    this.recorder.steps.push({ at: new Date().toISOString(), message: `跳过：${reason}` })
  }

  async screenshot(page, name, { fullPage = true } = {}) {
    const file = `${String(name).replace(/[^\w.-]+/g, '_')}.png`
    const target = path.join(this.recorder.dir, file)
    await page.screenshot({ path: target, fullPage })
    this.recorder.screenshots.push(file)
    return target
  }
}

class Recorder {
  constructor({ id, title, dir }) {
    this.id = id
    this.title = title
    this.dir = dir
    this.startedAt = new Date().toISOString()
    this.steps = []
    this.assertions = []
    this.screenshots = []
    this.data = {}
    this.failure = null
  }

  async save(extra = {}) {
    const result = {
      id: this.id,
      title: this.title,
      startedAt: this.startedAt,
      durationMs: Date.now() - Date.parse(this.startedAt),
      ...extra,
      assertions: this.assertions,
      steps: this.steps,
      screenshots: this.screenshots,
      data: this.data,
      failure: this.failure,
    }
    fs.writeFileSync(path.join(this.dir, 'result.json'), `${JSON.stringify(result, null, 2)}\n`)
    return result
  }
}

/**
 * tests: [{ id, title, fn({ t, browser, options }) }]
 * fn 可以返回 { skipped: 'reason' }，也可以调用 t.skip()。
 */
async function runSuite({ suite, tests, browser, options, outDir, meta = {} }) {
  fs.mkdirSync(outDir, { recursive: true })
  const selected = tests.filter((test) => !options.only || options.only.includes(test.id))
  const summary = {
    suite,
    startedAt: new Date().toISOString(),
    options: { mode: options.mode, only: options.only || null, headed: Boolean(options.headed) },
    meta,
    cases: [],
  }
  const width = Math.max(...selected.map((test) => test.id.length), 4)
  for (const test of selected) {
    const dir = path.join(outDir, test.id)
    fs.mkdirSync(dir, { recursive: true })
    const recorder = new Recorder({ id: test.id, title: test.title, dir })
    const t = new CaseContext(recorder)
    let status = 'passed'
    let skipReason = ''
    const started = Date.now()
    try {
      await test.fn({ t, browser, options })
      if (t.skipped) {
        status = 'skipped'
        skipReason = t.skipped
      }
    } catch (error) {
      status = 'failed'
      recorder.failure = describeError(error)
      recorder.assertions.push({
        at: new Date().toISOString(), ok: false, message: `未捕获异常：${error.message}`,
      })
      if (t.page) {
        try {
          const file = path.join(dir, 'failure.png')
          await t.page.screenshot({ path: file, fullPage: true })
          recorder.screenshots.push('failure.png')
        } catch { /* 页面可能已经关闭 */ }
      }
    } finally {
      await t.runCleanups()
    }
    const result = await recorder.save({ status, skipReason, durationMs: Date.now() - started })
    summary.cases.push({
      id: test.id,
      title: test.title,
      status,
      durationMs: result.durationMs,
      assertions: result.assertions.length,
      failedAssertions: result.assertions.filter((a) => !a.ok).length,
      skipReason: skipReason || undefined,
      failure: result.failure ? result.failure.split('\n')[0] : undefined,
    })
    console.log(`${status.toUpperCase().padEnd(7)} ${test.id.padEnd(width)} ${test.title}`)
    if (status === 'failed') console.log(`        ${recorder.failure.split('\n')[0]}`)
    if (status === 'skipped') console.log(`        ${skipReason}`)
  }
  summary.finishedAt = new Date().toISOString()
  summary.counts = {
    passed: summary.cases.filter((c) => c.status === 'passed').length,
    failed: summary.cases.filter((c) => c.status === 'failed').length,
    skipped: summary.cases.filter((c) => c.status === 'skipped').length,
    selected: selected.length,
  }
  fs.writeFileSync(path.join(outDir, 'summary.json'), `${JSON.stringify(summary, null, 2)}\n`)
  return summary
}

module.exports = { runSuite, sleep, waitUntil }
