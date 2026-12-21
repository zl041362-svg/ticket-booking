<template>
  <view class="page">
    <LoginForm v-if="!viewer" title="登录后查看站内消息" @logged-in="login" />
    <template v-else>
      <view class="card">
        <view class="row"><text class="section-title">站内消息 · 未读 {{ unread }}</text><text class="link" @tap="load()">刷新</text></view>
        <text v-if="error" class="notice">{{ error }}</text>
      </view>
      <view v-if="detail" class="card">
        <view class="row"><text class="section-title">{{ detail.title }}</text><text class="link" @tap="detail=null">返回列表</text></view>
        <text class="muted">{{ format(detail.createdAt) }}</text>
        <text class="line">{{ detail.content }}</text>
        <text class="muted">订单号 {{ detail.orderNo }}</text>
        <button v-if="!detail.readAt" class="btn block mt" :disabled="busy" @tap="open(detail,true)">标记已读</button>
        <text v-else class="muted">已读</text>
        <button class="btn primary block mt" @tap="openOrder">{{ detail.target==='TICKET' ? '查看电子票' : '查看订单' }}</button>
      </view>
      <template v-else>
        <view v-for="item in rows" :key="item.id" class="card">
          <view class="row"><text class="section-title">{{ item.title }}</text><text v-if="!item.readAt" class="pill">未读</text></view>
          <text class="muted">{{ format(item.createdAt) }}</text>
          <text class="line">{{ item.content }}</text>
          <button class="btn block mt" :disabled="busy" @tap="open(item)">查看消息</button>
        </view>
        <text v-if="!busy && !rows.length && !error" class="muted">暂无消息</text>
        <button v-if="cursor" class="btn block" :disabled="busy" @tap="load(true)">加载更多</button>
      </template>
      <text v-if="busy" class="muted">正在读取消息…</text>
    </template>
  </view>
</template>

<script>
import LoginForm from '../../components/LoginForm.vue'
import { loadSession, clearSession } from '../../services/session-store.js'
import { fetchMessages, fetchMessage, readMessage } from '../../api/messages.js'
import { validMessage, validMessagePage } from '../../../../shared/messages.mjs'
import { beijingDateTime } from '../../services/booking.js'

export default {
  components: { LoginForm },
  data() {
    return { viewer:null, rows:[], detail:null, cursor:null, unread:0, busy:false, error:'',
      serial:0, visible:false, sessionTimer:null }
  },
  onShow() {
    this.visible = true
    this.login(loadSession())
    clearInterval(this.sessionTimer)
    this.sessionTimer = setInterval(() => {
      const current = loadSession()
      if (this.viewer?.token !== current?.token) this.login(current)
    },1000)
  },
  onHide() { this.hide() },
  onUnload() { this.hide() },
  onPullDownRefresh() { this.load().finally(() => uni.stopPullDownRefresh()) },
  methods: {
    format: beijingDateTime,
    invalidate() {
      this.serial++
      this.rows=[]; this.detail=null; this.cursor=null; this.unread=0; this.error=''; this.busy=false
      this.viewer=null
    },
    hide() { this.visible=false; clearInterval(this.sessionTimer); this.invalidate() },
    login(viewer) {
      this.invalidate()
      if (!this.visible || !viewer) return Promise.resolve()
      this.viewer=viewer
      return this.load()
    },
    current(run,token) {
      return this.visible && run===this.serial && this.viewer?.token===token && loadSession()?.token===token
    },
    accept(run,token,response) {
      if (!this.current(run,token)) return false
      if (response.statusCode===401) { clearSession(); this.invalidate(); return false }
      if (response.statusCode!==200) throw new Error(response.data?.detail || '消息服务暂不可用')
      return true
    },
    async load(append=false) {
      const current = loadSession()
      if (!current || current.token!==this.viewer?.token) return this.login(current)
      if (this.busy) return
      const run=++this.serial, token=current.token
      this.busy=true; this.error=''
      if (!append) { this.rows=[]; this.cursor=null; this.detail=null }
      try {
        const response=await fetchMessages(token,this.cursor)
        if (!this.accept(run,token,response)) return
        if (!validMessagePage(response.data)) throw new Error('消息数据异常')
        this.rows=this.rows.concat(response.data.items)
        this.cursor=response.data.nextCursor
        this.unread=response.data.unreadCount
      } catch(e) { if (this.current(run,token)) this.error=e.message || '读取失败，请重试' }
      finally { if (this.current(run,token)) this.busy=false }
    },
    async open(item,mark=false) {
      const current=loadSession()
      if (!current || current.token!==this.viewer?.token) return this.login(current)
      if (this.busy) return
      const run=++this.serial, token=current.token
      this.busy=true; this.error=''
      try {
        const response=await (mark?readMessage(token,item.id):fetchMessage(token,item.id))
        if (!this.accept(run,token,response)) return
        if (!validMessage(response.data) || response.data.id!==item.id) throw new Error('消息数据异常')
        this.detail=response.data
        this.rows=this.rows.map(row=>row.id===item.id?response.data:row)
        if (mark) {
          const page=await fetchMessages(token,null,1)
          if (!this.accept(run,token,page)) return
          if (!validMessagePage(page.data)) throw new Error('未读状态异常')
          this.unread=page.data.unreadCount
        }
      } catch(e) { if (this.current(run,token)) this.error=e.message || '操作失败，请重试' }
      finally { if (this.current(run,token)) this.busy=false }
    },
    openOrder() {
      const current=loadSession()
      if (!current || current.token!==this.viewer?.token) return this.login(current)
      if (!this.detail) return
      const page=this.detail.target==='TICKET'?'tickets/tickets':'order/order'
      uni.navigateTo({url:'/pages/'+page+'?orderNo='+encodeURIComponent(this.detail.orderNo)})
    },
  }
}
</script>
