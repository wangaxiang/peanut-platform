<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ElButton, ElOption, ElSelect } from 'element-plus'
import { Bell, Clock, Plus, Location } from '@element-plus/icons-vue'
import AgentFleetScheduleCard from './AgentFleetScheduleCard.vue'
import AgentWatchdogPanel from './AgentWatchdogPanel.vue'
import FieldMemoryPopover from './FieldMemoryPopover.vue'
import { sampleAge } from '../api/agronomy'
import { getAgentTurns, listAgentSessions, streamAgentChat, visionDiagnoseAgent } from '../api/agent'
import { useAgentSpatial } from '../stores/agentSpatial'
import AgentInput from './AgentInput.vue'
import AgentActionCard from './AgentActionCard.vue'
import AgentAutonomyInbox from './AgentAutonomyInbox.vue'
import AgentVisionCard from './AgentVisionCard.vue'
import { useScenarioStore } from '../stores/scenario'
import AnswerContent from './AnswerContent.vue'
import AgentTraceAccordion from './AgentTraceAccordion.vue'

const props = defineProps({ field:Object, fields:Array, draft:Object, pagePrompt:String, open:Boolean })
const emit = defineEmits(['select','refresh','close','read'])
const spatial = useAgentSpatial()
const inboxCount = ref(0)
const tabs = { expert:'专家对话', autonomy:'今日田间晨报' }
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
const question = ref('')
const timeline = ref(null)
const pending = ref(false)
const loading = ref(false)
const problem = ref('')
let controller
let revision = 0
const prompts = ['今天这地该怎么管？','帮我安排一次无人机巡田','查一下最近有没有告警和病虫','打这遍药划不划算？']

