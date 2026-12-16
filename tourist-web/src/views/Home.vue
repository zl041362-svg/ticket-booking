<script setup>
import { ref,reactive,onBeforeUnmount,nextTick } from 'vue'
import { useApi, stored, save, params, go } from '../client.js'
import { offer, beijingToday } from '../../../shared/availability.mjs'
import Landscape from '../Landscape.vue'
import Photo from '../Photo.vue'
const api=useApi()
const today=ref(beijingToday())
const filter=reactive({keyword:'', date:'', sort:'CODE_ASC', availableOnly:false, ...stored('filters')})
const items=ref([]), busy=ref(false), error=ref('')
let serial=0
async function search(restore=false) {
  const seq=++serial
  const query={...filter}
  if (!restore) save('scroll',0)
  busy.value=true
  error.value=''
  items.value=[]
  try {
    const data=await api('/attractions/availability?'+params(query),null,false)
    if (seq!==serial) return
    today.value=data.today
    filter.date=data.date
    items.value=data.items.map(offer)
    save('filters',{...query,date:data.date})
    busy.value=false
    if (restore) await nextTick(()=>window.scrollTo(0,stored('scroll') || 0))
  } catch (e) {
    if(seq!==serial)return
    if(restore && e.status===400 && query.date) {
      filter.date=''
      return search()
    }
    error.value=e.message
  } finally { if(seq===serial) busy.value=false }
}
function reset(){
  Object.assign(filter,{keyword:'',date:'',sort:'CODE_ASC',availableOnly:false})
  search()
}
function visit(item,date) {
  save('scroll',window.scrollY)
  go('/attraction/'+item.code+'?date='+date)
}
onBeforeUnmount(()=>++serial)
search(true)
</script>
<template>
  <section class="hero">
    <Landscape/>
    <div><p class="eyebrow">山水行 · 景点门票</p><h1>下一站，去看山水</h1><p>按游玩日期查票，选好场次再出发。</p></div>
  </section>
  <form class="card finder" @submit.prevent="search()">
    <label>目的地<input type="search" v-model.trim="filter.keyword" maxlength="120" placeholder="搜索景点或地区" @search="search()"></label>
    <label>游玩日期<input type="date" v-model="filter.date" :min="today" required @change="search()"></label>
    <button class="primary">搜索门票</button>
  </form>
  <div class="line tools">
    <h2>景点门票 <small>{{items.length}} 个景点</small></h2>
    <label class="inline"><input type="checkbox" v-model="filter.availableOnly" @change="search()">仅看可预订</label>
    <select aria-label="起价排序" v-model="filter.sort" @change="search()"><option value="CODE_ASC">默认排序</option><option value="PRICE_ASC">起价从低到高</option><option value="PRICE_DESC">起价从高到低</option></select>
  </div>
  <div class="empty" v-if="busy">正在查票…</div>
  <div class="empty" v-else-if="error || !items.length">{{error || '没有符合条件的景点，试试其他日期。'}} <button @click="reset">重置条件</button><button v-if="error" @click="search()">重试</button></div>
  <div class="results" v-else>
    <article class="card place" v-for="item in items" :key="item.code" :data-code="item.code">
      <Photo :src="item.coverUrl" :alt="item.name"/>
      <div class="stack">
        <div class="line"><h2>{{item.name}}</h2><span class="pill" v-if="item.open">余 {{item.available}} 张</span></div>
        <p>{{item.region || '景区门票'}} · {{filter.date}}</p>
        <div class="line"><strong :class="{price:item.open}">{{item.price}}</strong>
          <button class="outline" @click="visit(item,filter.date)">查看场次 →</button></div>
        <button v-if="item.nextAvailableDate" @click="visit(item,item.nextAvailableDate)">最近可售 {{item.nextAvailableDate}}</button>
        <p v-else-if="!item.open">未来 30 天暂无可售，请换日期</p>
      </div>
    </article>
  </div>
</template>
