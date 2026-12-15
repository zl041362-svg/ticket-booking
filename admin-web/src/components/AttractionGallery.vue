<script setup>
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { fetchGallery, updateGallery, uploadGalleryImage } from '../api/admin-api.js'
import { adminSession } from '../services/admin-session.js'
import { newRequestId } from '../utils/admin-validate.js'
import AdminError from './AdminError.vue'
import GalleryThumbnail from './GalleryThumbnail.vue'

const props = defineProps({ code: { type: String, required: true }, name: String })
const limit = 8
const version = ref(null)
const shown = ref([])
const hidden = ref([])
const coverId = ref(null)
const rows = computed(() => [...shown.value, ...hidden.value])
const payload = computed(() => ({
  version: version.value,
  coverId: coverId.value,
  images: shown.value.map(({ id, alt }) => ({ id, alt: alt.trim() })),
}))
const snapshot = ref('')
const dirty = computed(() => !!snapshot.value && snapshot.value !== JSON.stringify(payload.value))
const busy = ref('')
const stale = ref(false)
const error = ref(null)
const note = ref('')
const locked = computed(() => !!busy.value || stale.value || version.value === null)
let pending

function replaceGallery(data) {
  version.value = data.version
  shown.value = data.images.filter(item => item.status === 'PUBLISHED')
  hidden.value = data.images.filter(item => item.status !== 'PUBLISHED')
  coverId.value = data.coverId ?? shown.value[0]?.id ?? null
  snapshot.value = JSON.stringify(payload.value)
  stale.value = false
  pending = null
}

function begin(action) {
  busy.value = action
  error.value = null
  note.value = ''
}

async function reload() {
  if (busy.value || (dirty.value && !stale.value && !window.confirm('刷新会放弃未保存的相册改动，继续吗？'))) return
  begin('reload')
  try {
    replaceGallery(await fetchGallery(props.code, adminSession.token))
  } catch (cause) {
    error.value = cause
  } finally {
    busy.value = ''
  }
}

const picker = ref(null)
const preview = ref('')
const ready = ref(false)
const fields = ref({ alt: '', source: '', license: '', usage: 'DEMO' })

function clearPreview() {
  if (preview.value) URL.revokeObjectURL(preview.value)
  preview.value = ''
  ready.value = false
}

function chooseFile() {
  clearPreview()
  error.value = null
  note.value = ''
  const file = picker.value.files[0]
  if (!file) return
  if (!['image/jpeg', 'image/png', 'image/webp'].includes(file.type) || file.size > 5 * 1024 * 1024) {
    error.value = '请选择不超过 5 MB 的 JPEG、PNG 或 WebP 图片。'
    picker.value.value = ''
    return
  }
  preview.value = URL.createObjectURL(file)
}

function invalidPreview() {
  clearPreview()
  picker.value.value = ''
  error.value = '无法预览，请检查图片内容是否完整。'
}

async function upload() {
  if (locked.value || !ready.value) return
  const body = new FormData()
  body.append('file', picker.value.files[0])
  for (const [key, value] of Object.entries(fields.value)) {
    if (!value.trim()) {
      error.value = '请填写替代文字、图片来源和使用授权。'
      return
    }
    body.append(key, value.trim())
  }
  begin('upload')
  try {
    await uploadGalleryImage(props.code, body, adminSession.token)
    if (!picker.value) return
    clearPreview()
    picker.value.value = ''
    fields.value = { alt: '', source: '', license: '', usage: 'DEMO' }
    note.value = '草稿已上传。点击“加入展示”，再保存相册。'
    const data = await fetchGallery(props.code, adminSession.token)
    if (version.value !== data.version) {
      replaceGallery(data)
      error.value = '相册已被其他管理员修改，已刷新至最新版本。请重新核对展示顺序。'
    } else {
      // 上传不改变相册版本，同版本只补充新草稿，保留本地编排。
      const known = new Set(rows.value.map(item => item.id))
      hidden.value.unshift(...data.images.filter(item => item.status === 'DRAFT' && !known.has(item.id)))
    }
  } catch (cause) {
    if (note.value) {
      stale.value = true
      note.value = '草稿已上传，请刷新相册查看，无需再次上传。'
    }
    error.value = cause
  } finally {
    busy.value = ''
  }
}

function toggle(index) {
  if (index < shown.value.length) {
    const [removed] = shown.value.splice(index, 1)
    hidden.value.unshift(removed)
    if (removed.id === coverId.value) {
      coverId.value = shown.value[index]?.id ?? shown.value[0]?.id ?? null
    }
  } else if (shown.value.length < limit) {
    const [added] = hidden.value.splice(index - shown.value.length, 1)
    shown.value.push(added)
    coverId.value ??= added.id
  }
}

