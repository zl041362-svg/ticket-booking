<script setup>
import { ref,watch } from 'vue'
import { asset } from './client.js'
import Landscape from './Landscape.vue'
const props=defineProps({src:String,alt:String})
const failed=ref(false)
watch(()=>props.src,()=>failed.value=false)
</script>
<template>
  <div class="photo">
    <img v-if="asset(src) && !failed" :src="src" :alt="alt" @error="failed=true">
    <Landscape v-else/>
  </div>
</template>
