<script setup>
import { computed, ref, watch } from 'vue'
import { ElDrawer, ElOption, ElSelect } from 'element-plus'
import { Setting, Sunny } from '@element-plus/icons-vue'
import AgentActionCard from './AgentActionCard.vue'
import {
  batchApproveAgentActions,
  getAutonomyInbox,
  patrolAutonomyNow,
  simulateAutonomyDay,
  updateAutonomyPolicy,
} from '../api/agent'
import { useAgentSpatial } from '../stores/agentSpatial'
import { useAuthStore } from '../stores/auth'
import { useScenarioStore } from '../stores/scenario'

const props = defineProps({ field: Object, fields: Array, open: Boolean })
const emit = defineEmits(['select', 'count', 'refresh', 'follow-up', 'read'])
const auth = useAuthStore(), scenarios = useScenarioStore(), spatial = useAgentSpatial()

const modes = [
  { key:'GUARDED_AUTO', label:'全自动托管', detail:'自动巡检、派飞、处理设备告警，条件合适时可自动下发施药和限额内的清水滴灌。' },
  { key:'SEMI_AUTO', label:'帮我起草待确认', detail:'发现问题就把单子备好，每一件都等你确认。' },
  { key:'ADVISORY', label:'仅提醒不操作', detail:'只看晨报和异常提醒，不建单，不操作设备。' },
]
const modeLabels = { GUARDED_AUTO:'全自动托管运行中', SEMI_AUTO:'帮我起草待确认', ADVISORY:'仅提醒' }
const defaultSchedule = {
  morningPatrolEnabled: true,
  eventTriggerEnabled: true,
  autoReflectionEnabled: true,
  eveningWrapEnabled: true,
  maxAutoWaterM3PerMu: 0.25,
  maxDailyAutoBudgetYuan: 500,
  morningPatrolTime: '06:30',
  eveningWrapTime: '20:30',
  eventCooldownHours: 2,
  quietHoursEnabled: false,
  quietHoursStart: '22:00',
  quietHoursEnd: '06:00',
}
const phases = {
  MORNING_PATROL: '晨间巡检',
  EVENT_RESPONSE: '事件介入',
  AUTO_REFLECTION: '自动复盘',
  EVENING_WRAP: '晚间预告',
  SIMULATED_DAY: '一天托管演练',
}
const timeFmt = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const dayFmt = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', month: 'numeric', day: 'numeric' })
const dateKeyFmt = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' })

const writable = computed(() => !auth.enabled || ['ADMIN', 'OPERATOR'].includes(auth.user?.role))
const isDemo = computed(() => !!scenarios.scenario?.active)

const model = ref(null)
const draft = ref(null)
const busy = ref('')
const loadError = ref('')
const feedback = ref('')
const feedbackError = ref(false)
const settingsOpen = ref(false)
const recentDecisions = ref([])
const batchNotes = ref([])
const highlightRuns = ref([])
const actionInFlight = ref([])
const editedIds = ref([])
const locked = computed(() => !!busy.value || !!actionInFlight.value.length)
let version = 0, request = 0

function normalizePolicy(policy) {
  return { ...defaultSchedule, ...(policy || {}) }
}

const pending = computed(() => model.value?.pendingActions ?? [])
const safe = computed(() => pending.value.filter(action => {
  const payload = action.proposedPayload
  return !editedIds.value.includes(action.id) && !payload?.autoLaunch && action.status === 'PENDING' && action.safetyLevel === 'L2' && payload
    && !payload.acknowledgeWarnings && !payload.requiresAcknowledgement && !action.vetoReason
}).slice(0, 50))
const changed = computed(() => {
  if (!draft.value || !model.value?.policy) return false
  const current = normalizePolicy(model.value.policy)
  return Object.keys(current).some(key => draft.value[key] !== current[key])
})
const runs = computed(() => {
  const newest = model.value?.recentRuns ?? []
  const order = new Map(highlightRuns.value.map((id, index) => [id, index]))
  const featured = newest.filter(run => order.has(run.id)).sort((a, b) => order.get(a.id) - order.get(b.id))
  return [...featured, ...newest.filter(run => !order.has(run.id))]
})
const count = computed(() => pending.value.length)
watch(() => spatial.drawerTab, tab => { if (tab !== 'autonomy') settingsOpen.value = false })
watch([model, () => spatial.drawerTab], ([inbox, tab]) => {
  const id = props.field?.id
  if (!props.open || !id || !inbox) return
  spatial.setAutonomy(id, inbox)
  if (tab === 'autonomy' && !isDemo.value) emit('read', id)
}, { flush:'post' })
watch(count, value => emit('count', value), { immediate: true })
function errorText(error) {
  return error.response?.data?.msg || error.message
}