function move(index, delta) {
  const [item] = shown.value.splice(index, 1)
  shown.value.splice(index + delta, 0, item)
}

async function save() {
  if (locked.value || !dirty.value) return
  if (payload.value.images.some(item => !item.alt)) {
    error.value = '请为每张展示图片填写替代文字。'
    return
  }
  begin('save')
  try {
    const key = JSON.stringify(payload.value)
    if (key !== pending?.key) pending = { key, requestId: newRequestId('gallery') }
    const data = await updateGallery(props.code, { ...payload.value, requestId: pending.requestId }, adminSession.token)
    replaceGallery(data)
    note.value = '相册已保存，当前展示 ' + shown.value.length + ' 张图片。'
  } catch (cause) {
    error.value = cause
    if (cause.status === 409) {
      stale.value = true
      try {
        replaceGallery(await fetchGallery(props.code, adminSession.token))
        error.value = '相册版本冲突，本次修改未覆盖已有数据。已刷新至最新版本，请重新编辑。'
      } catch {
        error.value = '相册版本冲突，暂时无法读取最新数据。请刷新相册后再编辑。'
      }
    }
  } finally {
    busy.value = ''
  }
}

watch(payload, () => {
  if (!busy.value) note.value = ''
}, { flush: 'sync' })
onMounted(reload)
onUnmounted(clearPreview)
</script>

<template>
  <section class="panel gallery" aria-labelledby="gallery-title" :aria-busy="!!busy">
    <div class="panel-head">
      <div>
        <h2 id="gallery-title">景点相册 · {{ name }}</h2>
        <p>{{ code }} <span v-if="version !== null">· 版本 {{ version }}</span> · 上传后先存为草稿，保存相册后游客才能看到。</p>
      </div>
      <button id="gallery-reload" class="secondary" type="button" :disabled="!!busy" @click="reload">
        {{ busy === 'reload' ? '刷新中…' : '刷新相册' }}
      </button>
    </div>

    <form @submit.prevent="upload">
      <fieldset class="upload" :disabled="locked">
        <div class="preview">
          <img v-if="preview" :key="preview" :src="preview" alt="待上传图片预览"
            @load="ready = true" @error="invalidPreview" />
          <span v-else>选图后在此预览</span>
        </div>
        <div class="form-grid">
          <label class="field form-wide">选择图片
            <input id="gallery-file" ref="picker" type="file" accept="image/jpeg,image/png,image/webp"
              required @change="chooseFile" />
            <span class="form-hint">JPEG、PNG 或 WebP，每张不超过 5 MB。</span>
          </label>
          <label class="field form-wide">替代文字
            <input id="gallery-alt" v-model="fields.alt" maxlength="120" placeholder="简述画面，如晨雾中的湖心亭" required />
          </label>
          <label class="field">图片来源
            <input id="gallery-source" v-model="fields.source" maxlength="255" placeholder="作者或原始出处" required />
          </label>
          <label class="field">使用授权
            <input id="gallery-license" v-model="fields.license" maxlength="255" placeholder="授权方式及范围" required />
          </label>
          <label class="field">素材用途
            <select id="gallery-usage" v-model="fields.usage">
              <option value="DEMO">演示素材</option>
              <option value="PUBLIC">正式发布素材</option>
            </select>
          </label>
          <button id="gallery-upload" type="submit" :disabled="!ready">
            {{ busy === 'upload' ? '上传中…' : '上传为草稿' }}
          </button>
        </div>
      </fieldset>
    </form>

    <AdminError v-if="error" title="相册提示" :error="error" />
    <p v-if="note" class="notice success" role="status">{{ note }}</p>

    <fieldset v-if="version !== null" :disabled="locked">
      <div class="toolbar">
        <div>
          <h3>展示顺序 <span class="count">{{ shown.length }} / {{ limit }}</span></h3>
          <p class="form-hint" v-if="!shown.length">当前使用默认封面，可从下方选择图片。</p>
          <p class="form-hint" v-else-if="shown.length >= limit">已达展示上限，撤下一张后即可加入其他图片。</p>
          <p class="form-hint" v-else>撤下封面后自动选用下一张，撤下的图片仍可恢复。</p>
        </div>
        <div class="actions">
          <span v-if="dirty" class="pending">有未保存的改动</span>
          <button id="gallery-save" type="button" :disabled="!dirty" @click="save">
            {{ busy === 'save' ? '保存中…' : '保存相册' }}
          </button>
        </div>
      </div>

      <template v-for="(item, index) in rows" :key="item.id">
        <h3 v-if="index === shown.length">未展示素材 <span class="count">{{ hidden.length }}</span></h3>
        <div class="gallery-row" :data-id="item.id" :data-status="item.status"
          :data-cover="item.id === coverId" :data-visible="index < shown.length">
          <GalleryThumbnail :image="item" />
          <div class="details">
            <div class="meta">
              <strong v-if="index < shown.length">第 {{ index + 1 }} 张</strong>
              <strong v-if="item.id === coverId" class="cover">封面</strong>
              <span v-if="index >= shown.length">{{ item.status === 'DRAFT' ? '草稿' : item.status === 'PUBLISHED' ? '待撤下' : '已撤下' }}</span>
              <span v-else-if="item.status !== 'PUBLISHED'" class="pending">待展示</span>
              <span :class="{ demo: item.usage === 'DEMO' }">{{ item.usage === 'DEMO' ? '演示素材' : '正式素材' }}</span>
            </div>
            <input v-if="index < shown.length" v-model="item.alt" data-action="alt" maxlength="120"
              :aria-label="'第 ' + (index + 1) + ' 张替代文字'" placeholder="填写替代文字" />
            <strong v-else>{{ item.alt }}</strong>
            <p class="form-hint">来源　{{ item.source }}　·　授权　{{ item.license }}</p>
          </div>
          <div class="actions">
            <template v-if="index < shown.length">
              <button type="button" class="secondary small" data-action="up" :disabled="!index" @click="move(index, -1)">上移</button>
              <button type="button" class="secondary small" data-action="down" :disabled="index === shown.length - 1" @click="move(index, 1)">下移</button>
              <button type="button" class="secondary small" data-action="cover" :disabled="item.id === coverId"
                @click="coverId = item.id">设为封面</button>
              <button type="button" class="secondary small withdraw" data-action="withdraw" @click="toggle(index)">撤下</button>
            </template>
            <button v-else type="button" class="secondary small" data-action="publish" :disabled="shown.length >= limit"
              @click="toggle(index)">{{ item.status === 'DRAFT' ? '加入展示' : '恢复展示' }}</button>
          </div>
        </div>
      </template>
    </fieldset>
  </section>
