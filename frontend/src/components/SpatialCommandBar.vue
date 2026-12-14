<script setup>
import { nextTick, ref } from 'vue'
import { Close } from '@element-plus/icons-vue'
import { useAgentSpatial } from '../stores/agentSpatial'
import AgentInput from './AgentInput.vue'

defineProps({ mapActive:Boolean })
const emit = defineEmits(['submit'])
const store = useAgentSpatial()
const dialog = ref(), panel = ref(), bar = ref()
const text = ref(''), query = ref('')
const prompts = ['定位当前地块并查看 NDVI 长势地图','切换到病虫害图层','查看处方地图']
function open() {
  bar.value?.stop()
  dialog.value.showModal()
  nextTick(() => panel.value.focus())
}
function send(message,file) {
  dialog.value.close()
  store.pendingPrompt = {message,file}
  emit('submit')
}
defineExpose({open})
</script>

<template>
  <AgentInput v-if="mapActive" ref="bar" class="spatial-bar" v-model="text" shortcut
    placeholder="定位、看长势或记农事" @submit="send" />
  <dialog ref="dialog" aria-label="空间指令" class="command-panel" @close="panel.clear()" @click.self="dialog.close()">
    <section>
      <header>Agri-Agent · 空间指令<button aria-label="关闭空间指令" @click="dialog.close()"><Close /></button></header>
      <AgentInput ref="panel" v-model="query" placeholder="输入指令、说话或上传叶图" @submit="send" />
      <button v-for="prompt in prompts" :key="prompt" @click="send(prompt)">{{ prompt }}</button>
    </section>
  </dialog>
</template>

<style>
.bp-grid.is-map { position:relative }
.spatial-bar textarea { max-height:36px; box-sizing:border-box }
.spatial-bar:has(.attachment) { z-index:6 }
.agent-input.spatial-bar { position:absolute; z-index:5; bottom:20px; left:50%; transform:translateX(-50%); width:min(500px,calc(100% - 32px)); border-radius:26px; background:rgba(255,255,255,.94); backdrop-filter:blur(12px); box-shadow:0 8px 28px rgba(12,38,26,.16),0 1px 3px rgba(12,38,26,.06); border:1px solid #dce8e0; box-sizing:border-box }
.command-panel { margin:auto; width:min(620px,92vw); border-radius:20px; padding:0; background:#f6f9f6; border:1px solid #dce8e0; color:#155e42; overflow:visible }
dialog.command-panel::backdrop { background:rgba(16, 43, 32, 0.36); backdrop-filter:blur(3px) }
.command-panel section { padding:24px; font-variant-numeric:tabular-nums }
.command-panel header { padding-bottom:8px; border-bottom:1px solid #dce8e0 }
.command-panel header { display:flex; align-items:center; justify-content:space-between; font-weight:600 }
.command-panel button:not(.agent-input button) { margin:4px; background:white; color:inherit; border:1px solid #dce8e0; border-radius:20px; padding:6px 12px; cursor:pointer; transition:transform .15s }
.command-panel header svg { width:16px }
.command-panel button:hover { transform:scale(1.03) }
.command-panel .agent-input { border-radius:16px; border:1px solid #dce8e0; margin:12px 0 }
@media(prefers-reduced-motion:no-preference) {
  .command-panel[open],.action,.vision { animation:agent-rise .2s ease-out }
  @keyframes agent-rise { from { opacity:0; transform:translateY(5px) } }
}
@media(min-width:1180px) {
  .bp-grid.is-map .map-bottom-stack { bottom:20px }
}
@media(min-width:761px) and (max-width:1179px) {
  .bp-grid.is-map .map-bottom-stack { bottom:78px }
}
@media(min-width:761px) {
  .bp-grid.is-map .field-detail { max-height:calc(100% - 150px) }
}
@media(max-width:760px) {
  .command-panel section { padding:14px }
  .command-panel button { min-height:44px; min-width:44px }
  .bp-grid.is-map .map-workspace :is(.field-detail,.field-sidebar) { bottom:96px }
}
@media(prefers-reduced-motion:reduce) {
  :is(.command-panel,.agent-input,.action,.vision,.spatial-note) button { transition:none; transform:none }
}
</style>
