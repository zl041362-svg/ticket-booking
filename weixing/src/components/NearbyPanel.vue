<template>
  <view class="card nearby-panel">
    <view class="row">
      <text class="section-title">周边餐饮与住宿</text>
      <button class="btn nearby-open" @tap="toggle">{{ open ? '收起周边' : '查看周边' }}</button>
    </view>
    <template v-if="open">
      <view class="nearby-choices">
        <button v-for="c in categories" :key="c.value" class="btn" :class="{ primary: query.category === c.value }" @tap="select('category',c.value)">{{ c.label }}</button>
      </view>
      <text class="muted">查询范围</text>
      <view class="nearby-choices">
        <button v-for="r in radii" :key="r" class="btn" :class="{ primary: query.radius === r }" @tap="select('radius',r)">{{ r/1000 }} 公里</button>
      </view>
      <text class="muted">排序</text>
      <view class="nearby-choices">
        <button v-for="s in sorts" :key="s.value" class="btn" :class="{ primary: query.sort === s.value }" @tap="select('sort',s.value)">{{ s.label }}</button>
      </view>
      <text v-if="busy" class="muted">正在查询周边商户…</text>
      <template v-else>
        <text v-if="result && result.simulated" class="notice">固定模拟样例，非真实商户。</text>
        <text v-if="message" class="notice">{{ message }}</text>
        <template v-if="result && result.status === 'OK'">
          <text class="muted">数据来源 · {{ result.source }}，距景点参考点距离，仅供出行参考。</text>
          <view v-for="item in result.items" :key="item.id" class="nearby-item">
            <view class="row"><text class="nearby-name">{{ item.name }}</text><text class="pill">{{ item.category }}</text></view>
            <text class="muted">{{ item.address || '地址暂无' }}</text>
            <view class="row"><text>{{ distance(item.distanceMeters) }}</text>
              <button v-if="result.copyAllowed && item.address" class="btn nearby-open" @tap="copyAddress(item)">复制地址</button>
            </view>
          </view>
        </template>
        <view v-if="query.page > 1 || (result && result.hasMore)" class="nearby-choices">
          <button class="btn" :disabled="query.page === 1" @tap="select('page', query.page-1)">上一页</button>
          <text>第 {{ query.page }} 页</text>
          <button class="btn" :disabled="!result || !result.hasMore" @tap="select('page',query.page+1)">下一页</button>
        </view>
        <button class="btn block mt" @tap="search">重新查询</button>
      </template>
    </template>
  </view>
</template>

<script>
import { request } from '../api/request.js'
import { nearbyCategories, nearbyRadii, nearbySorts, nearbyMessages, nearbyDeadline,
  initialNearbyQuery, distanceLabel, loadNearby } from '../../../shared/nearby.mjs'

export default {
  props: { code: String, sessionCode: String },
  data() {
    return { open:false, query:initialNearbyQuery(), busy:false, result:null, message:'',
      categories:nearbyCategories, radii:nearbyRadii, sorts:nearbySorts, serial:0 }
  },
  watch: {
    code() { this.resetTarget() },
    sessionCode() { this.resetTarget() },
  },
  beforeUnmount() { this.cancel() },
  methods: {
    distance: distanceLabel,
    cancel() {
      this.serial++
      clearTimeout(this.timer)
      this.busy = false
    },
    resetTarget() {
      this.cancel()
      this.query = initialNearbyQuery()
      this.result = null
      if (this.open) this.search()
    },
    toggle() {
      this.open = !this.open
      if (this.open) this.search()
      else { this.cancel(); this.result = null; this.message = '' }
    },
    select(field, value) {
      this.query = { ...this.query, [field]:value, ...(field === 'page' ? {} : {page:1}) }
      this.search()
    },
    async search() {
      this.cancel()
      const run = this.serial, started = Date.now(), query = { ...this.query }
      const active = () => this.serial === run
      this.busy = true
      this.result = null
      this.message = ''
      this.timer = setTimeout(() => {
        if (!active()) return
        this.cancel()
        this.message = nearbyMessages.TIMEOUT
      }, nearbyDeadline)
      try {
        const result = await loadNearby({ code:this.code, sessionCode:this.sessionCode }, query, async path => {
          const remaining = nearbyDeadline - (Date.now() - started)
          if (remaining <= 0) throw new Error('timeout')
          const response = await request(path, { timeout:remaining })
          if (response.statusCode !== 200) throw new Error('request failed')
          return response.data
        }, active)
        if (!active() || !result) return
        this.result = result
        this.message = nearbyMessages[result.status] || ''
      } catch (e) {
        if (active()) this.message = /timeout/i.test(e?.errMsg || e?.message || '')
          ? nearbyMessages.TIMEOUT : nearbyMessages.UNAVAILABLE
      } finally {
        if (active()) { clearTimeout(this.timer); this.busy = false }
      }
    },
    copyAddress(item) {
      if (!this.result?.copyAllowed || !item.address || !this.result.items.some(p => p.id === item.id)) return
      uni.setClipboardData({ data:item.address })
    },
  },
}
</script>

<style scoped>
.nearby-choices { display:flex; flex-wrap:wrap; align-items:center; gap:12rpx; margin:14rpx 0; }
.nearby-choices .btn,.nearby-open { margin:0; padding:10rpx 18rpx; font-size:25rpx; }
.nearby-item { border-top:1px solid #e1e6e2; padding:18rpx 0; display:flex; flex-direction:column; gap:12rpx; word-break:break-all; }
.nearby-name { font-weight:600; }
</style>
