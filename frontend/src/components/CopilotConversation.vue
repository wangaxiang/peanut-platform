<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ElButton, ElOption, ElSelect } from 'element-plus'
import { ArrowRight, Bell, Clock, Collection, DataAnalysis, DocumentAdd, Location, Plus, Sunny } from '@element-plus/icons-vue'
import AgentFleetScheduleCard from './AgentFleetScheduleCard.vue'
import AgentWatchdogPanel from './AgentWatchdogPanel.vue'
import FieldMemoryPopover from './FieldMemoryPopover.vue'
import { getFieldSummary } from '../api/fields'
import { sampleAge } from '../api/agronomy'
import { getAgentStatus, getAgentTurns, listAgentSessions, streamAgentChat, visionDiagnoseAgent } from '../api/agent'
import { useAgentSpatial } from '../stores/agentSpatial'
import AgentInput from './AgentInput.vue'
import AgentActionCard from './AgentActionCard.vue'
import AgentAutonomyInbox from './AgentAutonomyInbox.vue'
import AgentVisionCard from './AgentVisionCard.vue'
import { useScenarioStore } from '../stores/scenario'
import AnswerContent from './AnswerContent.vue'
import AgentTraceAccordion from './AgentTraceAccordion.vue'
import AgentSafetyVetoBanner from './AgentSafetyVetoBanner.vue'
import AgentWhatIfCard from './AgentWhatIfCard.vue'

const props = defineProps({ field:Object, fields:Array, draft:Object, pagePrompt:String, open:Boolean })
const emit = defineEmits(['select','refresh','close'])
const spatial = useAgentSpatial()
const inboxCount = ref(0)
const tabs = { expert:'专家对话', autonomy:'今日托管' }
function switchTab(tab) {
  spatial.drawerTab = tab
  historyOpen.value = false
  spatial.watchdogOpen = false
}
function navigateTabs(event) {
  const keys = Object.keys(tabs)
  if (!['ArrowLeft','ArrowRight','Home','End'].includes(event.key)) return
  event.preventDefault()
  const tab = event.key==='Home' ? keys[0] : event.key==='End' ? keys.at(-1) : keys.find(key=>key!==spatial.drawerTab)
  switchTab(tab)
  document.getElementById('agent-tab-'+tab)?.focus()
}
function followUp(prompt) {
  if (prompt.fieldId!==props.field?.id) emit('select',prompt.fieldId)
  switchTab('expert')
  spatial.pendingPrompt = prompt
}
const composer = ref()
const scenarios = useScenarioStore()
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
const problem = ref('')
let controller
let revision = 0
const combinedDraftPrompt = '帮我起草一次无人机巡田任务，并生成本周农情报告'
const prompts = computed(() => [
  { icon:Sunny, text:'当前地块墒情、气温和长势怎么样？' },
  { icon:Collection, text:`${props.field?.variety?.trim() || '花生'}种植密度和起垄标准是多少？` },
  { icon:DocumentAdd, text:combinedDraftPrompt },
  { icon:DataAnalysis, text:({
    flowering_drought:'花针期缺墒，滴灌补钙怎么安排？推演 7 日损益',
    pod_rain_lodging:'连阴雨遇上旺长和叶斑病，先排涝还是控旺？推演 7 日损益',
    filling_aflatoxin_harvest:'饱果期黄曲霉风险偏高，本周怎样控水起收？推演 7 日损益',
  })[scenarios.scenario?.code] ?? '全专家联合会诊：本周优先做什么？推演 7 日损益' },
])

