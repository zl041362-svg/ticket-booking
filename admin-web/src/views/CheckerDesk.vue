<script setup>
import { computed, nextTick, onUnmounted, ref, shallowRef, watch } from 'vue'
import AdminError from '../components/AdminError.vue'
import TicketCamera from '../components/TicketCamera.vue'
import { isRequestId, newRequestId } from '../utils/admin-validate.js'
import { formatDateTime } from '../utils/admin-format.js'
import {
  checkerSession, expireCheckerSession, onCheckerSessionExpired, signInChecker, signOutChecker,
  rememberRedemption, pendingRedemptionFor, forgetRedemption, cancelCheckerSignIn,
} from '../services/checker-session.js'
import {
  confirmRedemption, fetchRedemptionByRequest, previewRedemption,
} from '../api/checker-api.js'
import { decodeTicketImage } from '../utils/ticket-image.js'
import { isTicketCode, normalizeTicketCode } from '../utils/ticket-code.js'

const ticketStatusLabels = { UNUSED: '未使用', USED: '已核销', VOID: '已作废' }
const MAX_IMAGE_BYTES = 8 * 1024 * 1024

const username = ref('')
const password = ref('')
const loggingIn = ref(false)
const loginError = ref('')

const codeInput = ref('')
const preview = ref(null)
const previewError = ref(null)
const previewing = ref(false)

const requestId = ref(newRequestId('m23-rd'))
const copying = ref(false)
const copyNotice = ref('')
const confirming = ref(false)
const confirmError = ref(null)
const pendingConfirm = shallowRef(null)

const result = ref(null)
const resultRecovered = ref(false)

const fileInput = ref(null)
const imageName = ref('')
const imageSize = ref(0)
const imageUrl = ref('')
const decoding = ref(false)
const decodeMessage = ref('')
const decodeError = ref('')
const camera = ref(null)
const cameraActive = ref(false)
const cameraTicket = ref(false)
let disposed = false
let entryVersion = 0

const hasGrants = computed(() => checkerSession.authorizedAttractionCodes.length > 0)
const entryLocked = computed(() => previewing.value || confirming.value || decoding.value || !!pendingConfirm.value)
const cameraLocked = computed(() => !hasGrants.value || entryLocked.value || !!preview.value || !!result.value)
const ticketStatusLabel = computed(() => (
  preview.value ? (ticketStatusLabels[preview.value.ticketStatus] ?? preview.value.ticketStatus) : ''
))

function handleApiError(error, phase) {
  if (error.status === 401) {
    expireCheckerSession(phase === 'confirm'
      ? '核销员登录已失效，请重新登录；登录后将自动找回本次核销结果。'
      : '核销员登录已失效，请重新登录。')
    return true
  }
  return false
}

const stopExpiryListener = onCheckerSessionExpired(() => {
  entryVersion++
  camera.value?.stop()
  cameraActive.value = false
  cameraTicket.value = false
  codeInput.value = ''
  clearDecoded()
  preview.value = null
  previewError.value = null
  result.value = null
  previewing.value = false
  decoding.value = false
})

async function signIn() {
  if (loggingIn.value || confirming.value) return
  loginError.value = ''
  const name = username.value.trim()
  if (!name || !password.value) {
    loginError.value = '请输入核销员账号与口令。'
    return
  }
  loggingIn.value = true
  try {
    await signInChecker(name, password.value)
  } catch (error) {
    loginError.value = error.status === 401
      ? '账号或口令不正确，或该账号不是核销员（核销员入口不接受管理员/游客账号）。'
      : (error.message || '登录失败，请重试。')
  } finally {
    password.value = ''
    loggingIn.value = false
  }
}

async function signOut() {
  if (loggingIn.value || confirming.value) return
  camera.value?.stop()
  loginError.value = ''
  try {
    await signOutChecker()
  } catch (error) {
    loginError.value = `退出失败。${error.message}`
    return
  }
  resetWorkbench()
}

function resetWorkbench() {
  entryVersion++
  camera.value?.stop()
  cameraTicket.value = false
  previewing.value = false
  decoding.value = false
  codeInput.value = ''
  preview.value = null
  previewError.value = null
  confirmError.value = null
  result.value = null
  resultRecovered.value = false
  pendingConfirm.value = null
  requestId.value = newRequestId('m23-rd')
  clearDecoded()
}

