<template>
  <view v-if="kind === 'loading'" class="card state">
    <view class="spinner"></view>
    <text class="state-title">{{ title || '加载中…' }}</text>
    <text v-if="message" class="state-sub">{{ message }}</text>
  </view>
  <view v-else class="card state">
    <text class="state-title" :class="{ error: kind === 'error' }">{{ title }}</text>
    <text v-if="message" class="state-sub">{{ message }}</text>
    <text v-if="detail" class="state-sub mono">{{ detail }}</text>
    <button v-if="retryText" class="btn primary" :disabled="busy" @tap="$emit('retry')">{{ retryText }}</button>
  </view>
</template>

<script>
export default {
  name: 'StateCard',
  props: {
    kind: { type: String, default: 'info' },
    title: { type: String, default: '' },
    message: { type: String, default: '' },
    detail: { type: String, default: '' },
    retryText: { type: String, default: '' },
    busy: { type: Boolean, default: false },
  },
  emits: ['retry'],
}
</script>