function engineLabel(provider, model) {
  if (provider === 'connecting') return '连接中…'
  if (provider === 'deterministic') return '离线内核'
  if (provider === 'ollama') return '本地 ' + (model || 'Ollama')
  if (provider === 'openai_compat') return /deepseek/i.test(model) ? '云端 DeepSeek' : model ? '云端 ' + model : '云端模型'
  return '状态未知'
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
watch(() => props.draft, draft => { if (draft?.text != null) question.value = draft.text }, { flush:'post' })
onBeforeUnmount(() => controller?.abort())

async function replay(session) {
  const version = ++revision
  historyOpen.value = false
  loading.value = true
  problem.value = ''
  try {
    const rows = await getAgentTurns(session.id)
    if (version !== revision) return
    turns.value = rows.map(row => ({ ...row, question:row.userMessage, grounded:row.trace?.grounded }))
    const fleet = rows.findLast(row => row.fleetPlan)
    if (fleet) spatial.locate(fleet.spatialDirective)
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
function intentOf(turn) {
  const intent = turn.trace?.intent
  if (intent?.needsClarification && turn.trace?.expertSteps?.length === 0 && !turn.trace?.safetyVeto) return 'clarify'
  return turn.intent ?? intent?.intent
}
const draftIntents = ['PATROL_MISSION','GROWTH_REPORT','DIRECT_IRRIGATION','DIRECT_PRESCRIPTION']
const progress = {
  PATROL_MISSION:'正在规划无人机巡田任务…', GROWTH_REPORT:'正在准备农情报告卡片…',
  DIRECT_IRRIGATION:'正在校验护栏并起草作业卡…', DIRECT_PRESCRIPTION:'正在校验护栏并起草作业卡…',
  clarify:'正在回复…', GENERAL_CHAT:'正在回复…',
  QUICK_STATUS:'正在整理实时农情…', KNOWLEDGE_QA:'正在整理农技解答…',
}
const simpleAnswer = turn => ['clarify','GENERAL_CHAT',...draftIntents].includes(intentOf(turn))
const fullConsult = turn => (turn.trace?.expertSteps?.length ?? 0) > 1 && !!turn.whatIf
function farmLog(turn,provider=turn.provider) {
  return intentOf(turn)==='FARM_LOG' && provider==='deterministic'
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
  const intent = intentOf(turn)
  const modelName = engineLabel(turn.provider,turn.model)
  if (simpleAnswer(turn)) return modelName
  if (intent==='QUICK_STATUS') {
    return turn.provider==='deterministic' ? '由离线内核读取实时观测' : '由'+modelName+' 结合实时观测生成'
  }
  if (intent==='KNOWLEDGE_QA') {
    return turn.provider==='deterministic' ? '由离线农技知识库生成' : '由'+modelName+' 结合农技知识库生成'
  }
  return turn.provider==='deterministic' ? '由离线内核依据确定性证据生成'
    : '由'+modelName+' 结合确定性引擎生成'
}
function citations(turn) {
  if (turn.pending) return []
  return (turn.sources ?? []).map(source => {
    const index = turn.trace?.ragPassages?.findIndex(hit => hit?.id === source.id) ?? -1
    return { ...source, chunkId:source.id, citationNumber:index >= 0 ? index + 1 : undefined }
  })
}
async function submit(message, file) {
  if (file || message.trim().replace(/[。！!]$/,'') !== combinedDraftPrompt) return send(message,file)
  const nextRevision = revision + 1
  const drafted = await send('帮我起草一次无人机巡田任务')
  if (drafted && revision === nextRevision && props.open) await send('帮我生成本周农情报告')
}
async function send(message, file) {
  if ((!message.trim() && !file) || pending.value || loading.value || !props.field) return
  if (!message.trim()) message = '诊断这张叶图'
  const version = ++revision
  const fieldId = props.field.id
  controller = new AbortController()
  const { signal } = controller
  pending.value = true
  historyOpen.value = false
  question.value = problem.value = ''
  turns.value.push({ question:message, answer:'', pending:true, stage:'正在思考…' })
  const turn = turns.value.at(-1)
  await nextTick()
  timeline.value?.lastElementChild?.scrollIntoView({block:'start'})
  try {
    if (file) {
      turn.stage = '正在识别叶图并核对用药记录'
      const form = new FormData()
      for (const [key,value] of Object.entries({fieldId, message, file})) form.append(key,value)
      if (sessionId.value) form.append('sessionId',sessionId.value)
      const row = await visionDiagnoseAgent(form,signal)
      if (version !== revision) return
      Object.assign(turn,row,{grounded:row.trace?.grounded})
      engine.value = {provider:row.provider,model:row.model}
      sessionId.value = row.sessionId
      spatial.locate(row.spatialDirective)
      emit('refresh')
      loadSessions()
      return
    }
    await streamAgentChat({fieldId, sessionId:sessionId.value, message}, signal, (type,data) => {
      if (version !== revision) return
      switch (type) {
        case 'stage': turn.stage = data.message; break
        case 'trace': {
          turn.trace = data
          turn.stage = progress[intentOf(turn)] ?? '正在整理会诊结果…'
          break
        }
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
    return version === revision && !signal.aborted && !!turn.turnId
  } catch (error) {
    turn.retryFile = file
    turn.error = signal.aborted ? '已停止生成' : (error?.response?.data?.msg || error?.message || '诊断失败，请重试')
  } finally {
    turn.pending = false
    if (version === revision) pending.value = false
  }
}
watch([() => props.open, () => props.field?.id, () => spatial.pendingPrompt, () => spatial.drawerTab, pending, loading],
  ([open,id,prompt,tab,busy,restoring]) => {
    if (!open || !id || !prompt || tab!=='expert' || busy || restoring || (prompt.fieldId && prompt.fieldId!==id)) return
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
  <div class="agent-tabs" role="tablist" aria-label="Agri-Agent 工作区" @keydown="navigateTabs">
    <button v-for="(label,tab) in tabs" :id="'agent-tab-'+tab" :key="tab" type="button" role="tab"
      :aria-controls="'agent-panel-'+tab" :aria-selected="spatial.drawerTab===tab" :tabindex="spatial.drawerTab===tab?0:-1"
      @click="switchTab(tab)">
      {{ label }} <span v-if="tab==='autonomy' && inboxCount" :aria-label="inboxCount+' 条待审批'">{{ inboxCount }}</span>
    </button>
  </div>
  <section v-show="spatial.drawerTab==='expert'" class="agent-tools" @keydown.esc.stop="historyOpen=false">
    <span class="engine" :class="engine?.provider" :title="engine?.model" role="status">
      <span>{{ engineLabel(engine?.provider,engine?.model) }}</span>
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
          <span>{{ s.title }}</span><small><time :datetime="s.updatedAt" :title="new Date(s.updatedAt).toLocaleString()">{{ sampleAge(s.updatedAt) }}</time></small>
        </button>
      </div>
    </Transition>
    <Transition name="agent-fade">
      <AgentWatchdogPanel v-if="spatial.watchdogOpen && spatial.drawerTab==='expert'" :fields="fields" @refresh="emit('refresh',$event)" />
    </Transition>
  </section>
  <AgentAutonomyInbox v-show="spatial.drawerTab==='autonomy'" id="agent-panel-autonomy"
    role="tabpanel" aria-labelledby="agent-tab-autonomy" :open="open" :field="field" :fields="fields"
    @count="inboxCount=$event" @select="emit('select',$event)" @refresh="emit('refresh',$event)" @follow-up="followUp" />
  <div v-show="spatial.drawerTab==='expert'" id="agent-panel-expert" class="agent-expert" role="tabpanel" aria-labelledby="agent-tab-expert">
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
          <button v-for="prompt in prompts" :key="prompt.text" :disabled="loading" @click="submit(prompt.text)">
            <span class="copilot-suggestion-icon"><component :is="prompt.icon" aria-hidden="true" /></span>
            <span>{{ prompt.text }}</span><ArrowRight class="copilot-suggestion-arrow" aria-hidden="true" />
          </button>
        </div>
      </template>
    </section>
    <article v-for="(turn,index) in turns" :key="turn.id ? 'saved-'+turn.id : 'current-'+index" class="copilot-turn">
      <p class="copilot-user-message">{{ turn.question }}</p>
      <AgentSafetyVetoBanner v-if="turn.trace?.safetyVeto === true" :safety="turn.trace.safety" />
      <AgentVisionCard v-if="turn.trace?.vision" :vision="turn.trace.vision" />
      <AgentTraceAccordion v-if="turn.trace?.expertSteps?.length" :trace="turn.trace" />
      <small v-if="fullConsult(turn) && turn.trace.autoStrategyReason" class="strategy-reason">{{ turn.trace.autoStrategyReason }}</small>
      <AgentWhatIfCard v-if="turn.whatIf" :comparison="turn.whatIf" :preview="turn.trace?.proposedActionPreview"
        :field-id="field.id" :budget="turn.trace?.intent?.budget_yuan_per_mu" :blocked="turn.trace?.safetyVeto === true" />
      <AgentFleetScheduleCard v-if="turn.fleetPlan" :plan="turn.fleetPlan" @focus="focusItem(turn.fleetPlan,$event)" />
      <AgentActionCard v-for="(action,i) in turn.actions" :key="action.id" :action="action"
        :target-field="turn.fleetPlan?.items.find(item=>item.fieldId===action.fieldId)?.fieldName"
        :saved="!!(turn.turnId || turn.id)" @updated="updated(turn,i,$event)" @follow-up="followUp" />
      <div class="copilot-answer">
        <p v-if="turn.pending && !turn.answer" class="rag-stage" role="status">{{ turn.stage }}</p>
        <AnswerContent v-if="turn.answer" :hide-quick-event="!!batch(turn) || ['GENERAL_CHAT','QUICK_STATUS','KNOWLEDGE_QA'].includes(intentOf(turn))"
          :answer="turn.model==='memory' ? '地块记忆的保存状态以上方卡片为准。' : farmLog(turn) && batch(turn)?.status==='EXECUTED' ? '农事记录已写入地块档案。请按产品标签复核安全间隔期。' : turn.answer"
          :sources="citations(turn)" :actions="!!(turn.turnId || turn.id) && !simpleAnswer(turn)"
          :grounded="turn.grounded" :streaming="turn.pending" :field-id="field.id" :area-mu="field.areaMu == null ? undefined : Number(field.areaMu)"
          event-host="#copilot-drawer" :field-name="field.name" />
        <small v-if="turn.provider">{{ attribution(turn) }}</small>
        <p v-if="turn.error" class="copilot-error">{{ turn.error }} <el-button link :disabled="pending" @click="send(turn.question,turn.retryFile)">重试</el-button></p>
      </div>
    </article>
  </div>
  <AgentInput ref="composer" v-model="question" class="drawer-input" :pending="pending" :disabled="!field || loading"
    placeholder="随便聊聊、问农情、记农事或发叶图" @submit="submit" @stop="controller.abort()" />
  </div>
</template>
<style>
.agent-tabs { grid-area:tabs; display:flex; gap:5px; padding:3px; margin:5px 16px; border-radius:14px; background:var(--botanical-switch-track); border:1px solid var(--botanical-switch-line) }
.agent-tabs button { min-height:44px; border:0; background:transparent; border-radius:10px; padding:0 12px; color:var(--botanical-switch-ink); font:inherit; cursor:pointer }
.agent-tabs button[aria-selected="false"]:hover { background:var(--botanical-switch-hover) }
.agent-tabs button[aria-selected="true"] { background:#155e42; color:#fff; font-weight:650; box-shadow:var(--botanical-switch-shadow) }
.agent-tabs button span { padding:0 6px; border-radius:12px; background:#155e42; color:white; font-size:.76rem; font-variant-numeric:tabular-nums }
.agent-tabs button[aria-selected="true"] span { background:#fff; color:#155e42 }
.is-dark .agent-tabs { color-scheme:dark }
.agent-expert { grid-area:timeline; min-height:0; min-width:0; display:grid; grid-template-rows:minmax(0,1fr) auto; grid-template-areas:"timeline" "composer" }
.drawer-input { grid-area:composer; border-top:1px solid #dce8e0; margin:8px 10px }
.agent-input:focus-within { outline:2px solid #155e4244; border-radius:16px }
.agent-tools { grid-area:context; position:relative; z-index:3; display:flex; align-items:center; gap:3px; padding:7px 14px; background:white; border-bottom:1px solid #dce8e0 }
.agent-tools > .watch-panel { top:calc(100% + 5px) }
.agent-tools > button,.agent-tools .history button { border:0; background:transparent; color:#375848; font:inherit; cursor:pointer; min-height:34px; border-radius:10px }
.agent-tools button:disabled { opacity:.45; cursor:default }
.agent-tools .icon { display:grid; place-items:center; width:34px; padding:0 }
.watchdog-trigger { position:relative }
.watchdog-trigger small { position:absolute; top:0; right:0; border-radius:12px; background:#155e42; color:white; min-width:15px; font:11px/15px system-ui; font-variant-numeric:tabular-nums }
.watchdog-trigger .unread { background:#b86b11 }
.bp-drawer .action textarea { border:1px solid #dce8e0; border-radius:10px; padding:8px; font:inherit; color:inherit; resize:vertical }
.agent-tools .icon:hover { background:#edf5ef }
.agent-tools .icon[aria-expanded="true"] { background:#155e42; color:white }
.agent-tools svg,.copilot-welcome h3 svg { width:18px; height:18px }
.agent-tools .engine { margin-inline-end:auto; min-width:0; display:flex; align-items:center; gap:6px; padding:4px 9px; font-size:12px; line-height:1.4; color:#345947; background:#edf6ef; border:1px solid #d8e9df; border-radius:999px }
.engine > span { min-width:0; overflow:hidden; white-space:nowrap; text-overflow:ellipsis }
.agent-tools .engine::before { content:''; flex:none; width:7px; height:7px; background:#77877e; border-radius:50% }
.engine.openai_compat::before { background:#248153 }
.engine.ollama::before { background:#428463 }
.agent-tools .history { position:absolute; top:calc(100% + 5px); right:14px; width:min(330px,calc(100% - 28px)); max-height:55dvh; overflow:auto; display:grid; gap:6px; border:1px solid #dce8e0; border-radius:14px; background:white; padding:12px; box-shadow:0 6px 18px #193d2812; font-size:13px }
.agent-tools .history button { display:grid; gap:4px; min-width:0; padding:9px; border-radius:10px; text-align:left }
.agent-tools .history button:hover { background:#f1f6f2 }
.agent-tools .history [aria-current="true"] { background:#155e42; color:white }
.agent-tools .history [aria-current="true"] small { color:inherit }
.history button span { overflow-wrap:anywhere; white-space:normal; line-height:1.5 }
.agent-tools .icon { flex:none }
.bp-drawer .copilot-welcome { max-width:430px }
.copilot-welcome h3,.snapshot { display:flex; align-items:center; gap:7px; color:#155e42; flex-wrap:wrap }
.snapshot > * { border-radius:14px; padding:6px 10px; background:#eaf3ec; font-size:12px }
.snapshot span { background:white; border:1px solid #dce8e0 }
.copilot-turn { grid-template-columns:minmax(0,1fr); scroll-margin-top:12px }
.strategy-reason,.copilot-answer > small,.history small { color:#63786e; font-size:12px; display:block; margin-top:5px }
.strategy-reason { margin:0 2px }
.bp-drawer .copilot-answer { font-size:14px }
.bp-drawer.is-dark { background:#10291f; color:#e3f2e8; color-scheme:dark }
.bp-drawer.is-dark :is(.copilot-answer,.trace,.drawer-input) { background:#19372a; color:#e3f2e8; border-color:#365747 }
.bp-drawer.is-dark :is(.trace button,.trace small,.drawer-input textarea) { color:#d6eddf }
.bp-drawer.is-dark .drawer-input :is(button:not(.send),.attachment) { background:#204635; color:#d5f0df; border-color:#365747 }
.is-dark :is(.agent-tools,.agent-tools .history) { background:#19372a; color:#e3f2e8; border-color:#365747 }
.is-dark .agent-tools :is(.icon,.history button) { color:#d6eddf }
.is-dark .agent-tools :is(.icon,.history button):hover { background:#28513d }
.is-dark .agent-tools :is(.icon[aria-expanded="true"],.history [aria-current="true"]) { background:#155e42; color:white }
.is-dark .agent-tools .engine { background:#204635; color:#d5f0df; border-color:#365747 }
.is-dark .engine:is(.openai_compat,.ollama)::before { background:#84d6a7 }
.is-dark :is(.copilot-welcome h3,.strategy-reason,.copilot-answer > small,.agent-tools .history small) { color:#b0ccb9 }
.is-dark .snapshot > * { background:#204635; border-color:#365747; color:#ddf2e4 }
.is-dark .copilot-suggestions button { background:#19372a; border-color:#365747; color:#e3f2e8 }
.is-dark .copilot-suggestions button:is(:hover,:focus-visible) { border-color:#8ab39b }
.is-dark .copilot-suggestion-icon { background:#254b37; color:#a9edbf }
@media(max-width:480px){
  .agent-tools { padding:7px 8px; gap:0 }
  .agent-tools .engine { font-size:11px; gap:4px; padding-inline:6px }
  .bp-drawer .copilot-timeline { padding-inline:10px }
}
@media(pointer:coarse),(max-width:760px){.agent-tools button,.bp-drawer .el-button,.bp-drawer .bp-control { min-height:44px; min-width:44px }.bp-drawer textarea { font-size:16px }}
@media(prefers-reduced-motion:no-preference){
  .agent-fade-enter-active,.agent-fade-leave-active,.bp-drawer button { transition:transform 160ms ease,opacity 160ms ease }
  .agent-fade-enter-from,.agent-fade-leave-to { opacity:0; transform:translateY(-5px) }
  .bp-drawer button:active:not(:disabled) { transform:scale(.97) }
  .copilot-turn > *,.copilot-welcome { animation:agent-in 200ms ease }
  @keyframes agent-in { from { opacity:0; transform:translateY(5px) } }
}
</style>