async function previewTicket(raw = codeInput.value, fromCamera = false) {
  if (!checkerSession.token || !hasGrants.value || entryLocked.value) return
  if (cameraActive.value) camera.value?.stop()
  cameraTicket.value = fromCamera
  const token = checkerSession.token
  const version = ++entryVersion
  const normalized = normalizeTicketCode(raw)
  codeInput.value = normalized
  previewError.value = null
  confirmError.value = null
  preview.value = null
  result.value = null
  resultRecovered.value = false
  requestId.value = newRequestId('m23-rd')
  if (!isTicketCode(normalized)) {
    previewError.value = '票码格式无效：应以 ET- 开头，后接 32 位十六进制（0-9 / A-F）。'
    return
  }
  previewing.value = true
  try {
    const value = await previewRedemption(normalized, token)
    if (version === entryVersion && checkerSession.token === token && !disposed) {
      if (fromCamera && (!value.ordinal || !value.ticketCount)) {
        previewError.value = '核销预览缺少本单票序，请刷新或检查后端版本后重新扫码。'
      } else preview.value = value
    }
  } catch (error) {
    if (version === entryVersion && checkerSession.token === token && !disposed && !handleApiError(error, 'preview')) {
      previewError.value = error
    }
  } finally {
    if (version === entryVersion) previewing.value = false
  }
}

function onCameraTicket(code) {
  clearDecoded()
  previewTicket(code, true)
}

async function copyRequestId() {
  copying.value = true
  copyNotice.value = ''
  try {
    await navigator.clipboard.writeText(requestId.value)
    copyNotice.value = '已复制'
  } catch {
    copyNotice.value = '复制失败，请手动选择'
  } finally {
    copying.value = false
    setTimeout(() => { copyNotice.value = '' }, 2500)
  }
}

async function confirmTicket() {
  if (!checkerSession.token || !preview.value?.canConfirm || entryLocked.value) return
  if (!isRequestId(requestId.value)) {
    confirmError.value = '请求标识格式无效，请刷新页面后重试。'
    return
  }
  const payload = { ticketCode: preview.value.ticketCode, requestId: requestId.value, username: checkerSession.username }
  const token = checkerSession.token
  pendingConfirm.value = payload
  payload.fromCamera = cameraTicket.value
  rememberRedemption(payload)
  confirmError.value = null
  confirming.value = true
  try {
    const receipt = await confirmRedemption(payload.ticketCode, payload.requestId, token)
    if (currentConfirmation(payload, token)) acceptReceipt(receipt, false)
  } catch (error) {
    if (currentConfirmation(payload, token)) await handleConfirmError(error, payload)
  } finally {
    confirming.value = false
  }
}

function currentConfirmation(payload, token) {
  return !disposed && !!token && checkerSession.token === token &&
    checkerSession.username === payload.username && pendingConfirm.value === payload
}

function acceptReceipt(receipt, recovered) {
  result.value = receipt
  resultRecovered.value = recovered
  forgetRedemption(pendingConfirm.value)
  pendingConfirm.value = null
  confirmError.value = null
  preview.value = null
  requestId.value = newRequestId('m23-rd')
}

async function handleConfirmError(error, payload) {
  if (error.status === 401) {
    handleApiError(error, 'confirm')
    return
  }
  if (error.status === 409) {
    forgetRedemption(payload)
    pendingConfirm.value = null
    confirmError.value = error
    preview.value = null
    return
  }
  if (error.status === 403 || error.status === 404 || error.status === 400) {
    forgetRedemption(payload)
    pendingConfirm.value = null
    confirmError.value = error
    preview.value = null
    return
  }
  // 超时、网络中断、5xx：先按原请求标识查回，查到即视为成功，不重复提交。
  confirmError.value = '核销结果待确认，正在按原请求标识查询…'
  const recovered = await recoverByRequest(payload.requestId)
  if (!recovered && pendingConfirm.value === payload && checkerSession.token) {
    confirmError.value = new Error('未查到该请求标识的核销凭证。可用原请求标识重试，不会重复核销。')
  }
}

async function recoverByRequest(id) {
  const payload = pendingConfirm.value
  const token = checkerSession.token
  if (!payload || payload.requestId !== id || !currentConfirmation(payload, token)) return false
  try {
    const receipt = await fetchRedemptionByRequest(id, token)
    if (!currentConfirmation(payload, token)) return false
    if (receipt.ticketCode !== payload.ticketCode) {
      confirmError.value = '找回的凭证与本次票码不一致，请核对请求标识。'
      return false
    }
    acceptReceipt(receipt, true)
    return true
  } catch (error) {
    if (!currentConfirmation(payload, token)) return false
    if (error.status === 401) {
      handleApiError(error, 'confirm')
      return true
    }
    if (error.status === 404) return false
    confirmError.value = error
    return false
  }
}

