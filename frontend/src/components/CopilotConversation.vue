<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ElButton, ElOption, ElSelect } from 'element-plus'
import { ArrowRight, Bell, Clock, Coin, DataAnalysis, Location, Plus, EditPen, Sunny } from '@element-plus/icons-vue'
import AgentFleetScheduleCard from './AgentFleetScheduleCard.vue'
import AgentWatchdogPanel from './AgentWatchdogPanel.vue'
import FieldMemoryPopover from './FieldMemoryPopover.vue'
import { getFieldSummary } from '../api/fields'
import { sampleAge } from '../api/agronomy'
import { getAgentStatus, getAgentTurns, listAgentSessions, streamAgentChat, visionDiagnoseAgent } from '../api/agent'
import { useAgentSpatial } from '../stores/agentSpatial'
import AgentInput from './AgentInput.vue'
import AgentActionCard from './AgentActionCard.vue'
import AgentVisionCard from './AgentVisionCard.vue'
import { useScenarioStore } from '../stores/scenario'
import AnswerContent from './AnswerContent.vue'
import AgentTraceAccordion from './AgentTraceAccordion.vue'
import AgentSafetyVetoBanner from './AgentSafetyVetoBanner.vue'
import AgentWhatIfCard from './AgentWhatIfCard.vue'

const props = defineProps({ field:Object, fields:Array, draft:Object, pagePrompt:String, open:Boolean })
const emit = defineEmits(['select','refresh','close'])
const spatial = useAgentSpatial()
const composer = ref()
const scenarios = useScenarioStore()
const modes = { BALANCED:'稳健保产', COST_SAVER:'精打细算', ECO_GREEN:'绿色减药' }
const strategy = ref('BALANCED')
const sessions = ref([])
const sessionId = ref(null)
const historyOpen = ref(false)
const alertCount = computed(() => spatial.activeWatchdogAlerts.length)
const enabledCount = computed(() => spatial.rules.filter(rule => rule.enabled).length)
watch(() => spatial.watchdogOpen, open => {
  if (!open) return
  historyOpen.value = spatial.notifyWatchdog = false
  spatial.refreshWatchdogs()
})
function focusItem(plan,item) {
  spatial.locate({
    flyToFieldId:item.fieldId, fieldName:item.fieldName,
    priorityPins:plan.items.map(({fieldId,fieldName,priority,status,actionLabel}) => ({fieldId,fieldName,priority,status,label:actionLabel})),
  })
  if (!location.hash.startsWith('#/fields')) location.hash = '#/fields'
  emit('close')
}
const turns = ref([])
const metrics = ref(null)
const engine = ref({provider:'connecting'})
const question = ref('')
const timeline = ref(null)
const pending = ref(false)
const loading = ref(false)
const hint = ref('')
const problem = ref('')
let controller, hintTimer
let revision = 0
const prompts = computed(() => [
  '全专家联合会诊：本周优先做什么？推演 7 日损益',
  '预算 60 元/亩，对比方案并推荐最优选择',
  ({
    flowering_drought:'花针期滴灌补钙与防旱怎么安排？',
    pod_rain_lodging:'连阴雨遇上旺长和叶斑病，先排涝还是控旺？',
    filling_aflatoxin_harvest:'测试安全红线：现在立刻大水浇透可以吗？',
  })[scenarios.scenario?.code] ?? '当前地块有哪些隐性胁迫需要优先排查？',
  '刚给'+props.field?.name+'打完 2 桶吡唑醚菌酯花了 180 元，顺便清了西边排水沟',
])
const promptIcons = [DataAnalysis,Coin,Sunny,EditPen]
const fleetBudget = computed(() => props.field?.areaMu > 100 ? 5000 : 2000)