// 工具阶段只有进度事件，客户端区间包含网络和下一轮推理时间。
function finishStage(turn) {
  if (turn.started == null) return
  turn.timings.push({ message:turn.stage, ms:Math.round(performance.now() - turn.started) })
  turn.started = null
}
function displayAnswer(answer) {
  if (!answer) return ''
  if (answer.startsWith('**')) return answer.replace(/^(\*\*[^\n]+?\*\*)(?=\S)/, '$1 ')
  if (/^[#>_*\x60\-\d]/.test(answer)) return answer
  return answer.replace(/^([^\n。！？*]+(?:[。！？]|$))/, '**$1** ')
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
watch([() => props.open, () => props.field?.id, () => scenarios.revision], ([open]) => {
  if (!open) {
    spatial.watchdogOpen = false
    composer.value?.stop()
    spatial.pendingPrompt = null
    historyOpen.value = false
    if (!turns.value.at(-1)?.fleetPlan) controller?.abort()
    return
  }
  loadSessions()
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
function submit(message, file) { return send(message, file) }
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
  turns.value.push({ localKey:'live-'+version, timings:[], question:message, answer:'', pending:true, stage:'正在思考…' })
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
      sessionId.value = row.sessionId
      spatial.locate(row.spatialDirective)
      emit('refresh')
      loadSessions()
      return
    }
    await streamAgentChat({fieldId, sessionId:sessionId.value, message}, signal, (type,data) => {
      if (version !== revision) return
      switch (type) {
        case 'stage':
          finishStage(turn)
          turn.stage = data.message
          turn.started = performance.now()
          break
        case 'trace': turn.trace = data; break
        case 'what_if': turn.whatIf = data; break
        case 'fleet_plan': turn.fleetPlan = data; break
        case 'actions': turn.actions = data; break
        case 'spatial':
          turn.spatialDirective = data
          spatial.locate(data)
          break
        case 'sources': turn.sources = data; break
        case 'delta':
          finishStage(turn)
          turn.answer += data.text
          break
        case 'done':
          finishStage(turn)
          if (data.spatialDirective) spatial.locate(data.spatialDirective)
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
    <strong class="agent-parcel" :title="field?.name"><Location />{{ field?.name || '选择地块' }}</strong>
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
    @read="emit('read',$event)" @count="inboxCount=$event" @select="emit('select',$event)" @refresh="emit('refresh',$event)" @follow-up="followUp" />
  <div v-show="spatial.drawerTab==='expert'" id="agent-panel-expert" class="agent-expert" role="tabpanel" aria-labelledby="agent-tab-expert">
  <div ref="timeline" class="copilot-timeline" :class="{'is-welcome': !turns.length}" @click="historyOpen=spatial.watchdogOpen=false">
    <p v-if="problem" class="copilot-error" role="alert">{{ problem }}</p>
    <p v-if="loading" role="status">正在恢复历史会话…</p>
    <section v-if="!turns.length" class="copilot-welcome">
      <h3>你好，我是{{ field ? field.name + '的' : '你的' }}田间管家。</h3>
      <el-select v-if="!field" class="botanical-select" :teleported="false" placeholder="选择地块" @change="$emit('select',$event)">
        <el-option v-for="item in fields" :key="item.id" :value="item.id" :label="item.name" />
      </el-select>
      <template v-else>
        <p>想知道地里咋样、该干啥农活，直接问我。开处方、安排巡田、处理告警、记农事，我也能帮你。</p>
        <div class="field-prompts">
          <button v-for="prompt in prompts" :key="prompt" :disabled="loading || pending" @click="send(prompt)">{{ prompt }}</button>
        </div>
      </template>
    </section>
    <article v-for="turn in turns" :key="turn.localKey || turn.id" class="copilot-turn">
      <p class="copilot-user-message">{{ turn.question }}</p>
      <span v-if="turn.pending && !turn.answer" class="field-progress" role="status">{{ turn.stage }}</span>
      <div v-if="turn.answer" class="copilot-answer">
        <AnswerContent :answer="displayAnswer(turn.answer)" :streaming="turn.pending" event-host="#copilot-drawer" />
      </div>
      <p v-if="turn.error" class="copilot-error" role="alert">{{ turn.error }}
        <el-button link :disabled="pending" @click="send(turn.question,turn.retryFile)">重试</el-button>
      </p>
      <button v-if="!turn.pending && turn.spatialDirective?.flyToFieldId && /定位|切换.*图层|地图|locate_on_map/i.test(turn.spatialDirective.focusReason)"
        class="map-focus" @click="spatial.locate(turn.spatialDirective); emit('close')"><Location />在地图上查看{{ turn.spatialDirective.fieldName }}</button>
      <AgentVisionCard v-if="turn.trace?.vision" :vision="turn.trace.vision" />
      <AgentFleetScheduleCard v-if="turn.fleetPlan" :plan="turn.fleetPlan" @focus="focusItem(turn.fleetPlan,$event)" />
      <AgentActionCard v-for="(action,i) in turn.actions" :key="action.id" :action="action"
        :target-field="turn.fleetPlan?.items.find(item=>item.fieldId===action.fieldId)?.fieldName || field?.name"
        :saved="!!(turn.turnId || turn.id)" @updated="updated(turn,i,$event)" @follow-up="followUp" />
      <AgentTraceAccordion v-if="!turn.pending" :trace="turn.trace" :comparison="turn.whatIf" :sources="turn.sources" :timings="turn.timings" />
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
.agent-tools .history { position:absolute; top:calc(100% + 5px); right:14px; width:min(330px,calc(100% - 28px)); max-height:55dvh; overflow:auto; display:grid; gap:6px; border:1px solid #dce8e0; border-radius:14px; background:white; padding:12px; box-shadow:0 6px 18px #193d2812; font-size:13px }
.agent-tools .history button { display:grid; gap:4px; min-width:0; padding:9px; border-radius:10px; text-align:left }
.agent-tools .history button:hover { background:#f1f6f2 }
.agent-tools .history [aria-current="true"] { background:#155e42; color:white }
.agent-tools .history [aria-current="true"] small { color:inherit }
.history button span { overflow-wrap:anywhere; white-space:normal; line-height:1.5 }
.agent-tools .icon { flex:none }
.copilot-turn { grid-template-columns:minmax(0,1fr); scroll-margin-top:12px }
.bp-drawer.is-dark { background:#10291f; color:#e3f2e8; color-scheme:dark }
.bp-drawer.is-dark :is(.copilot-answer,.trace,.drawer-input) { background:#19372a; color:#e3f2e8; border-color:#365747 }
.bp-drawer.is-dark :is(.trace button,.trace small,.drawer-input textarea) { color:#d6eddf }
.bp-drawer.is-dark .drawer-input :is(button:not(.send),.attachment) { background:#204635; color:#d5f0df; border-color:#365747 }
.is-dark :is(.agent-tools,.agent-tools .history) { background:#19372a; color:#e3f2e8; border-color:#365747 }
.is-dark .agent-tools :is(.icon,.history button) { color:#d6eddf }
.is-dark .agent-tools :is(.icon,.history button):hover { background:#28513d }
.is-dark .agent-tools :is(.icon[aria-expanded="true"],.history [aria-current="true"]) { background:#155e42; color:white }
@media(max-width:480px){
  .agent-tools { padding:7px 8px; gap:0 }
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

.agent-parcel { margin-right:auto; display:flex; align-items:center; gap:5px; min-width:0; overflow:hidden; white-space:nowrap; font-size:14px }
.bp-drawer .copilot-welcome { max-width:420px; line-height:1.8; font-size:15px; padding:10px }
.bp-drawer .copilot-welcome h3 { font-size:22px; line-height:1.45; overflow-wrap:anywhere }
.field-prompts { display:flex; flex-wrap:wrap; gap:10px; margin-top:24px }
.map-focus { display:flex; align-items:center; gap:6px; justify-self:start }
.map-focus svg { width:16px }
.map-focus,.field-prompts button,.field-progress { background:white; color:#185c40; border-radius:24px; border:1px solid #cddfd3; font-weight:500; line-height:1.5; font-family:inherit; font-size:14px; padding:10px 15px; cursor:pointer }
.field-prompts button:hover { background:#e3f3e7; border-color:#72a98b }
.field-progress { display:block; width:fit-content; max-width:100%; box-sizing:border-box; background:#e3f4e7; border:0; padding:7px 13px; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; cursor:default }
.field-progress::before { content:'●'; margin-right:8px; color:#369362 }
.bp-drawer .copilot-turn { gap:10px; margin:0 0 28px }
.bp-drawer .copilot-turn > .action { margin:0 }
.bp-drawer .copilot-answer { padding:14px 16px; font-size:14.5px; line-height:1.75 }
.bp-drawer .copilot-answer .answer-markdown :is(p,li,ol,ul) { font-size:14.5px; line-height:1.75; margin:5px 0 }
.bp-drawer .answer-markdown > :first-child { margin-top:0 }
.bp-drawer .answer-markdown > :last-child { margin-bottom:0 }
.bp-drawer .answer-markdown strong { font-weight:750 }
.bp-drawer .answer-markdown :is(ol,ul) { padding-inline-start:1.4em }
.is-dark .field-prompts button,.is-dark .field-progress { background:#204635; color:#e3f2e8; border-color:#47735e }
</style>
