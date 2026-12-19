<script setup>
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { decodeTicketImage } from '../utils/ticket-image.js'

const props = defineProps({ disabled: Boolean })
const emit = defineEmits(['detected', 'active'])
const video = ref(null)
const active = ref(false)
const message = ref('')
const failed = ref(false)
let generation = 0
let stream = null
let timer
let decoding = false
const intervalMs = 350

function release(media) {
  media?.getTracks().forEach(track => track.stop())
}

function stop(text = '', error = false) {
  generation++
  clearTimeout(timer)
  if (video.value) {
    video.value.pause()
    video.value.srcObject = null
  }
  const oldStream = stream
  stream = null
  release(oldStream)
  active.value = false
  message.value = text
  failed.value = error
  emit('active', false)
}

function explain(error) {
  switch (error?.name) {
    case 'NotAllowedError':
    case 'SecurityError': return '摄像头权限未获准，请检查浏览器授权。'
    case 'NotFoundError': return '未发现可用摄像头。'
    case 'NotReadableError':
    case 'AbortError': return '摄像头被占用或暂不可用。'
    default: return '无法打开摄像头。'
  }
}

async function start() {
  if (props.disabled || active.value || document.hidden) return
  if (!navigator.mediaDevices?.getUserMedia) {
    stop('当前环境无法使用摄像头，请使用本机地址或 HTTPS，或改用手输、图片识别。', true)
    return
  }
  const run = ++generation
  active.value = true
  failed.value = false
  message.value = '正在等待摄像头授权…'
  emit('active', true)
  try {
    const media = await navigator.mediaDevices.getUserMedia({
      audio: false,
      video: { width: { ideal: 1280 }, height: { ideal: 720 } },
    })
    if (run !== generation || document.hidden || !video.value) {
      release(media)
      if (run === generation) stop()
      return
    }
    stream = media
    const tracks = media.getVideoTracks()
    if (!tracks.length || tracks.some(track => track.readyState === 'ended')) {
      stop('摄像头已不可用，可改用手输或图片识别。', true)
      return
    }
    for (const track of tracks) {
      track.addEventListener('ended', () => {
        if (run === generation) stop('摄像头已断开或权限已撤回。可改用手输或图片识别。', true)
      }, { once: true })
    }
    video.value.srcObject = media
    await video.value.play()
    if (run !== generation) return
    if (document.hidden || props.disabled) {
      stop()
      return
    }
    message.value = '请将一张电子票二维码对准摄像头'
    scan(run)
  } catch (error) {
    if (run === generation) stop(explain(error) + ' 可改用手输或图片识别。', true)
  }
}

async function scan(run) {
  if (run !== generation || !active.value) return
  if (document.hidden || props.disabled) {
    stop()
    return
  }
  const element = video.value
  if (!decoding && element?.videoWidth && element.videoHeight && element.readyState >= 2) {
    decoding = true
    try {
      const canvas = document.createElement('canvas')
      const scale = Math.min(1, 1280 / Math.max(element.videoWidth, element.videoHeight))
      canvas.width = Math.max(1, Math.round(element.videoWidth * scale))
      canvas.height = Math.max(1, Math.round(element.videoHeight * scale))
      const context = canvas.getContext('2d', { willReadFrequently: true })
      context.drawImage(element, 0, 0, canvas.width, canvas.height)
      const found = await decodeTicketImage(context.getImageData(0, 0, canvas.width, canvas.height))
      if (run !== generation) return
      if (document.hidden || props.disabled) {
        stop()
        return
      }
      if (found.total === 1 && found.tickets.length === 1) {
        stop('已识别一张电子票，请核对预览后确认。')
        emit('detected', found.tickets[0])
        return
      }
      message.value = found.total > 1 ? '检测到多个二维码，请仅对准一张电子票。'
        : found.total === 1 ? '当前二维码不是电子票码，请重新对准。'
          : '未识别到二维码，请调整距离或光线。'
    } catch {
      if (run === generation) stop('视频帧解码失败，可改用手输或图片识别。', true)
      return
    } finally {
      decoding = false
    }
  }
  if (run === generation) timer = setTimeout(() => scan(run), intervalMs)
}

function onHidden() {
  if (document.hidden && active.value) stop('页面已离开前台，扫码已停止。')
}

function onPageHide() { stop() }
onMounted(() => {
  document.addEventListener('visibilitychange', onHidden)
  window.addEventListener('pagehide', onPageHide)
})
watch(() => props.disabled, disabled => {
  if (disabled && active.value) stop()
})
onUnmounted(() => {
  document.removeEventListener('visibilitychange', onHidden)
  window.removeEventListener('pagehide', onPageHide)
  stop()
})
defineExpose({ start, stop })
</script>

<template>
  <section class="panel" aria-labelledby="camera-title">
    <div class="panel-head">
      <div>
        <h2 id="camera-title">摄像头扫码</h2>
        <p>仅在本机识别视频画面，识别成功后由核销员确认。</p>
      </div>
    </div>
    <video v-show="active" ref="video" class="camera-view" playsinline muted autoplay aria-label="摄像头预览"></video>
    <div class="form-actions">
      <button v-if="!active" type="button" :disabled="disabled" @click="start">开启摄像头扫码</button>
      <button v-else type="button" class="secondary" @click="stop()">停止扫码</button>
    </div>
    <p v-if="message" :class="failed ? 'notice error' : 'notice'" :role="failed ? 'alert' : 'status'">{{ message }}</p>
  </section>
</template>

<style scoped>
.camera-view { display: block; width: 100%; max-height: 360px; border-radius: 12px; background: #17241e; object-fit: contain; }
</style>