async function refresh() {
  const fieldId = props.field?.id
  if (!fieldId || !props.open) return
  const current = ++request
  try {
    const result = await getAutonomyInbox(fieldId)
    if (current !== request) return
    const previous = new Map(pending.value.map(action => [action.id, action]))
    const pendingActions = result.pendingActions.map(action => {
      const prior = previous.get(action.id)
      return prior && JSON.stringify(prior) === JSON.stringify(action) ? prior : action
    })
    const policy = normalizePolicy(result.policy)
    if (!changed.value) draft.value = { ...policy }
    model.value = { ...result, policy, pendingActions }
    loadError.value = ''
  } catch (error) {
    if (current === request) loadError.value = errorText(error)
  }
}

watch([() => props.open, () => props.field?.id, () => props.fields?.length], ([open, fieldId]) => {
  if (open && !fieldId && props.fields?.length === 1) emit('select', props.fields[0].id)
}, { immediate: true })

watch([() => props.open, () => props.field?.id, () => scenarios.revision, () => auth.user?.id], ([open, fieldId], _, cleanup) => {
  version++
  request++
  model.value = draft.value = null
  recentDecisions.value = []
  actionInFlight.value = []
  batchNotes.value = []
  highlightRuns.value = []
  editedIds.value = []
  settingsOpen.value = false
  loadError.value = feedback.value = busy.value = ''
  feedbackError.value = false
  if (!open || !fieldId) return
  refresh()
  const timer = setInterval(() => {
    if (!document.hidden && !busy.value && !actionInFlight.value.length) refresh()
  }, 30000)
  cleanup(() => { clearInterval(timer); version++; request++ })
}, { immediate: true })

watch(() => spatial.contextRevision, () => { if (!busy.value) refresh() })

async function mutate(kind, operation, done) {
  if (!writable.value || busy.value || actionInFlight.value.length || !props.field) return
  const current = version
  request++
  busy.value = kind
  feedback.value = ''
  feedbackError.value = false
  try {
    const result = await operation(props.field.id)
    if (current !== version) return
    done(result)
    await refresh()
  } catch (error) {
    if (current !== version) return
    feedback.value = errorText(error)
    feedbackError.value = true
    if (kind === 'batch' || kind === 'simulation' || kind === 'patrol') await refresh()
  } finally {
    if (current === version) busy.value = ''
  }
}

function save() {
  return mutate('policy', id => updateAutonomyPolicy(id, { ...draft.value }), policy => {
    const normalized = normalizePolicy(policy)
    model.value = { ...model.value, policy:normalized }
    draft.value = { ...normalized }
    settingsOpen.value = false
    feedback.value = '托管设置已保存'
  })
}
function cancelSettings() {
  if (model.value?.policy) draft.value = normalizePolicy(model.value.policy)
  settingsOpen.value = false
}

function mergeDayResult(result) {
  highlightRuns.value = result.runs.map(run => run.id)
  const fresh = new Set(highlightRuns.value)
  const cards = new Map(pending.value.map(action => [action.id, action]))
  result.pendingActions.forEach(action => cards.set(action.id, action))
  const nextPending = [...cards.values()]
  model.value = {
    ...model.value,
    pendingActions: nextPending,
    recentRuns: [...result.runs, ...runs.value.filter(run => !fresh.has(run.id))].slice(0, 20),
  }
}

function patrolNow() {
  return mutate('patrol', fieldId => patrolAutonomyNow({ fieldId }), result => {
    mergeDayResult(result)
    const first = result.runs[0]
    if (result.pendingActions.length) {
      feedback.value = `巡检完成，已为你起草 ${result.pendingActions.length} 条待审批工单`
    } else if (first?.status === 'VETOED') {
      feedback.value = `巡检触发安全红线：${first.summary}`
    } else if (first?.status === 'AUTO_EXECUTED') {
      feedback.value = '巡检完成，已在安全护栏内自动下发清水滴灌'
    } else {
      feedback.value = `巡检完成：${first?.summary || '当前农情平稳，暂无急迫风险'}`
    }
    emit('refresh', result.runs.some(run=>run.status==='AUTO_EXECUTED')
      ? { fieldId:props.field.id, actionType:'IRRIGATION_TASK' } : undefined)
  })
}

