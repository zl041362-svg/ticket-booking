// 仅测试使用：root 指向仓库现有 tourist-web，缓存/构建产物都落在 web 目录内。
// 不配置 /api 代理，避免未 mock 的请求误连真实后端。
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const webDir = path.dirname(fileURLToPath(import.meta.url))
function findRepoRoot(start) {
  if (process.env.TICKET_REPO) return path.resolve(process.env.TICKET_REPO)
  let dir = path.resolve(start)
  for (let i = 0; i < 8; i += 1) {
    if (fs.existsSync(path.join(dir, 'server', 'pom.xml')) && fs.existsSync(path.join(dir, 'tourist-web', 'package.json'))) return dir
    const parent = path.dirname(dir)
    if (parent === dir) break
    dir = parent
  }
  throw new Error('无法定位项目根目录，请设置 TICKET_REPO')
}
const repoRoot = findRepoRoot(webDir)
const appDir = process.env.TOURIST_WEB_DIR
  ? path.resolve(process.env.TOURIST_WEB_DIR)
  : path.join(repoRoot, 'tourist-web')
const sharedDir = path.join(repoRoot, 'shared')
const pluginVue = await import(pathToFileURL(path.join(appDir, 'node_modules/@vitejs/plugin-vue/dist/index.mjs')).href)

export default {
  root: appDir,
  cacheDir: path.join(webDir, '.cache', 'tourist'),
  plugins: [pluginVue.default()],
  server: {
    host: '127.0.0.1',
    port: Number(process.env.TOURIST_TEST_PORT || 58401),
    strictPort: true,
    fs: { allow: [appDir, sharedDir, webDir] },
  },
  build: {
    outDir: path.join(webDir, '.build', 'tourist'),
    emptyOutDir: true,
  },
}