async function retryWithOriginalRequest() {
  const payload = pendingConfirm.value
  const token = checkerSession.token
  if (!payload || confirming.value || !currentConfirmation(payload, token)) return
  confirming.value = true
  confirmError.value = null
  try {
    const receipt = await confirmRedemption(
      payload.ticketCode, payload.requestId, token,
    )
    if (currentConfirmation(payload, token)) acceptReceipt(receipt, false)
  } catch (error) {
    if (currentConfirmation(payload, token)) await handleConfirmError(error, payload)
  } finally {
    confirming.value = false
  }
}

async function queryOriginalRequest() {
  if (!pendingConfirm.value || confirming.value) return
  confirming.value = true
  try {
    const found = await recoverByRequest(pendingConfirm.value.requestId)
    if (!found) confirmError.value = new Error('未查到该请求标识的核销凭证；可稍后再查或确认后重试。')
  } finally {
    confirming.value = false
  }
}

function clearDecoded() {
  decodeMessage.value = ''
  decodeError.value = ''
  imageName.value = ''
  imageSize.value = 0
  if (imageUrl.value) {
    URL.revokeObjectURL(imageUrl.value)
    imageUrl.value = ''
  }
}

function openFilePicker() {
  if (!checkerSession.token || !hasGrants.value || entryLocked.value || cameraActive.value) return
  fileInput.value?.click()
}

async function onFileSelected(event) {
  const file = event.target?.files?.[0]
  if (event.target) event.target.value = ''
  if (!file || !checkerSession.token || !hasGrants.value || entryLocked.value || cameraActive.value) return
  const version = ++entryVersion
  clearDecoded()
  preview.value = null
  previewError.value = null
  result.value = null
  if (!file.type.startsWith('image/')) {
    decodeError.value = '请选择图片文件（PNG、JPEG、WebP）。'
    return
  }
  if (file.size > MAX_IMAGE_BYTES) {
    decodeError.value = '图片超过 8 MB，请压缩或重新截图后再试。'
    return
  }
  imageName.value = file.name
  imageSize.value = file.size
  imageUrl.value = URL.createObjectURL(file)
  decoding.value = true
  try {
    const found = await decodeTicketImage(file)
    if (version === entryVersion && checkerSession.token && !disposed) {
      decoding.value = false
      applyDecoded(found)
    }
  } catch (error) {
    if (version === entryVersion) decodeError.value = `图片解码失败：${error.message || '未知错误'}。请更换图片后重试。`
  } finally {
    if (version === entryVersion) decoding.value = false
  }
}

function applyDecoded(found) {
  if (found.total === 0) {
    decodeError.value = '未识别到二维码。请确认二维码完整、清晰且未被遮挡后重试。'
    return
  }
  if (found.total > 1) {
    decodeError.value = `检测到 ${found.total} 个二维码，请重选只包含一张电子票二维码的图片。`
    return
  }
  if (found.tickets.length === 1) {
    decodeMessage.value = '已识别 1 个票码，已自动进入预览。'
    previewTicket(found.tickets[0])
    return
  }
  decodeError.value = '识别到 1 个二维码，但不是电子票码（应以 ET- 开头）。'
}

async function resetForNext() {
  if (entryLocked.value) return
  const scanNext = cameraTicket.value
  codeInput.value = ''
  preview.value = null
  previewError.value = null
  confirmError.value = null
  result.value = null
  resultRecovered.value = false
  pendingConfirm.value = null
  requestId.value = newRequestId('m23-rd')
  clearDecoded()
  cameraTicket.value = false
  if (scanNext) {
    await nextTick()
    if (checkerSession.token && hasGrants.value && !cameraLocked.value) camera.value?.start()
  }
}

function cancelPreview() {
  if (entryLocked.value) return
  preview.value = null
}

watch(() => checkerSession.token, async (token) => {
  if (!token) return
  resetWorkbench()
  pendingConfirm.value = pendingRedemptionFor(checkerSession.username)
  if (pendingConfirm.value) {
    cameraTicket.value = pendingConfirm.value.fromCamera
    requestId.value = pendingConfirm.value.requestId
    await queryOriginalRequest()
  }
}, { immediate: true })