function simulate() {
  return mutate('simulation', fieldId => simulateAutonomyDay({ fieldId }), result => {
    mergeDayResult(result)
    settingsOpen.value = false
    feedback.value = result.pendingActions.length
      ? `已完成 ${result.runs.length} 段托管演练，起草 ${result.pendingActions.length} 条待审批工单`
      : `已完成 ${result.runs.length} 段托管演练，未产生需人工审批的新工单`
    emit('refresh')
  })
}

function resolve(actions) {
  const decisions = new Map(actions.map(action => [action.id, action]))
  editedIds.value = editedIds.value.filter(id => !decisions.has(id))
  model.value = { ...model.value, pendingActions: pending.value.filter(action => !decisions.has(action.id)) }
  recentDecisions.value = [...actions, ...recentDecisions.value.filter(action => !decisions.has(action.id))]
}

function batchApprove() {
  if (!safe.value.length) return
  const ids = safe.value.map(action => action.id)
  batchNotes.value = []
  return mutate('batch', () => batchApproveAgentActions(ids), result => {
    resolve(result.approved.map(item => item.receipt))
    batchNotes.value = [...result.skipped, ...result.failed]
    feedback.value = batchNotes.value.length
      ? `已批量通过 ${result.approved.length} 条，另有 ${batchNotes.value.length} 条需逐条确认`
      : `已批量通过 ${result.approved.length} 条安全工单`
    if (result.approved.length) emit('refresh', result.approved.map(item => item.receipt))
  })
}

function markBusy(id, active) {
  actionInFlight.value = active ? [...actionInFlight.value, id] : actionInFlight.value.filter(value => value !== id)
}

function updated(action) {
  if (action.fieldId !== props.field?.id) return
  resolve([action])
  emit('refresh', action)
  refresh()
}


function markEdited(id, dirty) {
  editedIds.value = editedIds.value.filter(value => value !== id)
  if (dirty) editedIds.value.push(id)
}
function runTime(run) {
  const value = new Date(run.createdAt)
  if (!run.createdAt || !Number.isFinite(+value)) return ''
  if (dateKeyFmt.format(value) !== dateKeyFmt.format(new Date())) return dayFmt.format(value) + ' ' + timeFmt.format(value)
  return timeFmt.format(value)
}