</template>

<style scoped>
.gallery { margin-top: 20px; overflow-wrap: anywhere; container-type: inline-size; }
fieldset { padding: 0; border: 0; min-width: 0; margin: 0; }
.upload {
  display: grid; grid-template-columns: minmax(155px, 30%) minmax(0, 1fr); gap: 20px;
  padding: 18px; border: 1px solid #dce6df; border-radius: 12px; background: white;
}
.preview {
  display: grid; place-items: center; position: relative; border-radius: 10px; overflow: hidden;
  background: #eef3ee; color: #50695b; font-size: 14px; min-height: 145px;
}
.preview img { position: absolute; width: 100%; height: 100%; object-fit: contain; }
.form-grid { align-items: end; gap: 12px; }
.field { min-width: 0; }
.toolbar, .actions, .meta { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.toolbar { justify-content: space-between; margin: 24px 0 12px; }
h3 { font-size: 17px; margin: 24px 0 12px; }
.toolbar h3 { margin: 0 0 5px; }
.count, .cover { display: inline-block; padding: 2px 8px; border-radius: 5px; background: #e2edc2; font-size: 13px; }
.cover { background: #1d4936; color: white; }
.gallery-row {
  display: grid; grid-template-columns: 116px minmax(0, 1fr) auto; align-items: center;
  border-top: 1px solid #dce6df; padding: 14px 0; gap: 16px;
}
.details { display: grid; gap: 7px; min-width: 0; }
.meta { color: #365146; font-size: 13px; }
.demo, .pending { color: #87540f; font-size: 13px; }
.withdraw { color: #8a3523; }
.actions button { margin: 0; }
button:disabled { opacity: .5; cursor: not-allowed; }
@container (max-width: 795px) {
  .gallery-row { grid-template-columns: 105px minmax(0, 1fr); }
  .gallery-row .actions { grid-column: 2; }
}
@container (max-width: 580px) {
  .upload, .gallery-row, .form-grid { grid-template-columns: minmax(0, 1fr); }
  .gallery-row .actions { grid-column: 1; }
  .thumbnail { width: 130px; }
}
</style>