onUnmounted(() => {
  disposed = true
  entryVersion++
  if (loggingIn.value) cancelCheckerSignIn()
  stopExpiryListener()
  if (imageUrl.value) URL.revokeObjectURL(imageUrl.value)
})
</script>

<template>
  <section aria-labelledby="checker-title">
    <header class="page-header">
      <div>
        <h1 id="checker-title">核销台</h1>
        <p>核销员独立登录。可手输票码、导入二维码图片或摄像头扫码，预览后确认核销。</p>
      </div>
      <span class="zone">北京时间 <small>UTC+8</small></span>
    </header>

    <form v-if="!checkerSession.token" class="panel checker-login" @submit.prevent="signIn">
      <h2>核销员登录</h2>
      <p class="muted">仅核销员账号可登录，与管理员登录相互独立；登录状态只保存在当前页面内存中。</p>
      <p v-if="checkerSession.notice" class="notice error" role="alert">{{ checkerSession.notice }}</p>
      <div class="field">
        <label for="checker-username">核销员账号</label>
        <input id="checker-username" v-model="username" autocomplete="username" autocapitalize="off"
          spellcheck="false" maxlength="24" :disabled="loggingIn" required />
      </div>
      <div class="field">
        <label for="checker-password">口令</label>
        <input id="checker-password" v-model="password" type="password" autocomplete="current-password"
          :disabled="loggingIn" required />
      </div>
      <p v-if="loginError" class="field-error" role="alert">{{ loginError }}</p>
      <button type="submit" :disabled="loggingIn || confirming">{{ loggingIn ? '登录中…' : '进入核销台' }}</button>
    </form>

    <template v-else>
      <div class="checker-account">
        <div>
          <span>当前核销员：<strong>{{ checkerSession.username }}</strong></span>
          <span v-if="checkerSession.authorizedAttractionCodes.length" class="grant-list">
            授权景点：{{ checkerSession.authorizedAttractionCodes.join('、') }}
          </span>
          <span v-else class="grant-empty">尚未授权任何景点</span>
        </div>
        <button class="secondary" type="button" :disabled="loggingIn || confirming" @click="signOut">退出登录</button>
      </div>

      <p v-if="!hasGrants" class="notice warn">当前账号未授权任何景点，无法预览或核销票码。请联系管理员分配授权后再试。</p>
      <p v-if="checkerSession.notice" class="notice error" role="alert">{{ checkerSession.notice }}</p>

      <div class="entry-grid">
        <section class="panel" aria-labelledby="manual-title">
          <div class="panel-head">
            <div>
              <h2 id="manual-title">手输票码</h2>
              <p>票码格式 ET- 加 32 位十六进制，自动去空白并转大写。</p>
            </div>
          </div>
          <form class="search" @submit.prevent="previewTicket()">
            <div class="field">
              <label for="ticket-code">电子票码</label>
              <input id="ticket-code" v-model="codeInput" maxlength="64" spellcheck="false"
                autocomplete="off" autocapitalize="characters" placeholder="ET-1A2B3C4D5E6F..."
                :disabled="entryLocked || cameraActive || !hasGrants" />
            </div>
            <button type="submit" :disabled="entryLocked || cameraActive || !hasGrants">
              {{ previewing ? '预览中…' : '预览票码' }}
            </button>
          </form>
        </section>

        <section class="panel" aria-labelledby="image-title">
          <div class="panel-head">
            <div>
              <h2 id="image-title">二维码图片</h2>
              <p>图片只在当前浏览器内解码，不上传服务器，也不访问外部网络。</p>
            </div>
          </div>
          <input ref="fileInput" class="visually-hidden" type="file"
            accept="image/png,image/jpeg,image/webp,image/gif" @change="onFileSelected" />
          <div class="image-actions">
            <button type="button" class="secondary" :disabled="entryLocked || cameraActive || !hasGrants" @click="openFilePicker">
              {{ decoding ? '解码中…' : '选择二维码图片' }}
            </button>
            <span v-if="imageName" class="muted">{{ imageName }} · {{ Math.ceil(imageSize / 1024) }} KB</span>
          </div>
          <img v-if="imageUrl" :src="imageUrl" alt="待解码的二维码图片预览" class="image-preview" />
          <p v-if="decoding" class="muted" role="status">正在本机解码图片…</p>
          <p v-if="decodeError" class="notice error" role="alert">{{ decodeError }}</p>
          <p v-else-if="decodeMessage" class="notice" role="status">{{ decodeMessage }}</p>
        </section>
        <TicketCamera ref="camera" class="camera-panel" :disabled="cameraLocked" @active="cameraActive = $event" @detected="onCameraTicket" />
      </div>

      <AdminError v-if="previewError" title="预览失败" :error="previewError" />

      <section v-if="preview" class="panel preview-panel" aria-labelledby="preview-title">
        <div class="panel-head">
          <div>
            <h2 id="preview-title">票面预览</h2>
            <p>{{ preview.attractionName }}（{{ preview.attractionCode }}）· 订单 {{ preview.orderNo }}</p>
          </div>
          <span class="badge" :class="preview.canConfirm ? 'is-ok' : 'is-blocked'">
            {{ preview.canConfirm ? '可核销' : '不可核销' }}
          </span>
        </div>

        <dl class="preview-grid">
          <div><dt>景点</dt><dd>{{ preview.attractionName }}（{{ preview.attractionCode }}）</dd></div>
          <div><dt>订单号</dt><dd><code>{{ preview.orderNo }}</code></dd></div>
          <div v-if="preview.ordinal"><dt>本单票序</dt><dd>第 {{ preview.ordinal }} / {{ preview.ticketCount }} 张</dd></div>
          <div><dt>入园时段</dt><dd>{{ formatDateTime(preview.startsAt) }} 至 {{ formatDateTime(preview.endsAt) }}</dd></div>
          <div><dt>票状态</dt><dd>{{ ticketStatusLabel }}<span class="ticket-code">{{ preview.ticketCode }}</span></dd></div>
        </dl>
        <div v-for="(restriction,i) in preview.restrictions||[]" :key="i" class="notice">
          <strong>{{restriction.kind==='SALES_PAUSE'?'暂停销售':'临时闭园'}}</strong>
          <p>{{formatDateTime(restriction.start)}} 至 {{formatDateTime(restriction.end)}} · {{restriction.reason}}</p>
          <p>{{restriction.notice}}</p>
        </div>

        <div v-if="!preview.canConfirm" class="notice error" role="alert">
          <strong>当前不可核销</strong>
          <p>{{ preview.detail || '当前状态不允许核销。' }}<span v-if="preview.code" class="error-code">{{ preview.code }}</span></p>
          <button class="secondary" type="button" :disabled="entryLocked" @click="previewTicket(preview.ticketCode, cameraTicket)">重新预览</button>
          <button class="secondary" type="button" :disabled="entryLocked" @click="resetForNext">{{ cameraTicket ? '扫描下一张' : '继续核销下一张' }}</button>
        </div>

        <div v-else class="confirm-box">
          <p class="confirm-note">确认后该票立即标记为已核销，不可撤销；请核对景点、场次与票状态。</p>
          <p class="request-line">
            请求标识 <code>{{ requestId }}</code>
            <button class="secondary small" type="button" :disabled="copying || confirming" @click="copyRequestId">
              {{ copyNotice || '复制' }}
            </button>
          </p>
          <div class="form-actions">
            <button type="button" :disabled="entryLocked" @click="confirmTicket">
              {{ confirming ? '确认中…' : '确认核销' }}
            </button>
            <button class="secondary" type="button" :disabled="entryLocked" @click="cancelPreview">取消</button>
          </div>
        </div>
      </section>

      <AdminError v-if="confirmError" title="确认核销失败" :error="confirmError">
        <div v-if="pendingConfirm" class="form-actions">
          <button class="secondary" type="button" :disabled="confirming" @click="queryOriginalRequest">按原请求标识查询</button>
          <button class="secondary" type="button" :disabled="confirming" @click="retryWithOriginalRequest">用原标识重试</button>
        </div>
      </AdminError>

      <section v-if="result" class="panel result-panel" aria-labelledby="result-title">
        <div class="panel-head">
          <div>
            <h2 id="result-title">{{ result.replayed ? '重放结果（首次凭证）' : '核销成功' }}</h2>
            <p v-if="resultRecovered">按原请求标识查询到已提交的凭证，本次没有重复核销。</p>
            <p v-else-if="result.replayed">同一请求标识的首次凭证，未重复核销。</p>
            <p v-else>该票已标记为已核销，请指引游客使用下一张。</p>
          </div>
          <span class="badge" :class="result.replayed ? 'is-replay' : 'is-ok'">
            {{ result.replayed ? '重放' : '已核销' }}
          </span>
        </div>
        <dl class="result-grid">
          <div><dt>核销凭证</dt><dd><code>{{ result.redemptionNo }}</code></dd></div>
          <div><dt>使用进度</dt><dd class="progress">{{ result.usedCount }}/{{ result.ticketCount }}</dd></div>
          <div><dt>票码</dt><dd><code>{{ result.ticketCode }}</code></dd></div>
          <div><dt>订单号</dt><dd><code>{{ result.orderNo }}</code></dd></div>
          <div><dt>景点</dt><dd>{{ result.attractionCode }}</dd></div>
          <div><dt>核销员</dt><dd>{{ result.checkerUsername }}</dd></div>
          <div><dt>核销时间</dt><dd><time :datetime="result.redeemedAt">{{ formatDateTime(result.redeemedAt) }}</time></dd></div>
          <div><dt>请求标识</dt><dd><code>{{ result.requestId }}</code></dd></div>
        </dl>
        <div class="form-actions">
          <button type="button" @click="resetForNext">{{ cameraTicket ? '扫描下一张' : '继续核销下一张' }}</button>
          <button class="secondary" type="button" @click="previewTicket(result.ticketCode, cameraTicket)">查看本票当前状态</button>
        </div>
      </section>
    </template>
  </section>
