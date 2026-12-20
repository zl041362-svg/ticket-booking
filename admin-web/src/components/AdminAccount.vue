<script setup>
import { ref, useId } from 'vue'
import { adminSession, signInAdmin, signOutAdmin } from '../services/admin-session.js'

defineProps({
  hint: { type: String, default: '' },
})

const username = ref('')
const password = ref('')
const busy = ref('')
const error = ref('')
const usernameId = useId()
const passwordId = useId()

async function submit() {
  if (busy.value) return
  error.value = ''
  if (!username.value.trim() || !password.value) {
    error.value = '请输入管理员账号和密码。'
    return
  }
  busy.value = 'login'
  try {
    await signInAdmin(username.value.trim(), password.value)
  } catch (problem) {
    error.value = problem.message || '登录失败，请重试。'
  } finally {
    password.value = ''
    busy.value = ''
  }
}

async function logout() {
  if (busy.value) return
  busy.value = 'logout'
  error.value = ''
  try {
    await signOutAdmin()
  } catch (problem) {
    error.value = `退出失败。${problem.message}`
  } finally {
    busy.value = ''
  }
}
</script>

<template>
  <form v-if="!adminSession.token" class="admin-login" @submit.prevent="submit">
    <h2>管理员登录</h2>
    <p v-if="hint" class="admin-login-hint">{{ hint }}</p>
    <p v-if="adminSession.notice" class="notice error" role="alert">{{ adminSession.notice }}</p>
    <div class="field">
      <label :for="usernameId">管理员账号</label>
      <input :id="usernameId" v-model="username" autocomplete="username"
        autocapitalize="off" spellcheck="false" maxlength="24" :disabled="!!busy" required />
    </div>
    <div class="field">
      <label :for="passwordId">密码</label>
      <input :id="passwordId" v-model="password" type="password"
        autocomplete="current-password" :disabled="!!busy" required />
    </div>
    <p v-if="error" class="field-error" role="alert">{{ error }}</p>
    <button type="submit" :disabled="!!busy">{{ busy === 'login' ? '登录中…' : '登录' }}</button>
  </form>

  <div v-else class="admin-account-bar">
    <span>当前登录：<strong>{{ adminSession.username }}</strong></span>
    <button class="secondary" type="button" :disabled="!!busy" @click="logout">
      {{ busy === 'logout' ? '正在退出…' : '退出登录' }}
    </button>
  </div>
</template>

<style scoped>
.admin-login {
  display: grid; gap: 16px; width: min(100%, 430px); margin-top: 22px;
  padding: clamp(19px, 4vw, 28px); border: 1px solid #dce6df; border-radius: 15px; background: #fcfdfc;
}
.admin-login h2 { font-size: 21px; }
.admin-login-hint { color: #4e6558; font-size: 14px; line-height: 1.65; }
.admin-login button { justify-self: start; min-width: 100px; }
.admin-account-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  margin-top: 20px; padding: 12px 16px; border: 1px solid #dce6df; border-radius: 12px;
  background: #f7faf7; color: #3c5849; font-size: 14px;
}
.admin-account-bar strong { color: #1d4936; }
.admin-account-bar .secondary { margin: 0; }
</style>