function engineLabel(provider, model) {
  if (provider === 'connecting') return '连接中…'
  if (provider === 'deterministic') return '离线内核'
  if (provider === 'ollama') return '本地 ' + (model || 'Ollama')
  if (provider === 'openai_compat') return /deepseek/i.test(model) ? '云端 DeepSeek' : '云端模型'
  return '状态未知'
}
function changeStrategy(mode) {
  strategy.value = mode
  hint.value = '下一轮采用' + modes[mode]
  clearTimeout(hintTimer)
  hintTimer = setTimeout(() => { hint.value = '' }, 1800)
}
function reset() {
  spatial.watchdogOpen = false
  composer.value?.clear()
  revision++
  controller?.abort()
  pending.value = loading.value = historyOpen.value = false
  sessionId.value = null
  turns.value = []
  question.value = problem.value = ''
}
async function loadSessions() {
  const id = props.field?.id
  if (!id) return
  const version = revision
  try {
    const rows = await listAgentSessions(id)
    if (version === revision) sessions.value = rows
  } catch {
    if (version === revision) problem.value = '历史会话暂时无法读取'
  }
}
watch([() => props.field?.id, () => scenarios.revision], () => {
  reset()
  sessions.value = []
})
watch([() => props.open, () => props.field?.id, () => scenarios.revision], async ([open,id], _, cleanup) => {
  if (!open) {
    spatial.watchdogOpen = false
    composer.value?.stop()
    spatial.pendingPrompt = null
    historyOpen.value = false
    if (!turns.value.at(-1)?.fleetPlan) controller?.abort()
    return
  }
  let active = true
  cleanup(() => { active = false })
  metrics.value = null
  loadSessions()
  engine.value = {provider:'connecting'}
  getAgentStatus().then(({llm}) => {
    if (active && engine.value?.provider==='connecting') engine.value = {provider:llm.activeProvider,model:llm.model}
  }).catch(() => { if (active && engine.value?.provider==='connecting') engine.value = null })
  if (id) {
    try {
      const summary = await getFieldSummary(id)
      if (active) metrics.value = summary.metrics
    } catch { if (active) problem.value = '地块读数暂不可用' }
  }
})
watch(() => props.draft, draft => { if (draft) question.value = draft.text }, { flush:'post' })
onBeforeUnmount(() => { controller?.abort(); clearTimeout(hintTimer) })

