<script setup>
import { computed, ref, watch } from 'vue'
import { ElOption, ElSelect, ElSwitch } from 'element-plus'
import { Notebook, Delete } from '@element-plus/icons-vue'
import { listFieldMemories, createFieldMemory, toggleFieldMemory, deleteFieldMemory, runFieldReflections } from '../api/agent'
import { useAgentSpatial } from '../stores/agentSpatial'
import { useAuthStore } from '../stores/auth'
import { memoryTypes } from './memoryTypes'
import AgentRecordDialog from './AgentRecordDialog.vue'

const props = defineProps({ fieldId:Number, fieldName:String, compact:Boolean, headless:Boolean })
const emit = defineEmits(['show'])
const types = { ...memoryTypes, PESTICIDE_INTERVAL:'安全间隔期', OUTCOME_REVIEW:'作业复盘' }
const sources = { EXPLICIT:'手动嘱咐', LEARNED_FROM_EDIT:'改单自学习', AUTO_EVENT:'施药自动记录', REFLECTION:'作业复盘' }
const spatial = useAgentSpatial()
const auth = useAuthStore()
const writable = computed(() => !auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
const dialog = ref(), rows = ref([]), draft = ref(null), removing = ref(null)
const busy = ref(false), error = ref(''), message = ref(''), reload = ref(0)
const count = computed(() => rows.value.filter(row => row.active && !row.expired).length)
watch([() => props.fieldId, () => spatial.contextRevision, reload], async ([id],prev,cleanup) => {
  if (id!==prev?.[0]) {
    dialog.value?.close()
    rows.value = []
  }
  let current = true
  cleanup(() => { current = false })
  error.value = ''
  try {
    const data = await listFieldMemories(id)
    if (current) rows.value = data
  } catch (e) {
    if (current) error.value = e.response?.data?.msg ?? e.message
  }
},{ immediate:true })
defineExpose({ open, count })
function open() {
  emit('show')
  draft.value = removing.value = null
  message.value = ''
  reload.value++
  dialog.value.show()
}
async function change(operation) {
  if (busy.value || !writable.value) return
  const field = props.fieldId
  busy.value = true
  error.value = message.value = ''
  try {
    const result = await operation()
    spatial.contextRevision++
    if (field!==props.fieldId) return
    if (Array.isArray(result)) message.value = result.length ? '已更新 '+result.length+' 条作业复盘' : '当前情景暂无待复盘作业'
    draft.value = removing.value = null
  } catch (e) {
    error.value = e.response?.data?.msg ?? e.message
  } finally { busy.value = false }
}
</script>

<template>
  <button v-if="!headless" type="button" :class="compact?'icon watchdog-trigger':'memory-pill'" aria-label="地块记忆" :title="'地块记忆 · '+count+' 条活跃'" @click="open">
    <Notebook /><small v-if="compact && count">{{ count }}</small><span v-if="!compact">地块记忆 ({{ count }})</span>
  </button>
  <AgentRecordDialog ref="dialog" title="地块长期记忆本">
    <div class="record-line">
      <strong>{{ fieldName }}</strong><small>{{ count }} 条活跃</small>
      <template v-if="writable">
        <button class="review" :disabled="busy" @click="change(() => runFieldReflections(fieldId))">更新作业复盘</button>
        <button class="primary" :disabled="busy" @click="draft=draft?null:{memoryType:'AGRONOMY_NOTE'}">{{ draft?'取消':'新增嘱咐' }}</button>
      </template>
    </div>
    <Transition name="agent-fade">
      <form v-if="writable && draft" @submit.prevent="change(() => createFieldMemory(fieldId,draft))">
        <el-select class="botanical-select" v-model="draft.memoryType" aria-label="分类" :teleported="false">
          <el-option v-for="(label,key) in memoryTypes" :key="key" :label="label" :value="key" />
        </el-select>
        <input v-model.trim="draft.title" maxlength="120" placeholder="嘱咐标题" aria-label="嘱咐标题" required>
        <textarea v-model.trim="draft.content" rows="3" required placeholder="写下这块地的特点或偏好" aria-label="嘱咐内容" />
        <button class="primary" :disabled="busy">保存嘱咐</button>
      </form>
    </Transition>
    <p v-if="error" role="alert" class="danger">{{ error }}</p>
    <p v-else-if="message" role="status">{{ message }}</p>
    <p v-else-if="!rows.length && !draft">暂无记忆。可以在对话中说“记住这块地西头容易积水”。</p>
    <TransitionGroup name="agent-fade">
      <article v-for="row in rows" :key="row.id" :class="{inactive:row.expired || !row.active}">
        <div class="record-line">
          <span class="tag">{{ types[row.memoryType] }}</span><small>{{ sources[row.source] }}</small>
          <small v-if="row.expired">已过期</small>
          <small v-else-if="row.remainingDays!=null" class="interval">剩余 {{ row.remainingDays }} 天</small>
          <small v-if="!row.active">已停用</small>
          <template v-if="writable">
            <el-switch :model-value="row.active" :disabled="busy || row.expired" :aria-label="row.title"
              @change="change(() => toggleFieldMemory(fieldId,row.id,{active:!row.active}))" />
            <button aria-label="删除记忆" :disabled="busy" @click="removing=row.id"><Delete /></button>
          </template>
        </div>
        <strong>{{ row.title }}</strong>
        <p v-if="row.content!==row.title">{{ row.content }}</p>
        <div v-if="writable && removing===row.id" class="record-line">
          删除这条记忆？<button @click="removing=null">取消</button>
          <button class="danger" :disabled="busy" @click="change(() => deleteFieldMemory(fieldId,row.id))">确认删除</button>
        </div>
      </article>
    </TransitionGroup>
  </AgentRecordDialog>
</template>

<style scoped>
.memory-pill { display:inline-flex; align-items:center; gap:4px; font-size:12px; border:1px solid #dce8e0; padding:4px 8px; background:#f6f9f6; border-radius:16px; color:#155e42; font-variant-numeric:tabular-nums; cursor:pointer }
.memory-pill svg { width:14px }
.review,.el-switch { margin-left:auto }
.el-switch { --el-switch-on-color:#155e42 }
.inactive { color:#7a8982 }
.interval { color:#b86b11 }
form { display:grid; gap:10px; margin:14px 0; background:#f6f9f6; padding:14px; border-radius:14px }
form input,form textarea { color:inherit; font-family:inherit; border:1px solid #dce8e0; border-radius:9px; padding:9px; resize:vertical; min-width:0 }
form button { justify-self:end }
@media(pointer:coarse),(max-width:760px){.memory-pill,.el-switch { min-height:44px }}
@media(prefers-reduced-motion:no-preference){.memory-pill { transition:transform 150ms }.memory-pill:active { transform:scale(.97) }}
</style>
