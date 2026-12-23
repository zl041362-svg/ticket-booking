// M5.5 核销台验收 · 二维码主线支线素材准备
// 用途：为导图回归用例 H 生成 D 票（虚构测试票码）的单码图片。
// 只写入本支线目录 qr-mainline/assets；复用共享 zxing-wasm writer 与共享 compose_media.py（只读），
// 不修改共享 fixture/media，不接触任何真实后端或真实票码。

import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { resolveWriterModule } from '../../fixture/camera-fixture.mjs'
import { MOCK_TICKETS } from '../harness/mock-server.mjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ASSETS = path.join(HERE, 'assets')
const COMPOSE = path.resolve(HERE, '..', '..', 'fixture', 'compose_media.py')

function sha256(file) {
  return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex').toUpperCase()
}

async function main() {
  fs.mkdirSync(ASSETS, { recursive: true })
  const writer = await resolveWriterModule()
  const qrFile = path.join(ASSETS, 'qr-D.png')
  const result = await writer.writeBarcode(MOCK_TICKETS.D, {
    format: 'QRCode', scale: 6, addQuietZones: true, ecLevel: 'M',
  })
  if (result.error || !result.image) throw new Error(`生成 D 票二维码失败：${result.error}`)
  fs.writeFileSync(qrFile, Buffer.from(await result.image.arrayBuffer()))

  // 与共享 media 中的 valid-a/b/c 保持相同版式：480x360 白底，二维码居中 260x260。
  const plan = {
    images: [
      { name: 'valid-d', slots: [{ src: qrFile, box: [110, 50, 260, 260] }] },
    ],
    videos: [],
  }
  const planFile = path.join(ASSETS, 'plan-d.json')
  fs.writeFileSync(planFile, JSON.stringify(plan, null, 2), 'utf8')
  const outDir = path.join(ASSETS, 'd-media')
  const python = process.env.M55_PYTHON || 'python'
  const run = spawnSync(python, [COMPOSE, planFile, outDir], { encoding: 'utf8' })
  if (run.status !== 0) throw new Error(`compose_media.py 失败：\n${run.stdout}\n${run.stderr}`)

  const target = path.join(outDir, 'png', 'valid-d.png')
  const manifest = {
    generatedAt: new Date().toISOString(),
    simulatedCamera: false,
    purpose: '导图回归用例 H：D 票（虚构）单码图片；不是真实票码',
    ticketCode: MOCK_TICKETS.D,
    ticketAlias: 'D',
    qr: { file: path.relative(HERE, qrFile).replace(/\\/g, '/'), sha256: sha256(qrFile) },
    image: { file: path.relative(HERE, target).replace(/\\/g, '/'), sha256: sha256(target), width: 480, height: 360 },
  }
  fs.writeFileSync(path.join(ASSETS, 'valid-d.manifest.json'), JSON.stringify(manifest, null, 2), 'utf8')
  console.log(JSON.stringify(manifest, null, 2))
}

await main()