</script>
<template>
  <div class="autonomy">
    <label v-if="!field" class="autonomy-select">选择托管地块
      <el-select class="botanical-select" :teleported="false" @change="emit('select', $event)">
        <el-option v-for="item in fields" :key="item.id" :label="item.name" :value="item.id" />
      </el-select>
    </label>

    <p v-if="loadError" class="autonomy-error" role="alert">
      暂时无法读取托管台：{{ loadError }}
      <button type="button" @click="refresh">重试</button>
    </p>
    <p v-else-if="field && !model" class="autonomy-loading" role="status">正在读取托管状态…</p>

    <template v-if="model">

      <section class="bp-decision-hero">
        <header>
          <h3><Sunny aria-hidden="true"/>今日田间晨报</h3>
          <button class="settings" :disabled="locked" @click="settingsOpen=true"><Setting aria-hidden="true"/>托管设置</button>
        </header>
        <button class="mode-badge" :disabled="locked" @click="settingsOpen=true">
          <span aria-hidden="true">●</span>{{ modeLabels[model.policy.mode] || '托管设置' }}
        </button>
        <p v-if="isDemo || !model.morningBriefing?.includes(field.name)" class="parcel">{{ field.name }}{{ isDemo ? ' · 演练' : '' }}</p>
        <p class="brief">{{ model.morningBriefing || '晨报正在准备中，稍后回来看看。' }}</p>
        <p class="totals">今日已自动办妥 <b>{{ model.autoDoneToday ?? model.summaryCounts?.autoCompleted ?? 0 }}</b> 项 · 待你拍板 <b>{{ count }}</b> 项</p>
        <button v-if="writable" class="primary" :disabled="locked || isDemo" @click="patrolNow">
          {{ busy==='patrol' ? '正在巡检…' : '立刻全田巡检' }}
        </button>
        <p v-if="isDemo">演练中，可在托管设置里模拟完整一天。</p>
      </section>
      <p v-if="feedback" role="status" :class="{error:feedbackError}">{{ feedback }}</p>
      <section class="decisions">
        <header>
          <h3>需要你拍板的事</h3>
          <button v-if="writable && count" class="primary" :disabled="locked || !safe.length" @click="batchApprove">一键全部确认</button>
        </header>
        <p v-if="count && writable && safe.length !== count" class="notice">
          可批量确认 {{ safe.length }} 项。修改过、需安全复核或超出单批上限的事项，请逐条确认。
        </p>
        <p v-if="!count" class="calm">今天田间一切平稳，暂无需你动手</p>
        <p v-for="note in batchNotes" :key="note.id">#{{ note.id }} {{ note.reason }}</p>
        <AgentActionCard v-for="action in pending" :key="action.id" :action="action" saved
          :target-field="action.fieldId === field.id ? field.name : ''" :locked="!!busy || actionInFlight.some(id=>id!==action.id)"
          @busy="markBusy(action.id,$event)" @edited="markEdited(action.id,$event)" @updated="updated" @follow-up="emit('follow-up',$event)" />
        <div v-for="item in recentDecisions" :key="item.id" class="receipt">
          {{ item.status==='EXECUTED' ? '已办妥' : '已取消' }}
          <a v-if="item.receipt?.deepLink" :href="item.receipt.deepLink">查看办理结果</a>
        </div>
        <details class="log">
          <summary>查看近期自动托管记录（{{ runs.length }}）</summary>
          <article v-for="run in runs" :key="run.id">
            <header><strong>{{ run.headline || phases[run.runType] }}</strong><time :datetime="run.createdAt">{{ runTime(run) }}</time></header>
            <p>{{ run.summary }}</p>
            <a v-if="run.metrics?.deepLink?.startsWith('#/')" :href="run.metrics.deepLink">查看成果 →</a>
          </article>
        </details>
      </section>

      <el-drawer v-model="settingsOpen" append-to="#copilot-drawer" title="托管设置" direction="rtl"
        size="min(455px, 100%)" class="field-settings" destroy-on-close :lock-scroll="false" @close="cancelSettings">
        <form v-if="draft" id="autonomy-form" class="settings-form" @submit.prevent="save">
          <fieldset :disabled="!writable || locked">
            <legend>{{ field.name }} · 托管方式</legend>
            <label v-for="mode in modes" :key="mode.key" class="mode" :class="{ selected:draft.mode===mode.key }">
              <input type="radio" name="mode" v-model="draft.mode" :value="mode.key">
              <span><strong>{{ mode.label }}</strong>{{ mode.detail }}</span>
            </label>
            <h4>巡检与提醒</h4>
            <label><input type="checkbox" v-model="draft.morningPatrolEnabled">早晨巡检
              <input type="time" v-model="draft.morningPatrolTime" required :disabled="!draft.morningPatrolEnabled" aria-label="早晨巡检时间"></label>
            <label><input type="checkbox" v-model="draft.eveningWrapEnabled">晚间汇总
              <input type="time" v-model="draft.eveningWrapTime" required :disabled="!draft.eveningWrapEnabled" aria-label="晚间汇总时间"></label>
            <label><input type="checkbox" v-model="draft.autoReflectionEnabled">作业后自动复查</label>
            <label><input type="checkbox" v-model="draft.eventTriggerEnabled">响应异常事件</label>
            <label v-if="draft.eventTriggerEnabled">同一事件冷却时间（小时）
              <input type="number" min="1" max="24" required v-model.number="draft.eventCooldownHours"></label>
            <label><input type="checkbox" v-model="draft.quietHoursEnabled">免打扰时段</label>
            <div v-if="draft.quietHoursEnabled" class="quiet">
              <input type="time" required aria-label="免打扰开始" v-model="draft.quietHoursStart"> 至
              <input type="time" required aria-label="免打扰结束" v-model="draft.quietHoursEnd">
            </div>
            <h4>自动浇水上限</h4>
            <label>单次水量（立方米/亩）<input type="number" min="0.05" max="1" step="0.01" required v-model.number="draft.maxAutoWaterM3PerMu"></label>
            <label>每日预算（元）<input type="number" min="50" max="50000" step="0.01" required v-model.number="draft.maxDailyAutoBudgetYuan"></label>
            <h4>演练</h4>
            <button type="button" :disabled="!isDemo || changed" @click="simulate">模拟完整一天</button>
            <p v-if="!isDemo">请先切换到演练场景。</p>
            <p v-else-if="changed">请先保存托管设置。</p>
          </fieldset>
        </form>
        <template #footer>
          <p v-if="feedbackError" role="alert">{{ feedback }}</p>
          <div class="settings-footer">
            <button @click="cancelSettings">取消</button>
            <button v-if="writable" type="submit" form="autonomy-form" class="primary" :disabled="locked || !changed">保存设置</button>
          </div>
        </template>
      </el-drawer>
    </template>
  </div>
