/**
 * 本地二维码编码器（纯 JS，无网络、无第三方运行时依赖）。
 *
 * 用途：电子票二维码。二维码内容就是后端返回的 ticketCode 本身。
 * 实现要点：byte（8 位字节）模式，版本 1-10，纠错等级 L/M/Q/H，自动选择
 * 最小可用版本并做 8 种掩码的惩罚分比较。编码结果是一个模块矩阵，由页面
 * 用 canvas 逐模块 fillRect 绘制（见 pages/ticket/ticket.vue）。
 *
 * 算法参考 ISO/IEC 18004（QR Code 规范）以及 Kazuhiko Arase 的
 * qrcode-generator（MIT License, Copyright (c) 2009 Kazuhiko Arase）的
 * Reed-Solomon 分块与掩码处理思路；本文件为按规范自行实现的精简版本。
 *
 * Copyright (c) 2009 Kazuhiko Arase
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

const EC_FORMAT_BITS = { L: 0b01, M: 0b00, Q: 0b11, H: 0b10 }

// 每个版本每个纠错等级的 Reed-Solomon 分块：[块数, 每块总码字, 每块数据码字]
const RS_BLOCKS = {
  1: { L: [[1, 26, 19]], M: [[1, 26, 16]], Q: [[1, 26, 13]], H: [[1, 26, 9]] },
  2: { L: [[1, 44, 34]], M: [[1, 44, 28]], Q: [[1, 44, 22]], H: [[1, 44, 16]] },
  3: { L: [[1, 70, 55]], M: [[1, 70, 44]], Q: [[2, 35, 17]], H: [[2, 35, 13]] },
  4: { L: [[1, 100, 80]], M: [[2, 50, 32]], Q: [[2, 50, 24]], H: [[4, 25, 9]] },
  5: { L: [[1, 134, 108]], M: [[2, 67, 43]], Q: [[2, 33, 15], [2, 34, 16]], H: [[2, 33, 11], [2, 34, 12]] },
  6: { L: [[2, 86, 68]], M: [[4, 43, 27]], Q: [[4, 43, 19]], H: [[4, 43, 15]] },
  7: { L: [[2, 98, 78]], M: [[4, 49, 31]], Q: [[2, 32, 14], [4, 33, 15]], H: [[4, 39, 13], [1, 40, 14]] },
  8: { L: [[2, 121, 97]], M: [[2, 60, 38], [2, 61, 39]], Q: [[4, 40, 18], [2, 41, 19]], H: [[4, 40, 14], [2, 41, 15]] },
  9: { L: [[2, 146, 116]], M: [[3, 58, 36], [2, 59, 37]], Q: [[4, 36, 16], [4, 37, 17]], H: [[4, 36, 12], [4, 37, 13]] },
  10: { L: [[2, 86, 68], [2, 87, 69]], M: [[4, 69, 43], [1, 70, 44]], Q: [[6, 43, 19], [2, 44, 20]], H: [[6, 43, 15], [2, 44, 16]] },
}

const ALIGNMENT_POSITIONS = {
  1: [],
  2: [6, 18],
  3: [6, 22],
  4: [6, 26],
  5: [6, 30],
  6: [6, 34],
  7: [6, 22, 38],
  8: [6, 24, 42],
  9: [6, 26, 46],
  10: [6, 28, 50],
}

const MAX_VERSION = 10

// GF(256)，本原多项式 0x11D
const GF_EXP = new Uint8Array(512)
const GF_LOG = new Uint8Array(256)
;(function initGaloisField() {
  let value = 1
  for (let i = 0; i < 255; i += 1) {
    GF_EXP[i] = value
    GF_LOG[value] = i
    value <<= 1
    if (value & 0x100) value ^= 0x11d
  }
  for (let i = 255; i < 512; i += 1) GF_EXP[i] = GF_EXP[i - 255]
})()

function gfMultiply(a, b) {
  if (a === 0 || b === 0) return 0
  return GF_EXP[GF_LOG[a] + GF_LOG[b]]
}

function generatorPolynomial(degree) {
  let polynomial = [1]
  for (let i = 0; i < degree; i += 1) {
    const next = new Array(polynomial.length + 1).fill(0)
    for (let j = 0; j < polynomial.length; j += 1) {
      next[j] ^= polynomial[j]
      next[j + 1] ^= gfMultiply(polynomial[j], GF_EXP[i])
    }
    polynomial = next
  }
  return polynomial
}

function rsRemainder(data, polynomial) {
  const remainder = new Array(polynomial.length - 1).fill(0)
  for (let i = 0; i < data.length; i += 1) {
    const factor = data[i] ^ remainder[0]
    remainder.shift()
    remainder.push(0)
    for (let j = 0; j < remainder.length; j += 1) {
      remainder[j] ^= gfMultiply(polynomial[j + 1], factor)
    }
  }
  return remainder
}

function utf8Bytes(text) {
  const bytes = []
  for (let i = 0; i < text.length; i += 1) {
    let code = text.charCodeAt(i)
    if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
      const low = text.charCodeAt(i + 1)
      if (low >= 0xdc00 && low <= 0xdfff) {
        code = ((code - 0xd800) << 10) + (low - 0xdc00) + 0x10000
        i += 1
      }
    }
    if (code < 0x80) {
      bytes.push(code)
    } else if (code < 0x800) {
      bytes.push(0xc0 | (code >> 6), 0x80 | (code & 0x3f))
    } else if (code < 0x10000) {
      bytes.push(0xe0 | (code >> 12), 0x80 | ((code >> 6) & 0x3f), 0x80 | (code & 0x3f))
    } else {
      bytes.push(
        0xf0 | (code >> 18),
        0x80 | ((code >> 12) & 0x3f),
        0x80 | ((code >> 6) & 0x3f),
        0x80 | (code & 0x3f),
      )
    }
  }
  return bytes
}

function dataCodewordCount(version, ecLevel) {
  return RS_BLOCKS[version][ecLevel].reduce((total, [count, , dataCount]) => total + count * dataCount, 0)
}

function dataCapacityBytes(version, ecLevel) {
  const lengthBits = version >= 10 ? 16 : 8
  return Math.floor((dataCodewordCount(version, ecLevel) * 8 - 4 - lengthBits) / 8)
}

function pickVersion(byteLength, ecLevel) {
  for (let version = 1; version <= MAX_VERSION; version += 1) {
    if (byteLength <= dataCapacityBytes(version, ecLevel)) return version
  }
  throw new Error(`内容过长：${byteLength} 字节超出二维码版本 1-10 的容量（纠错等级 ${ecLevel}）`)
}

function buildCodewords(bytes, version, ecLevel) {
  const lengthBits = version >= 10 ? 16 : 8
  const capacityBits = dataCodewordCount(version, ecLevel) * 8
  const bits = []
  const pushBits = (value, length) => {
    for (let i = length - 1; i >= 0; i -= 1) bits.push((value >> i) & 1)
  }

  pushBits(0b0100, 4) // byte 模式
  pushBits(bytes.length, lengthBits)
  for (let i = 0; i < bytes.length; i += 1) pushBits(bytes[i], 8)

  for (let i = 0; i < 4 && bits.length < capacityBits; i += 1) bits.push(0)
  while (bits.length % 8 !== 0) bits.push(0)

  const codewords = []
  for (let i = 0; i < bits.length; i += 8) {
    let value = 0
    for (let j = 0; j < 8; j += 1) value = (value << 1) | bits[i + j]
    codewords.push(value)
  }
  const padBytes = [0xec, 0x11]
  for (let i = 0; codewords.length < capacityBits / 8; i += 1) codewords.push(padBytes[i % 2])

  const table = RS_BLOCKS[version][ecLevel]
  const blocks = []
  let offset = 0
  for (let i = 0; i < table.length; i += 1) {
    const [count, totalCount, blockDataCount] = table[i]
    const ecCount = totalCount - blockDataCount
    for (let j = 0; j < count; j += 1) {
      const data = codewords.slice(offset, offset + blockDataCount)
      offset += blockDataCount
      blocks.push({ data, ec: rsRemainder(data, generatorPolynomial(ecCount)) })
    }
  }

  const interleaved = []
  const maxData = Math.max(...blocks.map((block) => block.data.length))
  for (let i = 0; i < maxData; i += 1) {
    for (let b = 0; b < blocks.length; b += 1) {
      if (i < blocks[b].data.length) interleaved.push(blocks[b].data[i])
    }
  }
  const maxEc = Math.max(...blocks.map((block) => block.ec.length))
  for (let i = 0; i < maxEc; i += 1) {
    for (let b = 0; b < blocks.length; b += 1) {
      if (i < blocks[b].ec.length) interleaved.push(blocks[b].ec[i])
    }
  }
  return interleaved
}

function bitLength(value) {
  let length = 0
  let rest = value
  while (rest !== 0) {
    length += 1
    rest >>>= 1
  }
  return length
}

function bchTypeInfo(data) {
  let remainder = data << 10
  while (bitLength(remainder) - bitLength(0x537) >= 0) {
    remainder ^= 0x537 << (bitLength(remainder) - bitLength(0x537))
  }
  return ((data << 10) | remainder) ^ 0x5412
}

function bchTypeNumber(version) {
  let remainder = version << 12
  while (bitLength(remainder) - bitLength(0x1f25) >= 0) {
    remainder ^= 0x1f25 << (bitLength(remainder) - bitLength(0x1f25))
  }
  return (version << 12) | remainder
}

function maskBit(mask, row, col) {
  switch (mask) {
    case 0: return (row + col) % 2 === 0
    case 1: return row % 2 === 0
    case 2: return col % 3 === 0
    case 3: return (row + col) % 3 === 0
    case 4: return (Math.floor(row / 2) + Math.floor(col / 3)) % 2 === 0
    case 5: return ((row * col) % 2) + ((row * col) % 3) === 0
    case 6: return (((row * col) % 2) + ((row * col) % 3)) % 2 === 0
    case 7: return (((row + col) % 2) + ((row * col) % 3)) % 2 === 0
    default: throw new Error('无效的掩码编号')
  }
}

function buildMatrix(version, ecLevel, codewords, mask) {
  const size = version * 4 + 17
  const modules = Array.from({ length: size }, () => new Uint8Array(size))
  const reserved = Array.from({ length: size }, () => new Uint8Array(size))

  const set = (row, col, dark) => {
    if (row < 0 || col < 0 || row >= size || col >= size) return
    modules[row][col] = dark ? 1 : 0
    reserved[row][col] = 1
  }

  const placeFinder = (row, col) => {
    for (let r = -1; r <= 7; r += 1) {
      for (let c = -1; c <= 7; c += 1) {
        const inRing = r >= 0 && r <= 6 && (c === 0 || c === 6)
        const inColumn = c >= 0 && c <= 6 && (r === 0 || r === 6)
        const inCore = r >= 2 && r <= 4 && c >= 2 && c <= 4
        set(row + r, col + c, inRing || inColumn || inCore)
      }
    }
  }
  placeFinder(0, 0)
  placeFinder(size - 7, 0)
  placeFinder(0, size - 7)

  for (let i = 8; i < size - 8; i += 1) {
    set(6, i, i % 2 === 0)
    set(i, 6, i % 2 === 0)
  }

  const positions = ALIGNMENT_POSITIONS[version]
  for (let i = 0; i < positions.length; i += 1) {
    for (let j = 0; j < positions.length; j += 1) {
      const row = positions[i]
      const col = positions[j]
      if (reserved[row][col]) continue
      for (let dr = -2; dr <= 2; dr += 1) {
        for (let dc = -2; dc <= 2; dc += 1) {
          set(row + dr, col + dc, Math.max(Math.abs(dr), Math.abs(dc)) !== 1)
        }
      }
    }
  }

  const formatBits = bchTypeInfo((EC_FORMAT_BITS[ecLevel] << 3) | mask)
  for (let i = 0; i < 15; i += 1) {
    const dark = ((formatBits >> i) & 1) === 1
    if (i < 6) set(i, 8, dark)
    else if (i < 8) set(i + 1, 8, dark)
    else set(size - 15 + i, 8, dark)
  }
  for (let i = 0; i < 15; i += 1) {
    const dark = ((formatBits >> i) & 1) === 1
    if (i < 8) set(8, size - i - 1, dark)
    else if (i < 9) set(8, 15 - i, dark)
    else set(8, 15 - i - 1, dark)
  }

  if (version >= 7) {
    const versionBits = bchTypeNumber(version)
    for (let i = 0; i < 18; i += 1) {
      const dark = ((versionBits >> i) & 1) === 1
      set(Math.floor(i / 3), (i % 3) + size - 11, dark)
      set((i % 3) + size - 11, Math.floor(i / 3), dark)
    }
  }

  set(size - 8, 8, true)

  const dataBits = []
  for (let i = 0; i < codewords.length; i += 1) {
    for (let bit = 7; bit >= 0; bit -= 1) dataBits.push((codewords[i] >> bit) & 1)
  }

  let bitIndex = 0
  let direction = -1
  let row = size - 1
  for (let col = size - 1; col > 0; col -= 2) {
    if (col === 6) col -= 1
    for (;;) {
      for (let c = 0; c < 2; c += 1) {
        const currentCol = col - c
        if (!reserved[row][currentCol]) {
          let dark = bitIndex < dataBits.length ? dataBits[bitIndex] === 1 : false
          if (maskBit(mask, row, currentCol)) dark = !dark
          modules[row][currentCol] = dark ? 1 : 0
          bitIndex += 1
        }
      }
      row += direction
      if (row < 0 || row >= size) {
        row -= direction
        direction = -direction
        break
      }
    }
  }

  return { size, modules }
}

function penaltyScore(matrix) {
  const { size, modules } = matrix
  let score = 0

  for (let i = 0; i < size; i += 1) {
    let runH = 1
    let runV = 1
    for (let j = 1; j < size; j += 1) {
      if (modules[i][j] === modules[i][j - 1]) {
        runH += 1
        if (runH === 5) score += 3
        else if (runH > 5) score += 1
      } else {
        runH = 1
      }
      if (modules[j][i] === modules[j - 1][i]) {
        runV += 1
        if (runV === 5) score += 3
        else if (runV > 5) score += 1
      } else {
        runV = 1
      }
    }
  }

  for (let r = 0; r < size - 1; r += 1) {
    for (let c = 0; c < size - 1; c += 1) {
      const value = modules[r][c]
      if (value === modules[r][c + 1] && value === modules[r + 1][c] && value === modules[r + 1][c + 1]) {
        score += 3
      }
    }
  }

  const pattern = [1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0]
  const reversed = [0, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1]
  for (let i = 0; i < size; i += 1) {
    for (let j = 0; j <= size - 11; j += 1) {
      let hitA = true
      let hitB = true
      let hitC = true
      let hitD = true
      for (let k = 0; k < 11; k += 1) {
        if (modules[i][j + k] !== pattern[k]) hitA = false
        if (modules[i][j + k] !== reversed[k]) hitB = false
        if (modules[j + k][i] !== pattern[k]) hitC = false
        if (modules[j + k][i] !== reversed[k]) hitD = false
      }
      if (hitA) score += 40
      if (hitB) score += 40
      if (hitC) score += 40
      if (hitD) score += 40
    }
  }

  let dark = 0
  for (let r = 0; r < size; r += 1) {
    for (let c = 0; c < size; c += 1) dark += modules[r][c]
  }
  const ratio = (dark * 100) / (size * size)
  score += Math.floor(Math.abs(ratio - 50) / 5) * 10

  return score
}

/**
 * 把文本编码成二维码模块矩阵。
 * @param {string} text 二维码内容（这里就是 ticketCode）
 * @param {{ecLevel?: 'L'|'M'|'Q'|'H'}} [options]
 * @returns {{text: string, size: number, version: number, ecLevel: string, mask: number,
 *            modules: Uint8Array[], toString: () => string}}
 */
export function encodeQr(text, options = {}) {
  if (typeof text !== 'string' || !text) throw new Error('二维码内容不能为空')
  const ecLevel = options.ecLevel || 'M'
  if (EC_FORMAT_BITS[ecLevel] === undefined) throw new Error('纠错等级必须是 L、M、Q、H 之一')

  const bytes = utf8Bytes(text)
  const version = pickVersion(bytes.length, ecLevel)
  const codewords = buildCodewords(bytes, version, ecLevel)

  let best = null
  for (let mask = 0; mask < 8; mask += 1) {
    const matrix = buildMatrix(version, ecLevel, codewords, mask)
    const score = penaltyScore(matrix)
    if (!best || score < best.score) best = { matrix, mask, score }
  }

  const { size, modules } = best.matrix
  return {
    text,
    size,
    version,
    ecLevel,
    mask: best.mask,
    modules,
    // 供 Node 侧校验脚本 / 终端调试使用：每行一个字符串
    toString() {
      const lines = []
      for (let r = 0; r < size; r += 1) {
        let line = ''
        for (let c = 0; c < size; c += 1) line += modules[r][c] ? '██' : '  '
        lines.push(line)
      }
      return lines.join('\n')
    },
  }
}