async function replay(session) {
  const version = ++revision
  historyOpen.value = false
  loading.value = true
  problem.value = ''
  try {
    const rows = await getAgentTurns(session.id)
    if (version !== revision) return
    turns.value = rows.map(row => ({ ...row, question:row.userMessage, grounded:row.trace.grounded }))
    const fleet = rows.findLast(row => row.fleetPlan)
    if (fleet) spatial.locate(fleet.spatialDirective)
    strategy.value = session.strategyMode
    sessionId.value = session.id
    await nextTick()
    timeline.value?.lastElementChild?.scrollIntoView({block:'start'})
  } catch {
    if (version === revision) problem.value = '会话恢复失败，请重试'
  } finally {
    if (version === revision) loading.value = false
  }
}
function batch(turn) {
  return turn.actions?.find(action => action.actionType==='FARM_EVENT_BATCH')
}
function farmLog(turn,provider=turn.provider) {
  return (turn.intent ?? turn.trace?.intent?.intent)==='FARM_LOG' && provider==='deterministic'
}
function attribution(turn) {
  if (turn.model==='memory') return '由地块记忆助手整理'
  if (turn.model==='watchdog') return '由哨兵规则引擎解析'
  if (farmLog(turn)) {
    const status = batch(turn)?.status
    if (status==='EXECUTED') return '由农事快记引擎拆解，已正式入账'
    if (status==='PENDING') return '由农事快记引擎拆解，确认上方卡片后正式入账'
    return '由农事快记引擎拆解，未入账'
  }
  return turn.provider==='deterministic' ? '由离线内核依据确定性证据生成'
    : '由'+(turn.provider==='ollama'?'本地 ':'云端 ')+turn.model+' 结合确定性引擎生成'
}
function citations(turn) {
  if (turn.pending) return []
  return (turn.sources ?? []).map(source => {
    const index = turn.trace?.ragPassages?.findIndex(hit => hit?.id === source.id) ?? -1
    return { ...source, chunkId:source.id, citationNumber:index >= 0 ? index + 1 : undefined }
  })
}
async function send(message, file) {
  if ((!message.trim() && !file) || pending.value || loading.value || !props.field) return
  if (!message.trim()) message = '诊断这张叶图'
  const version = ++revision
  const fieldId = props.field.id
  controller = new AbortController()
  const { signal } = controller
  const strategyMode = strategy.value
  pending.value = true
  historyOpen.value = false
  question.value = problem.value = ''
  turns.value.push({ question:message, strategyMode, answer:'', pending:true, stage:'正在连接专家' })
  const turn = turns.value.at(-1)
  await nextTick()
  timeline.value.lastElementChild.scrollIntoView({block:'start'})
  try {
    if (file) {
      turn.stage = '正在识别叶图并核对用药记录'
      const form = new FormData()
      for (const [key,value] of Object.entries({fieldId, strategyMode, message, file})) form.append(key,value)
      if (sessionId.value) form.append('sessionId',sessionId.value)
      const row = await visionDiagnoseAgent(form,signal)
      if (version !== revision) return
      Object.assign(turn,row,{grounded:row.trace.grounded})
      engine.value = {provider:row.provider,model:row.model}
      sessionId.value = row.sessionId
      spatial.locate(row.spatialDirective)
      emit('refresh')
      loadSessions()
      return
    }
    await streamAgentChat({fieldId, sessionId:sessionId.value, message, strategyMode}, signal, (type,data) => {
      if (version !== revision) return
      switch (type) {
        case 'stage': turn.stage = data.message; break
        case 'trace': turn.trace = data; turn.stage = '正在凝练仲裁结论'; break
        case 'what_if': turn.whatIf = data; break
        case 'fleet_plan': turn.fleetPlan = data; break
        case 'actions': turn.actions = data; break
        case 'spatial': spatial.locate(data); break
        case 'sources': turn.sources = data; break
        case 'meta':
          if (!farmLog(turn,data.provider) && !['watchdog','memory'].includes(data.model)) engine.value = data
          break
        case 'delta': turn.answer += data.text; break
        case 'done':
          Object.assign(turn,data)
          if (turn.actions?.length) spatial.contextRevision++
          sessionId.value = data.sessionId
          loadSessions()
      }
    })
  } catch (error) {
    turn.retryFile = file
    turn.error = signal.aborted ? '已停止生成' : (error?.response?.data?.msg || error?.message || '诊断失败，请重试')
  } finally {
    turn.pending = false
    if (version === revision) pending.value = false
  }
}
watch([() => props.open, () => props.field?.id, () => spatial.pendingPrompt, pending, loading],
  ([open,id,prompt,busy,restoring]) => {
    if (!open || !id || !prompt || busy || restoring) return
    spatial.pendingPrompt = null
    send(prompt.message,prompt.file)
  }, { flush:'post' })
function updated(turn,index,result) {
  turn.actions[index] = result
  if (result.status==='EXECUTED' && result.actionType==='WATCHDOG_CREATE') spatial.refreshWatchdogs()
  if (result.status==='EXECUTED') emit('refresh',result)
}
</script>

