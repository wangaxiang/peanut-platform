<script setup>
import { onBeforeUnmount, ref } from 'vue'
import { Close } from '@element-plus/icons-vue'

defineProps({ title:String })
const dialog = ref()
const leaving = ref(false)
let closeTimer
function resetCloseState() {
  clearTimeout(closeTimer)
  leaving.value = false
}
function show() {
  if (!dialog.value || dialog.value.open) return
  resetCloseState()
  dialog.value.showModal()
}
function close() {
  if (!dialog.value?.open || leaving.value) return
  if (matchMedia('(prefers-reduced-motion: reduce)').matches) {
    dialog.value?.close()
    return
  }
  leaving.value = true
  closeTimer = setTimeout(finish, 220)
}
function finish() {
  if (!leaving.value) return
  resetCloseState()
  dialog.value?.close()
}
function animationEnded(event) {
  if (event.animationName === 'record-close') finish()
}
function closed() {
  if (!dialog.value?.open) resetCloseState()
}
onBeforeUnmount(resetCloseState)
defineExpose({ show, close })
</script>

<template>
  <Teleport to="body">
    <dialog ref="dialog" class="agent-record" :class="{leaving}" :aria-label="title"
      @cancel.prevent="close" @animationend.self="animationEnded" @close="closed">
      <header><strong>{{ title }}</strong><button autofocus aria-label="关闭记录" @click="close"><Close /></button></header>
      <div class="records"><slot /></div>
    </dialog>
  </Teleport>
</template>

<style>
dialog.agent-record { position:fixed; inset:0; width:min(600px,94vw); max-height:86dvh; margin:auto; padding:0; border:1px solid #dce8e0; border-radius:18px; background:#fff; color:#234736; font:14px/1.6 system-ui; font-variant-numeric:tabular-nums; overflow:auto; overscroll-behavior:contain }
.agent-record::backdrop { background:rgba(16,43,32,.36) }
.agent-record>header,.agent-record .record-line { display:flex; align-items:center; flex-wrap:wrap; gap:8px }
.agent-record>header { position:sticky; top:0; z-index:3; justify-content:space-between; padding:14px 24px; background:white; border-bottom:1px solid #dce8e0; font-size:17px }
.agent-record .records { padding:20px 24px 24px; overflow-wrap:anywhere }
.agent-record button { display:inline-flex; align-items:center; justify-content:center; min-height:32px; min-width:32px; padding:5px 10px; border-radius:16px; border:1px solid #dce8e0; color:#155e42; background:white; font-size:13px; cursor:pointer }
.agent-record button.primary { color:white; background:#155e42 }
.agent-record button:disabled { opacity:.55; cursor:default }
.agent-record svg { width:16px }
.agent-record article { border-top:1px solid #dce8e0; padding:15px 0 4px; margin-top:14px }
.agent-record small { color:#667b70; font-size:12px }
.agent-record p { margin:6px 0 }
.agent-record .tag { background:#edf6ef; color:#155e42; font-size:12px; padding:3px 9px; border-radius:16px }
.agent-record .danger { color:#b43a35 }
@media(max-width:760px),(pointer:coarse) {
  .agent-record button { min-height:44px; min-width:44px }
  .agent-record .records { padding:14px }
  .agent-record input,.agent-record textarea { font-size:16px }
}
@media(prefers-reduced-motion:no-preference){
  @keyframes record-open { from { opacity:0; transform:translateY(6px) scale(.99) } to { opacity:1; transform:none } }
  dialog.agent-record[open] { animation:record-open 180ms ease }
  dialog.agent-record[open].leaving { animation:record-close 140ms ease forwards }
  @keyframes record-close { to { opacity:0; transform:translateY(5px) } }
  .agent-record button { transition:transform 150ms ease,opacity 150ms ease }
  .agent-record button:active { transform:scale(.97) }
}
</style>
