// M5.5 核销台验收 · 新批次独立构建入口
// 只为一个全新的草稿批次准备被测构建，不运行测试、不写任何旧目录。
// 依赖：本机 git、tar.exe、Node 24、npm.cmd，以及当前仓库 admin-web/node_modules（复用，不安装）。
//
// 用法：
//   node build-run.mjs --run-dir=<新批次目录> [--repo=<仓库根>] [--commit=2be69eb]
//
// 产物（都在新批次内）：source-2be69eb.tar、source/、dist-2be69eb/、build-info.json。
// 若这四个对象任一已存在，脚本拒绝执行，避免覆盖旧批次。

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import crypto from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const argv = process.argv.slice(2)

function arg(name, fallback = null) {
  const prefix = `--${name}=`
  const hit = argv.find((item) => item.startsWith(prefix))
  if (hit) return hit.slice(prefix.length)
  const flag = `--${name}`
  const index = argv.indexOf(flag)
  if (index >= 0 && index + 1 < argv.length && !argv[index + 1].startsWith('--')) return argv[index + 1]
  return fallback
}

const repoArg = arg('repo', path.resolve(HERE, '..', '..', '..', '..', '..'))
const repo = path.resolve(repoArg)
const commitArg = arg('commit', '2be69eb')
const runArg = arg('run-dir')
if (!runArg) {
  console.error('缺少 --run-dir=<新批次目录>。请先阅读同目录 README.md；本脚本只创建全新的构建批次。')
  process.exit(2)
}
const runDir = path.resolve(runArg)

function fail(message) {
  console.error(`build-run 失败：${message}`)
  process.exit(1)
}

function run(command, args, options = {}) {
  const result = spawnSync(command, args, { encoding: 'utf8', windowsHide: true, ...options })
  if (result.error) fail(`${command} 无法启动：${result.error.message}`)
  if (result.status !== 0) {
    fail(`${command} 退出码 ${result.status}\n${result.stdout || ''}\n${result.stderr || ''}`)
  }
  return result
}

function sha256(file) {
  return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex').toUpperCase()
}

function requirePath(target, label) {
  if (!fs.existsSync(target)) fail(`${label} 不存在：${target}`)
}

function npmVersion(adminWebDir) {
  try {
    const result = process.platform === 'win32'
      ? spawnSync(process.env.ComSpec || 'cmd.exe', ['/d', '/s', '/c', 'npm.cmd -v'], { cwd: adminWebDir, encoding: 'utf8', windowsHide: true })
      : spawnSync('npm', ['-v'], { cwd: adminWebDir, encoding: 'utf8', windowsHide: true })
    return result.status === 0 ? String(result.stdout || '').trim() : ''
  } catch { return '' }
}

if (process.platform !== 'win32') fail('本入口按 Windows 路径与 npm.cmd/tar.exe 编写，当前平台未验证。')
requirePath(path.join(repo, '.git'), '仓库 .git')
requirePath(path.join(repo, 'admin-web', 'node_modules', 'vite'), '仓库 admin-web/node_modules/vite')
requirePath(path.join(repo, 'admin-web', 'node_modules', 'zxing-wasm'), '仓库 admin-web/node_modules/zxing-wasm')

const commit = run('git', ['-C', repo, 'rev-parse', '--verify', `${commitArg}^{commit}`]).stdout.trim()
if (!/^[0-9a-f]{40}$/.test(commit)) fail(`无法解析提交 ${commitArg}`)

const tarFile = path.join(runDir, 'source-2be69eb.tar')
const sourceDir = path.join(runDir, 'source')
const distDir = path.join(runDir, 'dist-2be69eb')
const infoFile = path.join(runDir, 'build-info.json')
for (const existing of [tarFile, sourceDir, distDir, infoFile]) {
  if (fs.existsSync(existing)) fail(`目标已存在，请换一个全新批次目录（本脚本不覆盖旧产物）：${existing}`)
}

fs.mkdirSync(runDir, { recursive: true })
fs.mkdirSync(sourceDir, { recursive: true })

console.log(`[build-run] 仓库：${repo}`)
console.log(`[build-run] 提交：${commit}`)
console.log(`[build-run] 新批次：${runDir}`)

