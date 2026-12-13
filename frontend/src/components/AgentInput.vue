<script setup>
import { computed, ref, watch } from 'vue'
import { Close, Microphone, Picture, Position } from '@element-plus/icons-vue'
import { useVoiceInput } from '../composables/useVoiceInput'
import { useAuthStore } from '../stores/auth'

const props = defineProps({ disabled:Boolean, pending:Boolean, placeholder:String, shortcut:Boolean })
const message = defineModel({ type:String, required:true })
const emit = defineEmits(['submit','stop'])
const auth = useAuthStore()
const canUpload = computed(() => !auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
const { supported, listening, transcript, toggle, stop, error } = useVoiceInput()
const picker = ref(), input = ref(), file = ref(), preview = ref()
let prefix
function voice() {
  if (!listening.value) prefix = message.value
  toggle()
}
watch(transcript, text => { if (listening.value) message.value = (prefix + text).slice(0,2000) }, { flush:'sync' })
watch(file, (value, _, cleanup) => {
  if (!value) return
  preview.value = URL.createObjectURL(value)
  cleanup(() => URL.revokeObjectURL(preview.value))
})
function choose(files) {
  if (!canUpload.value || !files.length) return
  const image = Array.from(files).find(f => /^image\/(jpeg|png|webp)$/.test(f.type))
  error.value = image ? '' : '请选择 JPG、PNG 或 WebP 图片'
  if (image) file.value = image
}
function paste(event) {
  if (event.clipboardData.files.length) {
    event.preventDefault()
    choose(event.clipboardData.files)
  }
}
function clear() {
  stop()
  file.value = null
  error.value = ''
}
function submit() {
  if (props.pending || props.disabled || (!message.value.trim() && !file.value)) return
  emit('submit', message.value.trim(), file.value)
  clear()
  message.value = ''
}
defineExpose({ focus: () => input.value?.focus(), clear, stop })
</script>

<template>
  <form class="agent-input" @submit.prevent="submit" @dragover.prevent @drop.prevent="choose($event.dataTransfer.files)" @paste="paste">
    <Transition name="agent-fade">
      <div v-if="file || error" class="attachment">
        <template v-if="file">
          <img :src="preview" alt="待诊断叶图"><span>{{ file.name }}</span>
          <button type="button" aria-label="移除图片" @click="clear"><Close /></button>
        </template>
        <small v-if="error" role="alert">{{ error }}</small>
      </div>
    </Transition>
    <input ref="picker" hidden type="file" accept="image/jpeg,image/png,image/webp" @change="choose(picker.files);picker.value=''">
    <button v-if="canUpload" type="button" aria-label="上传叶图" title="上传叶图" @click="picker.click()"><Picture /></button>
    <button v-if="supported" type="button" aria-label="语音输入" :aria-pressed="listening" @click="voice"><Microphone /></button>
    <textarea ref="input" v-model="message" rows="1" maxlength="2000" aria-label="向 Agri-Agent 提问"
      :placeholder="file ? '补充症状或直接发送' : placeholder" @input="stop"
      @keydown.enter="!$event.isComposing && !$event.shiftKey && ($event.preventDefault(), submit())" />
    <kbd v-if="shortcut && !message && !file">Ctrl+K</kbd>
    <button v-if="pending" class="stop-btn" type="button" @click="$emit('stop')">停止</button>
    <button v-else class="send" type="submit" aria-label="发送提问" :disabled="disabled || (!message.trim() && !file)"><Position /></button>
  </form>
</template>

<style scoped>
.agent-input { display:flex; position:relative; align-items:center; gap:3px; background:white; padding:6px; color:#155e42; font-size:14px }
textarea { font:inherit; color:#224535; border:0; min-width:0; flex:1; resize:none; field-sizing:content; line-height:22px; padding:6px; max-height:108px; outline:none; background:transparent }
button { flex:none; display:grid; place-items:center; border:0; border-radius:50%; width:36px; height:36px; color:inherit; background:transparent; cursor:pointer; transition:transform .16s }
button:hover { background:#edf6ef; transform:scale(1.04) }
button:active { transform:scale(.96) }
button.send,button[aria-pressed=true] { background:#155e42; color:white }
.stop-btn { width:auto; padding:0 12px; border-radius:18px; white-space:nowrap; background:#edf6ef; color:#155e42; font-size:13px }
button:disabled { opacity:.45; cursor:default }
@media(prefers-reduced-motion:reduce) { button:hover,button:active { transform:none; transition:none } }
svg { width:19px }
kbd { color:#62786b; font:12px system-ui; border:1px solid #dce8e0; padding:2px 5px; border-radius:6px; margin-right:6px }
.attachment { display:flex; align-items:center; gap:8px; position:absolute; bottom:100%; left:6px; max-width:95%; background:white; border:1px solid #dce8e0; border-radius:12px; padding:6px; color:#155e42 }
.attachment span { overflow:hidden; text-overflow:ellipsis; white-space:nowrap }
img { width:46px; height:46px; border-radius:8px; object-fit:cover }
small { color:#b43a35 }
@media(prefers-reduced-motion:no-preference) {
  button[aria-pressed=true] svg { animation:pulse .38s alternate infinite }
  @keyframes pulse { to { opacity:.68; transform:scale(.9) } }
}
@media(max-width:760px) { button { width:44px; height:44px } textarea { font-size:16px } kbd { display:none } }
</style>
