<script setup>
import { computed } from 'vue'

const props = defineProps({
  error: { type: [String, Object], default: null },
  title: { type: String, default: '操作失败' },
})

const message = computed(() => {
  if (!props.error) return ''
  return typeof props.error === 'string' ? props.error : (props.error.message || '操作失败，请重试。')
})

const meta = computed(() => {
  const error = props.error
  if (!error || typeof error === 'string' || !error.status) return ''
  const parts = [`HTTP ${error.status}`]
  if (error.code) parts.push(error.code)
  if (error.notImplemented) parts.push('接口尚未上线')
  return parts.join(' · ')
})
</script>

<template>
  <div v-if="message" class="notice error" role="alert">
    <strong>{{ title }}</strong>
    <p>{{ message }}</p>
    <p v-if="meta" class="error-meta">{{ meta }}</p>
    <slot />
  </div>
</template>
