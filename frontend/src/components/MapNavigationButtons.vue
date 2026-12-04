<script setup>
import { Aim, Location } from '@element-plus/icons-vue'
defineProps({ message:String, pending:Boolean })
defineEmits(['reset','locate'])
</script>

<template>
  <div class="mini-map-tools" role="group" aria-label="地图定位">
    <button type="button" title="回到地块" aria-label="回到地块" @click="$emit('reset')"><Aim /></button>
    <button type="button" title="定位我的位置" aria-label="定位我的位置" :disabled="pending" @click="$emit('locate')"><Location /></button>
    <p v-if="message" role="status">{{ message }}</p>
  </div>
</template>

<style>
.device-location-shell { position:relative; }
.mini-map-tools { position:absolute; z-index:1; display:grid; gap:5px; top:10px; right:44px; }
.mini-map-tools button { display:grid; place-items:center; width:34px; height:34px; border:1px solid #dceae2; border-radius:10px; background:#f5fff9; color:#156144; cursor:pointer; transition:transform 140ms ease; }
.mini-map-tools button:active { transform:scale(.94); }
.mini-map-tools svg { width:17px; height:17px; }
.mini-map-tools p { position:absolute; top:100%; right:0; width:max-content; max-width:min(250px,65vw); margin:6px 0 0; padding:6px 9px; background:#f5fff9; color:#183d2c; border-radius:8px; font-size:.77rem; }
@media (max-width:700px) { .mini-map-tools button { width:44px; height:44px; } }
@media (prefers-reduced-motion:reduce) { .mini-map-tools button { transition:none; } }
</style>
