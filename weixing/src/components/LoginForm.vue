<template>
  <view class="card">
    <text class="section-title">{{ title }}</text>
    <text class="section-sub">订单与电子票只对下单账户本人开放，请用原账户登录。</text>
    <input v-model="username" class="field" maxlength="24" placeholder="游客用户名（4-24 位字母/数字/下划线）" />
    <input v-model="password" class="field" password maxlength="128" placeholder="密码（注册至少 8 位）" />
    <button class="btn primary block mt" :disabled="busy" @tap="submit(false)">
      {{ busy && !registering ? '登录中…' : '登录' }}
    </button>
    <button class="btn block mt" :disabled="busy" @tap="submit(true)">
      {{ busy && registering ? '注册中…' : '注册并登录' }}
    </button>
    <text v-if="message" class="notice">{{ message }}</text>
  </view>
</template>

<script>
import { login, register } from '../api/booking.js'
import { resolveBaseUrl } from '../config/index.js'
import { saveSession } from '../services/session-store.js'

export default {
  name: 'LoginForm',
  props: {
    title: { type: String, default: '登录后查看订单' },
  },
  emits: ['logged-in'],
  data() {
    return { username: '', password: '', busy: false, registering: false, message: '' }
  },
  methods: {
    async submit(createAccount) {
      if (this.busy) return
      const username = this.username.trim()
      if (!/^[a-zA-Z0-9_]{4,24}$/.test(username) || this.password.length < (createAccount ? 8 : 6)) {
        this.message = createAccount ? '用户名用 4 至 24 位英文字母、数字或下划线，注册密码至少 8 位。' : '用户名或登录密码格式不正确。'
        return
      }
      const credentials = { username, password: this.password }
      const origin = resolveBaseUrl()
      this.busy = true
      this.registering = createAccount
      this.message = ''
      try {
        if (createAccount) {
          const created = await register(credentials)
          if (created.statusCode !== 201) {
            this.message = created.data?.detail || '注册失败，请检查用户名后重试。'
            return
          }
        }
        if (origin !== resolveBaseUrl()) {
          this.message = '服务地址已经变更，请重新登录。'
          return
        }
        const res = await login(credentials)
        if (res.statusCode !== 200) {
          this.message = res.data?.detail || '登录失败，请检查用户名和密码。'
          return
        }
        const data = res.data
        if (!data || data.role !== 'TOURIST' || typeof data.username !== 'string' ||
            typeof data.token !== 'string' || !data.token || !Number.isFinite(Date.parse(data.expiresAt))) {
          this.message = '登录响应无效，请重试。'
          return
        }
        const viewer = { token: data.token, username: data.username, role: data.role, expiresAt: data.expiresAt, origin }
        saveSession(viewer)
        this.password = ''
        this.$emit('logged-in', viewer)
      } catch (e) {
        this.message = '无法连接账户服务，请检查网络后重试。'
      } finally {
        this.busy = false
      }
    },
  },
}
</script>