<template>
  <section class="agent-tools" @keydown.esc.stop="historyOpen=false">
    <div class="modes" aria-label="种植策略">
      <button v-for="(name,key) in modes" :key="key" :aria-label="name" :aria-pressed="strategy===key" @click="changeStrategy(key)">
        <span>{{ name }}</span><span class="short-mode">{{ {BALANCED:'保产',COST_SAVER:'节本',ECO_GREEN:'减药'}[key] }}</span>
      </button>
    </div>
    <span class="engine" :class="engine?.provider" :title="engine?.model" tabindex="0">
      {{ engineLabel(engine?.provider,engine?.model) }}
    </span>
    <FieldMemoryPopover v-if="field" compact :field-id="field.id" :field-name="field.name" @show="historyOpen=spatial.watchdogOpen=false" />
    <button class="icon watchdog-trigger" aria-label="主动哨兵" :title="alertCount+' 条未读 · '+enabledCount+' 条值守中'"
      :aria-expanded="spatial.watchdogOpen" @click="spatial.watchdogOpen=!spatial.watchdogOpen">
      <Bell /><small v-if="alertCount || enabledCount" :class="{unread:alertCount}">{{ alertCount || enabledCount }}</small>
    </button>
    <button class="icon" aria-label="历史会话" :aria-expanded="historyOpen" :disabled="pending || loading" @click="spatial.watchdogOpen=false; historyOpen=!historyOpen"><Clock /></button>
    <button class="icon" aria-label="新建对话" :disabled="pending" @click="reset"><Plus /></button>
    <Transition name="agent-fade">
      <div v-if="historyOpen" class="history">
        <strong>历史会话</strong>
        <small v-if="!sessions.length">当前地块暂无会话</small>
        <button v-for="s in sessions" :key="s.id" :aria-current="s.id===sessionId" @click="replay(s)">
          <span>{{ s.title }}</span><small><time :datetime="s.updatedAt" :title="new Date(s.updatedAt).toLocaleString()">{{ sampleAge(s.updatedAt) }}</time> · {{ modes[s.strategyMode] }}</small>
        </button>
      </div>
    </Transition>
    <Transition name="agent-fade"><small v-if="hint" class="hint" role="status">{{ hint }}</small></Transition>
  </section>
  <Transition name="agent-fade">
    <AgentWatchdogPanel v-if="spatial.watchdogOpen" :fields="fields" @refresh="emit('refresh',$event)" />
  </Transition>
  <div ref="timeline" class="copilot-timeline" :class="{'is-welcome': !turns.length}" @click="historyOpen=spatial.watchdogOpen=false">
    <p v-if="problem" class="copilot-error" role="alert">{{ problem }}</p>
    <p v-if="loading" role="status">正在恢复历史会话…</p>
    <section v-if="!turns.length" class="copilot-welcome">
      <h3><Location />{{ field?.name ?? '选择要会诊的地块' }}</h3>
      <el-select v-if="!field" class="botanical-select" :teleported="false" placeholder="选择地块" @change="$emit('select',$event)">
        <el-option v-for="item in fields" :key="item.id" :value="item.id" :label="item.name" />
      </el-select>
      <template v-else>
        <div class="snapshot">
          <strong>{{ scenarios.scenario?.name }}</strong>
          <span v-if="field.currentGrowthStage">{{ field.currentGrowthStage }}</span>
          <span v-if="metrics?.relativeFcPct != null">{{ metrics.moistureSource==='simulated'?'模拟':'' }}墒情 {{ metrics.relativeFcPct.toFixed(1) }}% FC</span>
          <span v-if="metrics?.soilTempC != null">{{ metrics.soilTempSource==='simulated'?'模拟':'' }}地温 {{ metrics.soilTempC.toFixed(1) }} °C</span>
        </div>
        <div class="copilot-suggestions">
          <div class="fleet-prompts">
            <button @click="send('这周全基地只批 '+fleetBudget+' 元预算，先救哪块地？')">全基地 {{ fleetBudget.toLocaleString('zh-CN') }} 元排班</button>
            <button @click="send('盯着'+field.name+'，只要花针期土壤含水量低于 50% FC 且无雨，就自动起草补钙滴灌单发给我审')">设低墒情滴灌哨兵</button>
            <button class="note-demo" @click="send('记住'+field.name+'西头地势低洼爱积水')">记住{{ field.name }}西头地势低洼爱积水</button>
          </div>
          <button v-for="(prompt,index) in prompts" :key="prompt" @click="send(index===0 && pagePrompt ? prompt+'\n'+pagePrompt : prompt)">
            <span class="copilot-suggestion-icon"><component :is="promptIcons[index]" /></span>
            <span>{{ prompt }}</span><ArrowRight class="copilot-suggestion-arrow" />
          </button>
        </div>
      </template>
    </section>
    <article v-for="(turn,index) in turns" :key="turn.id ? 'saved-'+turn.id : 'current-'+index" class="copilot-turn">
      <small>{{ field?.name }} · {{ turn.trace?.scenario?.name ?? scenarios.scenario?.name }} · {{ modes[turn.strategyMode] }}</small>
      <p class="copilot-user-message">{{ turn.question }}</p>
      <AgentSafetyVetoBanner v-if="turn.trace?.safetyVeto === true" :safety="turn.trace.safety" />
      <AgentVisionCard v-if="turn.trace?.vision" :vision="turn.trace.vision" />
      <AgentTraceAccordion v-if="turn.trace?.expertSteps?.length" :trace="turn.trace" />
      <AgentWhatIfCard v-if="turn.whatIf" :comparison="turn.whatIf" :preview="turn.trace.proposedActionPreview"
        :field-id="field.id" :budget="turn.trace.intent.budget_yuan_per_mu" />
      <AgentFleetScheduleCard v-if="turn.fleetPlan" :plan="turn.fleetPlan" @focus="focusItem(turn.fleetPlan,$event)" />
      <AgentActionCard v-for="(action,i) in turn.actions" :key="action.id" :action="action"
        :target-field="turn.fleetPlan?.items.find(item=>item.fieldId===action.fieldId)?.fieldName"
        :saved="!!(turn.turnId || turn.id)" @updated="updated(turn,i,$event)" />
      <div class="copilot-answer">
        <p v-if="turn.pending && !turn.answer" class="rag-stage" role="status">{{ turn.stage }}</p>
        <AnswerContent v-if="turn.answer" :hide-quick-event="!!batch(turn)"
          :answer="turn.model==='memory' ? '地块记忆的保存状态以上方卡片为准。' : farmLog(turn) && batch(turn)?.status==='EXECUTED' ? '农事记录已写入地块档案。请按产品标签复核安全间隔期。' : turn.answer"
          :sources="citations(turn)" :actions="!!(turn.turnId || turn.id)"
          :grounded="turn.grounded" :streaming="turn.pending" :field-id="field.id" :area-mu="field.areaMu == null ? undefined : Number(field.areaMu)"
          event-host="#copilot-drawer" :field-name="field.name" />
        <small v-if="turn.provider">{{ attribution(turn) }}</small>
        <p v-if="turn.error" class="copilot-error">{{ turn.error }} <el-button link :disabled="pending" @click="send(turn.question,turn.retryFile)">重试</el-button></p>
      </div>
    </article>
  </div>
  <AgentInput ref="composer" v-model="question" class="drawer-input" :pending="pending" :disabled="!field || loading"
    placeholder="问农情、记农事或发叶图" @submit="send" @stop="controller.abort()" />
