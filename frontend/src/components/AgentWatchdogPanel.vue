<script setup>
import { computed, ref } from 'vue'
import { Close, Delete } from '@element-plus/icons-vue'
import { acknowledgeWatchdogEvent, deleteAgentWatchdog, evaluateAgentWatchdogs, toggleAgentWatchdog } from '../api/agent'
import { useAgentSpatial } from '../stores/agentSpatial'
import { useAuthStore } from '../stores/auth'
import { useScenarioStore } from '../stores/scenario'
import AgentActionCard from './AgentActionCard.vue'
import { metrics, operators, units } from './watchdogLabels'

const props = defineProps({ fields:Array })
const emit = defineEmits(['refresh'])
const spatial = useAgentSpatial()
const auth = useAuthStore()
const scenarios = useScenarioStore()
const scenarioCode = computed(() => scenarios.scenario?.code ?? 'live')
const writable = computed(() => !auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
const busy = ref(false), removing = ref(null), message = ref('')
const fieldName = id => props.fields.find(field => field.id===id)?.name ?? '地块 #'+id

async function update(operation) {
  if (busy.value || !writable.value) return
  busy.value = true
  removing.value = null
  message.value = ''
  try {
    const result = await operation()
    if (operation===evaluateAgentWatchdogs) message.value = result.events.length ? '本次命中 '+result.events.length+' 条' : '巡检完成，暂无新增事件'
    await spatial.refreshWatchdogs()
  } catch (error) {
    message.value = error.response?.data?.msg ?? error.message
  } finally {
    busy.value = false
  }
}
async function decided(event, action) {
  event.action = action
  if (action.status==='EXECUTED') emit('refresh',action)
  if (['EXECUTED','REJECTED'].includes(action.status)) {
    await update(() => acknowledgeWatchdogEvent(event.id))
    if (!message.value) message.value = action.status==='EXECUTED' ? '已执行并标为已读' : '已驳回并标为已读'
  }
}
</script>

<template>
  <section class="watch-panel" aria-label="主动哨兵管理" @keydown.esc.stop.prevent="spatial.watchdogOpen=false">
    <header>
      <strong>主动哨兵</strong>
      <button v-if="writable" :disabled="busy" @click="update(evaluateAgentWatchdogs)">立即巡检</button>
      <button aria-label="关闭哨兵" @click="spatial.watchdogOpen=false"><Close /></button>
    </header>
    <small v-if="spatial.watchdogError || message" role="status">{{ spatial.watchdogError || message }}</small>
    <article v-for="event in spatial.activeWatchdogAlerts" :key="event.id">
      <header><strong>哨兵已自动值守命中</strong>
        <button v-if="writable" :disabled="busy" @click="update(() => acknowledgeWatchdogEvent(event.id))">稍后</button>
      </header>
      <div>{{ fieldName(event.fieldId) }} · {{ event.snapshot.name }}</div>
      <small>{{ event.scenarioKey==='live'?'实况':'演练' }} · {{ event.snapshot.growthStage }}
        {{ metrics[event.snapshot.metric] }} {{ event.snapshot.value }} {{ units[event.snapshot.metric] }}
        · {{ new Date(event.triggeredAt).toLocaleString('zh-CN') }}</small>
      <AgentActionCard v-if="event.action" :action="event.action" :target-field="fieldName(event.fieldId)"
        saved :locked="busy || event.scenarioKey!==scenarioCode" @updated="decided(event,$event)" />
      <small v-if="event.scenarioKey!==scenarioCode">请切回触发情景后审核</small>
    </article>
    <small v-if="!spatial.rules.length && !spatial.watchdogError">暂无值守规则，试试对话中的低墒情滴灌哨兵。</small>
    <div v-for="rule in spatial.rules" :key="rule.id" class="rule">
      <header>
        <strong>{{ rule.name }}</strong>
        <button role="switch" :aria-checked="rule.enabled" :disabled="busy || !writable"
          @click="update(() => toggleAgentWatchdog(rule.id,!rule.enabled))">{{ rule.enabled?'值守中':'已暂停' }}</button>
        <button v-if="writable" aria-label="删除规则" :disabled="busy" @click="removing=rule.id"><Delete /></button>
      </header>
      <small>{{ fieldName(rule.fieldId) }} · {{ rule.growthStageFilter }} {{ metrics[rule.metric] }}{{ operators[rule.operator] }}
        {{ rule.threshold }} {{ units[rule.metric] }}{{ rule.requireDryWeather12h?' · 12 h 无雨':'' }}</small>
      <small>起草{{ rule.proposedActionLabel }} · 冷却 {{ rule.cooldownHours }} h</small>
      <Transition name="agent-fade">
        <header v-if="removing===rule.id"><strong>删除规则及其提醒？</strong>
          <button @click="removing=null">取消</button>
          <button @click="update(() => deleteAgentWatchdog(rule.id))">确认删除</button>
        </header>
      </Transition>
    </div>
  </section>
</template>

<style scoped>
.watch-panel { position:absolute; top:128px; inset-inline:12px; z-index:5; max-height:calc(100dvh - 210px); overflow:auto; overscroll-behavior:contain; border:1px solid #dce8e0; background:white; border-radius:16px; padding:14px; box-shadow:0 6px 18px #193d2812; color:#244b39; font-size:13px; line-height:1.65; overflow-wrap:anywhere }
header { display:flex; gap:6px; align-items:center }
strong { margin-right:auto }
button { display:grid; place-items:center; flex:none; min-height:32px; min-width:32px; padding:5px 9px; border:0; border-radius:20px; background:#f6f9f6; color:#155e42; font:inherit; cursor:pointer }
button[aria-checked=true], button:hover { background:#e3f2e8 }
button[aria-checked=false],button:disabled { color:#7a8982 }
svg { width:15px }
small { display:block; margin:6px 0; color:#63786e; font-size:12px }
.rule { border-top:1px solid #dce8e0; margin-top:12px; padding-top:10px }
article { background:#fff8ed; padding:10px; margin-top:10px; border-radius:14px }
article strong { color:#b86b11 }
@media(max-width:760px),(pointer:coarse){button { min-width:44px; min-height:44px }.watch-panel { inset-inline:5px; padding:10px }}
</style>
