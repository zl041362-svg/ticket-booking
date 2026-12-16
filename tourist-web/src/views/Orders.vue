<script setup>
import { ref,onScopeDispose } from 'vue'
import { accountKey,go,groups,money,params,states,stored,useApi,when } from '../client.js'
const props=defineProps({route:Object})
const tickets=props.route.name==='tickets'
const group=ref(tickets?'PAID':'ALL')
const rows=ref([]), cursor=ref(null), lookup=ref(''), busy=ref(false), error=ref('')
const pending=stored(accountKey('booking'))
const api=useApi()
let serial=0
onScopeDispose(()=>++serial)
function open(no) {go((tickets?'/ticket/':'/order/')+no)}
async function load(append=false) {
  const seq=++serial
  busy.value=true
  error.value=''
  if (!append){ rows.value=[];cursor.value=null }
  try {
    const data=await api('/orders?'+params({statusGroup:group.value,cursor:cursor.value,limit:10}))
    if (seq!==serial)return
    if(!data.items.every(i=>i.orderNo && states[i.status] && Number.isSafeInteger(i.totalPriceFen)))throw new Error('订单数据异常')
    rows.value.push(...data.items)
    cursor.value=data.nextCursor
  }catch(e){if(seq===serial)error.value=e.message}
  finally{if(seq===serial)busy.value=false}
}
load()
</script>
<template>
  <section class="stack list">
    <div class="line"><h1>{{tickets?'我的电子票':'我的订单'}}</h1><button class="outline" @click="load()">刷新</button></div>
    <a class="notice" v-if="pending" href="#/confirm">有一笔下单结果待确认，查询原订单 →</a>
    <form class="card line filters" @submit.prevent="open(lookup.toUpperCase())">
      <select aria-label="订单状态" v-model="group" @change="load()">
        <option v-for="(text,k) in groups" :key="k" :value="k">{{text}}</option>
      </select>
      <input v-model.trim="lookup" aria-label="订单号" placeholder="输入订单号查找" required pattern="[a-zA-Z0-9\-]{1,80}">
      <button class="primary">查询订单</button>
    </form>
    <p v-if="tickets">默认列出已支付订单。可切换筛选查看退票进度与历史票据。</p>
    <article class="card line order-row" v-for="item in rows" :key="item.orderNo" :data-order="item.orderNo">
      <div class="stack"><h2>{{item.attractionName}}</h2>
      <p>{{when(item.startsAt)}} · {{item.ticketTypeName}} × {{item.quantity}}</p>
      <small>{{item.orderNo}}</small></div>
      <div class="stack"><strong>{{money(item.totalPriceFen)}}　{{states[item.status]}}</strong>
        <p>已核销 {{item.usedCount}} / {{item.quantity}}</p>
        <button class="outline" @click="open(item.orderNo)">{{item.status==='PENDING_PAYMENT'?'继续支付':tickets?'查看电子票':'查看订单'}}</button>
      </div>
    </article>
    <p role="alert" v-if="error">{{error}}</p>
    <div class="empty" v-else-if="busy">正在查询…</div>
    <div class="empty" v-else-if="!rows.length">暂无符合条件的订单。<a href="#/">去查票 →</a></div>
    <button v-if="cursor" :disabled="busy" @click="load(true)">加载更多</button>
  </section>
</template>