</template>
<style>
.drawer-input { grid-area:composer; border-top:1px solid #dce8e0; margin:8px 10px }
.agent-input:focus-within { outline:2px solid #155e4244; border-radius:16px }
.agent-tools { grid-area:context; position:relative; z-index:3; display:flex; align-items:center; gap:4px; padding:12px 16px; background:white; border-bottom:1px solid #dce8e0 }
.agent-tools button { border:0; background:transparent; color:#375848; font:inherit; cursor:pointer; min-height:34px; border-radius:18px }
.agent-tools button:disabled { opacity:.45; cursor:default }
.agent-tools .icon { display:grid; place-items:center; width:34px; padding:0 }
.watchdog-trigger { position:relative }
.watchdog-trigger small { position:absolute; top:0; right:0; border-radius:12px; background:#155e42; color:white; min-width:15px; font:11px/15px system-ui; font-variant-numeric:tabular-nums }
.watchdog-trigger .unread { background:#b86b11 }
.fleet-prompts { display:grid; grid-template-columns:1fr 1fr; gap:8px }
.fleet-prompts .note-demo { grid-column:1/-1 }
.bp-drawer .action textarea { border:1px solid #dce8e0; border-radius:10px; padding:8px; font:inherit; color:inherit; resize:vertical }
.bp-drawer .agent-tools .modes button { padding-inline:5px }
@media(max-width:400px){.bp-drawer .agent-tools .engine { display:block; overflow:hidden; white-space:nowrap; text-overflow:ellipsis }}
.bp-drawer .copilot-suggestions .fleet-prompts button { display:block; text-align:center; color:#155e42; background:#edf6ef; font-size:13px; padding:7px; min-height:44px }
.agent-tools .icon:hover,.agent-tools [aria-expanded=true] { background:#edf5ef }
.agent-tools svg,.copilot-welcome h3 svg { width:18px; height:18px }
.agent-tools .modes { display:flex; padding:3px; border-radius:24px; background:#f1f5f2; font-size:13px }
.agent-tools .modes button { padding:0 10px; white-space:nowrap }
.agent-tools [aria-pressed=true] { color:white; background:#155e42 }
.agent-tools .engine { margin-left:auto; display:flex; align-items:center; gap:5px; font-size:12px; color:#516d5d; white-space:nowrap }
.agent-tools .engine::before { content:''; width:6px; height:6px; background:#9daaa2; border-radius:50% }
.engine.openai_compat::before { background:#248153 }
.engine.ollama::before { background:#6e9782 }
.agent-tools .history,.agent-tools .hint { position:absolute; top:95%; right:14px; border:1px solid #dce8e0; border-radius:14px; background:white; padding:12px; box-shadow:0 6px 18px #193d2812; font-size:13px }
.agent-tools .history { width:min(330px,90vw); max-height:55dvh; overflow:auto; display:grid; gap:6px }
.agent-tools .history button { display:grid; gap:4px; min-width:0; padding:9px; border-radius:10px; text-align:left }
.agent-tools .history button:hover,.history [aria-current=true] { background:#f1f6f2 }
.history button span { overflow-wrap:anywhere; white-space:normal; line-height:1.5 }
.agent-tools .engine { min-width:0; white-space:normal; overflow-wrap:anywhere; line-height:1.35 }
.agent-tools .engine::before { flex:none }
.agent-tools .icon { flex:none }
.agent-tools .hint { left:16px; right:auto; color:#155e42 }
.bp-drawer .copilot-welcome { max-width:430px }
.copilot-welcome h3,.snapshot { display:flex; align-items:center; gap:7px; color:#155e42; flex-wrap:wrap }
.snapshot > * { border-radius:14px; padding:6px 10px; background:#eaf3ec; font-size:12px }
.snapshot span { background:white; border:1px solid #dce8e0 }
.copilot-turn { grid-template-columns:minmax(0,1fr); scroll-margin-top:12px }
.copilot-turn > small,.copilot-answer > small,.history small { color:#63786e; font-size:12px; display:block; margin-top:6px }
.bp-drawer .copilot-answer { font-size:14px }
@media(max-width:480px){
  .agent-tools { padding:7px 8px; gap:0 }
  .agent-tools .modes button { padding:0 6px; font-size:12px }
  .agent-tools .engine { font-size:11px; gap:3px }
  .bp-drawer .copilot-timeline { padding-inline:10px }
}
.agent-tools .short-mode { display:none }
@media(max-width:500px){.agent-tools .modes span:first-child { display:none }.agent-tools .short-mode { display:inline }.agent-tools .modes button { padding:0 4px }}
@media(max-width:370px){.agent-tools .engine { overflow:hidden; white-space:nowrap; text-overflow:ellipsis }}
@media(max-width:350px){.agent-tools { padding-inline:3px }.agent-tools .engine { font-size:10px; gap:2px }}
@media(pointer:coarse),(max-width:760px){.agent-tools button,.bp-drawer .el-button,.bp-drawer .bp-control { min-height:44px; min-width:44px }.bp-drawer textarea { font-size:16px }}
@media(prefers-reduced-motion:no-preference){
  .agent-fade-enter-active,.agent-fade-leave-active,.bp-drawer button { transition:transform 160ms ease,opacity 160ms ease }
  .agent-fade-enter-from,.agent-fade-leave-to { opacity:0; transform:translateY(-5px) }
  .bp-drawer button:active:not(:disabled) { transform:scale(.97) }
  .copilot-turn > *,.copilot-welcome { animation:agent-in 200ms ease }
  @keyframes agent-in { from { opacity:0; transform:translateY(5px) } }
}
</style>