</template>
<style scoped>
.autonomy { grid-area:timeline; min-height:0; min-width:0; overflow:auto; padding:16px; font-size:14px; line-height:1.65; color:#203f30 }
.autonomy .bp-decision-hero,.decisions { display:block; border-radius:20px; padding:20px; border:1px solid #dce9df; background:white; margin-bottom:14px; overflow-wrap:anywhere }
.autonomy .bp-decision-hero { background:linear-gradient(120deg,#e2f4df,#eef9ef); color:#163e29; border-color:#cde8d3 }
header,h3,button,.quiet,.settings-footer { display:flex; align-items:center; gap:8px }
header { justify-content:space-between; flex-wrap:wrap }
h3 { margin:0; font-size:17px; line-height:1.4 }
svg { width:18px; height:18px; flex:none }
button { min-height:38px; font:inherit; border:1px solid #c6dacd; background:white; color:#15593e; padding:7px 13px; border-radius:11px; cursor:pointer; justify-content:center }
button:enabled:hover { filter:brightness(.96) }
button:disabled { opacity:.55; cursor:default }
button.primary { background:#165d40; border-color:#165d40; color:white; font-weight:600 }
button.settings { background:transparent; padding:4px 8px; gap:4px; font-size:13px }
.parcel { margin:16px 0 2px; font-weight:650 }
.brief { font-size:17px; line-height:1.8; margin:12px 0 13px }
.totals { margin:0 0 16px; font-size:14px }
.totals b { font-size:17px }
.calm,.receipt { background:#edf8ef; color:#216143; padding:12px; border-radius:12px }
.receipt a { color:inherit; margin-left:8px; text-decoration:underline }
.error,.autonomy-error,[role=alert] { color:#973828 }
.log { border-top:1px solid #829e8e42; margin-top:16px; padding-top:12px }
summary { cursor:pointer; padding:4px 0 }
.mode-badge { min-height:30px; border-radius:20px; padding:3px 11px; margin:8px 0; background:#f2fff4; color:#185d40; font-weight:600 }
.log article { margin-top:10px; padding:14px; border-radius:14px; border:1px solid #829e8e42; background:#82b18d0e }
.log time { font-size:13px; opacity:.78 }
.log a { display:inline-block; margin-top:9px; border-radius:18px; padding:4px 12px; background:#e2f5e8; color:#125736; text-decoration:none; font-weight:650 }
.log a:hover { color:white; background:#165d40 }
article p { margin:4px 0 0 }
.settings-form { color:#244133; font-size:14px }
fieldset { border:0; min-width:0; padding:0; margin:0 }
legend,h4 { font-size:16px; font-weight:650; margin:0 0 10px }
h4 { padding-top:16px; border-top:1px solid #dce8df; margin-top:20px }
.settings-form label { display:flex; align-items:center; gap:9px; margin-bottom:10px; min-height:34px }
.settings-form .mode { border:1px solid #d5e2da; padding:14px; border-radius:14px; cursor:pointer; line-height:1.6 }
.mode.selected { background:#eaf7eb; border-color:#40865e }
.mode strong { display:block; font-size:16px; margin-bottom:3px }
input { accent-color:#17633e; font:inherit }
input:is([type=checkbox],[type=radio]) { height:18px; width:18px; flex:none }
input:is([type=time],[type=number]) { border:1px solid #cbdbd0; border-radius:10px; padding:7px; max-width:42%; box-sizing:border-box; color:inherit; background:white }
label input:is([type=time],[type=number]) { margin-left:auto }
.settings-footer { justify-content:flex-end }
.is-dark .autonomy,.is-dark .autonomy .bp-decision-hero,.is-dark .decisions { color:#e1f2e6; border-color:#345643; background:#163427 }
.is-dark .autonomy .bp-decision-hero,.is-dark .calm { background:#204932; color:#daf6e4 }
.is-dark button.settings { color:inherit }
:global(#copilot-drawer .field-settings) { background:#fff; color-scheme:light; --el-text-color-primary:#193f2d; --el-text-color-regular:#264c39 }
:global(#copilot-drawer .field-settings .el-drawer__header) { margin:0; padding:20px; color:#1b4731; border-bottom:1px solid #dce8df }
@media(max-width:480px) {
  .autonomy { padding:10px }
  .autonomy .bp-decision-hero,.decisions { padding:15px }
  button { min-height:42px; font-size:13px; padding:7px 10px }
  h3 { font-size:16px }
}
</style>
