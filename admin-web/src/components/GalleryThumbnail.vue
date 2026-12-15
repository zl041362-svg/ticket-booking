<script setup>
import { onMounted, onUnmounted, ref } from 'vue'
import { fetchGalleryThumbnail } from '../api/admin-api.js'
import { adminSession } from '../services/admin-session.js'

const props = defineProps({ image: { type: Object, required: true } })
const src = ref('')
const failed = ref(false)
let disposed = false

onMounted(async () => {
  try {
    const blob = await fetchGalleryThumbnail(props.image.id, adminSession.token)
    if (!disposed) src.value = URL.createObjectURL(blob)
  } catch {
    failed.value = true
  }
})

onUnmounted(() => {
  disposed = true
  if (src.value) URL.revokeObjectURL(src.value)
})
</script>

<template>
  <div class="thumbnail">
    <img v-if="src && !failed" :src="src" :alt="image.alt" @error="failed = true" />
    <span v-else>{{ failed ? '暂无预览' : '加载中…' }}</span>
  </div>
</template>

<style scoped>
.thumbnail {
  aspect-ratio: 4 / 3; overflow: hidden; display: grid; place-items: center;
  border-radius: 9px; color: #50695b; background: #e9efe9; font-size: 13px;
}
img { width: 100%; height: 100%; object-fit: cover; min-height: 0; }
</style>
