// M5.5 核销台验收 · 生成模拟相机媒体与导图/手输夹具
// 复用 admin-web/node_modules/zxing-wasm 和 Pillow，不安装新依赖。
// 产物只在 fixture/media/；二维码内容是虚构票码，不含真实订单或凭据。

import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { resolveWriterModule } from './camera-fixture.mjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const MEDIA = path.join(HERE, 'media')
const QR_DIR = path.join(MEDIA, 'qr')
const PLAN_FILE = path.join(MEDIA, 'plan.json')

export const TICKET_CODES = {
  A: 'ET-0A0B0C0D0E0F10111213141516171819',
  B: 'ET-1A1B1C1D1E1F20212223242526272829',
  C: 'ET-2A2B2C2D2E2F30313233343536373839',
}
export const NON_TICKET_TEXT = 'M55-NOT-A-TICKET-HELLO'

export function buildPlan(qr) {
  const single = { box: [110, 50, 260, 260] }
  return {
    images: [
      { name: 'blank', slots: [] },
      { name: 'valid-a', slots: [{ src: qr.A, ...single }] },
      { name: 'valid-b', slots: [{ src: qr.B, ...single }] },
      { name: 'valid-c', slots: [{ src: qr.C, ...single }] },
      {
        name: 'multi-ab',
        slots: [
          { src: qr.A, box: [40, 90, 180, 180] },
          { src: qr.B, box: [260, 90, 180, 180] },
        ],
      },
      {
        name: 'multi-aa',
        slots: [
          { src: qr.A, box: [40, 90, 180, 180] },
          { src: qr.A, box: [260, 90, 180, 180] },
        ],
      },
      { name: 'non-ticket', slots: [{ src: qr.other, box: [140, 60, 200, 200] }] },
    ],
    videos: [
      { name: 'blank-loop', image: 'blank', frames: 20, fps: 10 },
      { name: 'valid-a-loop', image: 'valid-a', frames: 20, fps: 10 },
      { name: 'valid-b-loop', image: 'valid-b', frames: 20, fps: 10 },
      { name: 'valid-c-loop', image: 'valid-c', frames: 20, fps: 10 },
      { name: 'multi-ab-loop', image: 'multi-ab', frames: 20, fps: 10 },
      { name: 'multi-aa-loop', image: 'multi-aa', frames: 20, fps: 10 },
      { name: 'non-ticket-loop', image: 'non-ticket', frames: 20, fps: 10 },
      {
        name: 'a-then-b-loop',
        sequence: [
          { image: 'valid-a', frames: 20 },
          { image: 'valid-b', frames: 20 },
        ],
        fps: 10,
      },
    ],
  }
}

function sha256(file) {
  return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex').toUpperCase()
}

async function main() {
  fs.mkdirSync(QR_DIR, { recursive: true })
  const writer = await resolveWriterModule()
  const sources = {
    A: TICKET_CODES.A,
    B: TICKET_CODES.B,
    C: TICKET_CODES.C,
    other: NON_TICKET_TEXT,
  }
  const qr = {}
  for (const [key, text] of Object.entries(sources)) {
    const result = await writer.writeBarcode(text, {
      format: 'QRCode', scale: 6, addQuietZones: true, ecLevel: 'M',
    })
    if (result.error || !result.image) throw new Error(`生成二维码失败 ${key}: ${result.error}`)
    const file = path.join(QR_DIR, `${key}.png`)
    fs.writeFileSync(file, Buffer.from(await result.image.arrayBuffer()))
    qr[key] = file
  }

  const plan = buildPlan(qr)
  if (!fs.existsSync(PLAN_FILE)) fs.writeFileSync(PLAN_FILE, JSON.stringify(plan, null, 2), 'utf8')
  const python = process.env.M55_PYTHON || 'python'
  const run = spawnSync(python, [path.join(HERE, 'compose_media.py'), PLAN_FILE, MEDIA], { encoding: 'utf8' })
  if (run.status !== 0) throw new Error(`compose_media.py 失败：${run.stdout}\n${run.stderr}`)
  const composed = JSON.parse(run.stdout)

  const manifest = {
    generatedAt: new Date().toISOString(),
    simulatedCamera: true,
    note: '全部票码均为虚构样本；Y4M 专供 Chromium --use-fake-device-for-media-stream 模拟相机，不是真机媒体。',
    ticketCodes: TICKET_CODES,
    nonTicketText: NON_TICKET_TEXT,
    qrPng: Object.fromEntries(Object.entries(qr).map(([key, file]) => [key, {
      file: path.relative(MEDIA, file).replace(/\\/g, '/'), sha256: sha256(file),
    }])),
    images: Object.fromEntries(Object.entries(composed.images).map(([name, info]) => [name, {
      ...info, file: path.relative(MEDIA, info.file).replace(/\\/g, '/'), sha256: sha256(info.file),
      simulated: false,
      purpose: name.startsWith('valid') || name.startsWith('multi') || name === 'non-ticket'
        ? '导图回归 / 模拟相机源画面'
        : '导图无码回归 / 模拟相机无码画面',
    }])),
    videos: Object.fromEntries(Object.entries(composed.videos).map(([name, info]) => [name, {
      ...info, file: path.relative(MEDIA, info.file).replace(/\\/g, '/'), sha256: sha256(info.file),
    }])),
  }
  fs.writeFileSync(path.join(MEDIA, 'manifest.json'), JSON.stringify(manifest, null, 2), 'utf8')
  console.log(`已生成 ${Object.keys(manifest.images).length} 张图片、${Object.keys(manifest.videos).length} 个 Y4M，清单：${path.join(MEDIA, 'manifest.json')}`)
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await main()
}
