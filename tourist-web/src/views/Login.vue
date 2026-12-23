<script setup>
import { ref } from 'vue'
import { useApi, go, sessionChanged, message, requestId } from '../client.js'
const api=useApi()
const props = defineProps({route:Object})
const username=ref(''), password=ref(''), register=ref(false), busy=ref(false), error=ref('')
async function submit() {
  if (busy.value) return
  busy.value=true
  error.value=''
  const payload={username:username.value.trim(),password:password.value}
  try {
    if (register.value) {
      await api('/auth/register',payload,false)
      register.value=false
    }
    const user=await api('/auth/login',payload,false)
    if (!user.token || user.role!=='TOURIST') throw new Error('需要游客账户')
    sessionChanged({...user,id:requestId()})
    message.value=''
    const dest=props.route.query.to
    go(['confirm','orders','tickets','messages'].includes(dest)?'/'+dest:'/',true)
  } catch(e) { error.value=e.message }
  finally { password.value='';busy.value=false }
}
</script>
<template>
  <form class="card login stack" @submit.prevent="submit">
    <p class="eyebrow">山水行 · 游客账户</p><h1>{{register?'注册游客账户':'欢迎回来'}}</h1>
    <p>使用与微信小程序相同的账户，随时查看订单和电子票。</p>
    <label>用户名<input name="username" v-model.trim="username" required autocomplete="username" pattern="[A-Za-z0-9_]{4,24}" placeholder="4–24 位字母、数字或下划线"></label>
    <label>密码<input name="password" v-model="password" required :minlength="register?8:6" maxlength="128" type="password" :autocomplete="register?'new-password':'current-password'" :placeholder="register?'至少 8 位':'请输入密码'"></label>
    <p role="alert" v-if="error">{{error}}</p>
    <button class="primary" :disabled="busy">{{busy?'请稍候…':register?'注册并登录':'登录'}}</button>
    <button type="button" :disabled="busy" @click="register=!register;error=''">{{register?'已有账户，去登录':'注册新账户'}}</button>
  </form>
</template>
