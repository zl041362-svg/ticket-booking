import { prepareZXingModule, readBarcodes } from 'zxing-wasm/reader'
import { isTicketCode, normalizeTicketCode } from './ticket-code.js'

/**
 * 本地二维码解码（zxing-wasm 3.1.8）。WASM 来自 public/zxing/，运行时不访问外网。
 * 只解码二维码；返回全部识别文本，由调用方区分 0 码 / 多码 / 非票码。
 */

const DEFAULT_WASM_PATH = 'zxing/zxing_reader.wasm'
let prepared = false

export function configureTicketDecoder({ wasmUrl, wasmBinary } = {}) {
  const location = wasmUrl
    ?? (typeof document === 'undefined' ? DEFAULT_WASM_PATH : new URL(DEFAULT_WASM_PATH, document.baseURI).href)
  prepareZXingModule({
    overrides: {
      ...(wasmBinary ? { wasmBinary } : {}),
      locateFile: (path) => (path.endsWith('.wasm') ? location : path),
    },
    fireImmediately: true,
  })
  prepared = true
}

/**
 * @param {Blob|File|ImageData} file 浏览器里传 File；Node 自测可传 ImageData 形状对象。
 * @returns {Promise<{total:number, tickets:string[], others:string[], texts:string[]}>}
 */
export async function decodeTicketImage(file) {
  if (!prepared) configureTicketDecoder()
  const results = await readBarcodes(file, {
    formats: ['QRCode'],
    tryHarder: true,
    maxNumberOfSymbols: 8,
    textMode: 'Plain',
  })
  const texts = []
  for (const result of results) {
    if (!result?.isValid || typeof result.text !== 'string') continue
    const text = result.text.trim()
    if (text) texts.push(text)
  }
  const normalized = texts.map(normalizeTicketCode)
  const tickets = normalized.filter(isTicketCode)
  const others = texts.filter((text) => !isTicketCode(normalizeTicketCode(text)))
  return { total: texts.length, tickets, others, texts }
}