run('git', ['-C', repo, 'archive', '--format=tar', `--output=${tarFile}`, commit, 'admin-web', 'shared'])
run('tar', ['-xf', tarFile, '-C', sourceDir])

for (const required of ['admin-web/package.json', 'admin-web/package-lock.json', 'admin-web/vite.config.js', 'admin-web/index.html', 'shared/api-origin.mjs']) {
  requirePath(path.join(sourceDir, required), `归档内容 ${required}`)
}

const adminWeb = path.join(sourceDir, 'admin-web')
const link = path.join(adminWeb, 'node_modules')
if (fs.existsSync(link)) fail(`归档内意外存在 node_modules：${link}`)
fs.symlinkSync(path.join(repo, 'admin-web', 'node_modules'), link, 'junction')

console.log('[build-run] 用 npm.cmd run build 构建归档源码……')
let build
if (process.platform === 'win32') {
  build = spawnSync(process.env.ComSpec || 'cmd.exe', ['/d', '/s', '/c', 'npm.cmd run build'], {
    cwd: adminWeb, stdio: 'inherit', windowsHide: true,
  })
} else {
  build = spawnSync('npm', ['run', 'build'], { cwd: adminWeb, stdio: 'inherit', windowsHide: true })
}
if (build.error) fail(`构建命令无法启动：${build.error.message}`)
if (build.status !== 0) fail(`构建退出码 ${build.status}`)

const builtDir = path.join(sourceDir, '草稿', 'admin-web-build')
requirePath(path.join(builtDir, 'index.html'), '构建产物 index.html')
fs.cpSync(builtDir, distDir, { recursive: true })
const distJs = fs.readdirSync(path.join(distDir, 'assets')).filter((name) => name.endsWith('.js'))
const distCss = fs.readdirSync(path.join(distDir, 'assets')).filter((name) => name.endsWith('.css'))
if (!distJs.length || !distCss.length) fail('构建产物缺少 JS/CSS 资产')
requirePath(path.join(distDir, 'zxing', 'zxing_reader.wasm'), '构建产物 zxing_reader.wasm')

const files = {}
function record(file) {
  if (!fs.existsSync(file)) fail(`构建指纹所需文件不存在：${file}`)
  files[path.relative(runDir, file)] = sha256(file)
}
record(tarFile)
for (const rel of [
  'admin-web/src/components/TicketCamera.vue',
  'admin-web/src/views/CheckerDesk.vue',
  'admin-web/src/services/checker-session.js',
  'admin-web/src/api/checker-api.js',
]) record(path.join(sourceDir, rel))
record(path.join(distDir, 'index.html'))
for (const name of distJs) record(path.join(distDir, 'assets', name))
for (const name of distCss) record(path.join(distDir, 'assets', name))
record(path.join(distDir, 'zxing', 'zxing_reader.wasm'))

const sourcePackage = JSON.parse(fs.readFileSync(path.join(adminWeb, 'package.json'), 'utf8'))
const info = {
  commit,
  source: `git archive ${commitArg} admin-web shared`,
  builtAt: new Date().toISOString(),
  node: process.version,
  npm: npmVersion(adminWeb),
  vite: sourcePackage.devDependencies?.vite || '',
  files,
}
fs.writeFileSync(infoFile, JSON.stringify(info, null, 2), 'utf8')

// 自检：build-info 中每个文件都在新批次内，且路径不逃出批次目录。
const runResolved = path.resolve(runDir)
for (const rel of Object.keys(files)) {
  const file = path.resolve(runDir, rel)
  if (!file.startsWith(runResolved + path.sep)) fail(`build-info 记录了批次外路径：${rel}`)
}
console.log(JSON.stringify({
  commit,
  runDir,
  distDir,
  buildInfo: infoFile,
  files: Object.keys(files).length,
  next: [
    '在新验收目录的 fixture/ 中运行 node build-media.mjs 生成媒体',
    '在批次 qr-mainline/ 运行 node prepare-media.mjs，在 lifecycle-network/ 运行 node make-d-media.mjs',
    '检查端口后分别运行 run-qr-mainline.mjs 和 run-acceptance.mjs',
  ],
}, null, 2))