</template>

<style scoped>
.checker-login {
  display: grid; gap: 15px; width: min(100%, 460px); margin-top: 22px;
}
.checker-login h2 { font-size: 21px; }
.checker-login button { justify-self: start; min-width: 120px; }
.checker-account {
  display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between;
  gap: 10px; margin-top: 18px; padding: 12px 16px; border: 1px solid #dce6df;
  border-radius: 12px; background: #f7faf7; color: #3c5849; font-size: 14px;
}
.checker-account strong { color: #1d4936; }
.checker-account .secondary { margin: 0; }
.grant-list { margin-left: 12px; color: #4e6558; }
.grant-empty { margin-left: 12px; color: #8a5a4b; }
.entry-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; margin-top: 16px; }
.entry-grid .panel { margin: 0; }
.camera-panel { grid-column: 1 / -1; }
.search { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 12px; }
.search .field { flex: 1 1 240px; }
.search button { margin: 0; }
.image-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; }
.image-actions .secondary { margin: 0; }
.image-preview {
  display: block; max-width: min(100%, 320px); max-height: 220px; margin-top: 14px;
  border: 1px solid #dce6df; border-radius: 10px; object-fit: contain; background: #fff;
}
.preview-panel, .result-panel { margin-top: 16px; }
.badge {
  display: inline-block; padding: 4px 10px; border-radius: 7px;
  font-size: 13px; font-weight: 650; white-space: nowrap;
}
.badge.is-ok { background: #dcecdd; color: #1d4936; }
.badge.is-blocked { background: #fbe4dc; color: #8a2f18; }
.badge.is-replay { background: #f3ebd0; color: #624a16; }
.preview-grid {
  display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 13px 22px;
  margin: 16px 0 0; padding: 14px 16px; background: #f2f6f2; border-radius: 10px;
}
.preview-grid dt, .result-grid dt { color: #4e6558; font-size: 13px; }
.preview-grid dd, .result-grid dd { margin-top: 3px; font-weight: 650; line-height: 1.55; overflow-wrap: anywhere; }
.ticket-code { margin-left: 8px; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 13px; font-weight: 500; color: #375447; }
.error-code { margin-left: 8px; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
.confirm-box { margin-top: 16px; padding-top: 14px; border-top: 1px solid #e3ebe5; }
.confirm-note { color: #5b4a16; font-size: 14px; line-height: 1.6; }
.request-line { margin-top: 12px; color: #3c5849; font-size: 13px; line-height: 1.8; overflow-wrap: anywhere; }
.request-line code { overflow-wrap: anywhere; }
.request-line .small { margin-left: 8px; }
.result-grid {
  display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 13px 20px;
  margin: 16px 0 0; padding: 14px 16px; background: #f2f6f2; border-radius: 10px;
}
.result-grid .progress { color: #1d4936; font-size: 20px; }
.visually-hidden {
  position: absolute; width: 1px; height: 1px; margin: -1px; padding: 0;
  overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; border: 0;
}
@media (max-width: 900px) {
  .entry-grid { grid-template-columns: minmax(0, 1fr); }
  .result-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 600px) {
  .preview-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
