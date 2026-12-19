// 生成 lifecycle-network 自用的票 D 模拟二维码图片（共享 fixture/media 只有 A/B/C）。
// 仅写 lifecycle-network/media/valid-d.png；票码为 mock 虚构测试值，不接触真实业务数据。
// 用法：node make-d-media.mjs

import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { resolveWriterModule } from '../../fixture/camera-fixture.mjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const MEDIA = path.join(HERE, 'media')
const TICKET_D = 'ET-3A3B3C3D3E3F40414243444546474849' // 与 run-2be69eb/harness/mock-server.mjs MOCK_TICKETS.D 一致

fs.mkdirSync(MEDIA, { recursive: true })
const writer = await resolveWriterModule()
const result = await writer.writeBarcode(TICKET_D, {
  format: 'QRCode', scale: 8, addQuietZones: true, ecLevel: 'M',
})
if (result.error || !result.image) throw new Error(`生成票 D 二维码失败：${result.error}`)
const file = path.join(MEDIA, 'valid-d.png')
const bytes = Buffer.from(await result.image.arrayBuffer())
fs.writeFileSync(file, bytes)
const pngMagic = bytes.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))
console.log(JSON.stringify({ file, bytes: bytes.length, pngMagic, ticketAlias: 'D', simulated: true }, null, 2))
if (!pngMagic) throw new Error('输出不是 PNG')
