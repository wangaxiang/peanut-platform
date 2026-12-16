<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { ElOption, ElSelect } from 'element-plus'
import { ArrowDown, ArrowUp, Refresh, Setting, Sunny } from '@element-plus/icons-vue'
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
const emit = defineEmits(['select', 'count', 'refresh', 'follow-up'])
const auth = useAuthStore(), scenarios = useScenarioStore(), spatial = useAgentSpatial()

const modeOptions = [
  { key: 'ADVISORY', label: '只提醒', tag: 'L1' },
  { key: 'SEMI_AUTO', label: '自动起草', tag: '推荐' },
  { key: 'GUARDED_AUTO', label: '小额自动', tag: 'L3' },
]
const modeNames = { ADVISORY: '只提醒', SEMI_AUTO: '自动起草', GUARDED_AUTO: '小额自动' }
const guardrailPresets = [
  { label: '保守', water: 0.15, budget: 300 },
  { label: '标准', water: 0.25, budget: 500 },
  { label: '宽松', water: 0.40, budget: 1000 },
]
const cooldownOptions = [1, 2, 4, 6, 12]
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
const statuses = {
  ACTION_STAGED: '已起草工单',
  AUTO_EXECUTED: '已自动执行',
  VETOED: '红线拦截',
  NO_ACTION: '农情平稳',
  COMPLETED: '已完成',
}
const actionTitles = {
  IRRIGATION_TASK: '水肥任务',
  PRESCRIPTION_DRAFT: '变量处方',
  FARM_EVENT_BATCH: '农事入账',
  VETOED_BLOCKED: '安全红线',
  WATCHDOG_CREATE: '主动哨兵',
  MEMORY_SAVE: '地块记忆',
}
const windowBadges = {
  POTENTIAL: { text: '适飞适药', cls: 'is-good' },
  DEFER: { text: '建议避开', cls: 'is-warn' },
  UNKNOWN: { text: '明早复核', cls: 'is-muted' },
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
const expandedIds = ref([])
let version = 0, request = 0

function normalizePolicy(policy) {
  return { ...defaultSchedule, ...(policy || {}) }
}

const pending = computed(() => model.value?.pendingActions ?? [])
const safe = computed(() => pending.value.filter(action => {
  const payload = action.proposedPayload
  return action.status === 'PENDING' && action.safetyLevel === 'L2' && payload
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
const tomorrowWindow = computed(() => {
  const w = model.value?.tomorrowWindow
  return w && typeof w === 'object' && w.date ? w : null
})
const windowBadge = computed(() => windowBadges[tomorrowWindow.value?.status] ?? windowBadges.UNKNOWN)
const count = computed(() => pending.value.length)
const modeExplain = computed(() => {
  const policy = draft.value ?? model.value?.policy
  if (!policy) return ''
  if (policy.mode === 'ADVISORY') {
    return '只做巡田提醒：发现缺墒或病害时仅发文字提示，不会起草工单，也不会操作任何设备。'
  }
  if (policy.mode === 'GUARDED_AUTO') {
    return `仅清水滴灌在限额内自动执行（单次 ≤ ${policy.maxAutoWaterM3PerMu} m³/亩、日限 ${policy.maxDailyAutoBudgetYuan} 元）；遇降雨、红线或超额一律转交你审批。`
  }
  return '日常推荐：发现异常时自动填好待批工单放到下方，需你点击「批准」才会生效，绝不私自动设备。'
})
const scheduleSummary = computed(() => {
  const p = normalizePolicy(model.value?.policy)
  const parts = []
  if (p.morningPatrolEnabled) parts.push(`${p.morningPatrolTime} 晨巡`)
  if (p.eventTriggerEnabled) parts.push(p.eventCooldownHours === 2 ? '异常响应' : `异常冷却${p.eventCooldownHours}h`)
  if (p.eveningWrapEnabled) parts.push(`${p.eveningWrapTime} 预告`)
  if (p.quietHoursEnabled) parts.push(`免打扰 ${p.quietHoursStart}–${p.quietHoursEnd}`)
  return parts.length ? parts.join(' · ') : '已暂停定时值守，可随时手动立即巡检'
})

watch(count, value => emit('count', value), { immediate: true })
watch(pending, list => {
  const valid = new Set(list.map(a => a.id))
  const kept = expandedIds.value.filter(id => valid.has(id))
  if (list.length >= 2 && kept.length === 0) expandedIds.value = [list[0].id]
  else expandedIds.value = kept
})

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
  expandedIds.value = []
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
    if (kind === 'mode' && model.value?.policy) draft.value = normalizePolicy(model.value.policy)
    if (kind === 'batch' || kind === 'simulation' || kind === 'patrol') await refresh()
  } finally {
    if (current === version) busy.value = ''
  }
}

function choose(mode) {
  if (!writable.value || busy.value || !draft.value) return
  if (mode === model.value?.policy?.mode) {
    draft.value.mode = mode
    return
  }
  draft.value.mode = mode
  save({ mode }, 'mode')
}

function applyGuardrailPreset(preset) {
  if (!draft.value) return
  draft.value.maxAutoWaterM3PerMu = preset.water
  draft.value.maxDailyAutoBudgetYuan = preset.budget
}

function restoreDefaults() {
  if (!draft.value) return
  draft.value = { ...defaultSchedule, mode: draft.value.mode }
}

function save(body, kind = 'policy') {
  return mutate(kind, id => updateAutonomyPolicy(id, body), policy => {
    const normalized = normalizePolicy(policy)
    model.value = { ...model.value, policy: normalized }
    draft.value = { ...normalized }
    feedback.value = kind === 'mode'
      ? `已切换为「${modeNames[normalized.mode]}」模式`
      : '作息与护栏设置已保存并立即生效'
    if (kind === 'policy') settingsOpen.value = false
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
  if (result.pendingActions.length) {
    expandedIds.value = [result.pendingActions[0].id]
  }
  model.value = {
    ...model.value,
    pendingActions: nextPending,
    recentRuns: [...result.runs, ...runs.value.filter(run => !fresh.has(run.id))].slice(0, 20),
    tomorrowWindow: result.runs.find(run => run.runType === 'EVENING_WRAP')?.metrics?.tomorrowWindow ?? tomorrowWindow.value,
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
    emit('refresh')
  })
}

function simulate() {
  return mutate('simulation', fieldId => simulateAutonomyDay({ fieldId }), result => {
    mergeDayResult(result)
    feedback.value = result.pendingActions.length
      ? `已完成 ${result.runs.length} 段托管演练，起草 ${result.pendingActions.length} 条待审批工单`
      : `已完成 ${result.runs.length} 段托管演练，未产生需人工审批的新工单`
    emit('refresh')
  })
}

function resolve(actions) {
  const decisions = new Map(actions.map(action => [action.id, action]))
  model.value = { ...model.value, pendingActions: pending.value.filter(action => !decisions.has(action.id)) }
  recentDecisions.value = [...actions, ...recentDecisions.value.filter(action => !decisions.has(action.id))]
}

function batchApprove() {
  if (safe.value.length < 2) return
  const ids = safe.value.map(action => action.id)
  batchNotes.value = []
  return mutate('batch', () => batchApproveAgentActions(ids), result => {
    resolve(result.approved.map(item => item.receipt))
    batchNotes.value = [...result.skipped, ...result.failed]
    feedback.value = batchNotes.value.length
      ? `已批量通过 ${result.approved.length} 条，另有 ${batchNotes.value.length} 条需逐条确认`
      : `已批量通过 ${result.approved.length} 条安全工单`
    if (result.approved.length) emit('refresh')
  })
}

function markBusy(id, active) {
  actionInFlight.value = active ? [...actionInFlight.value, id] : actionInFlight.value.filter(value => value !== id)
}

function updated(action) {
  if (action.fieldId !== props.field?.id) return
  resolve([action])
  emit('refresh', action)
}

function isExpanded(id) {
  if (pending.value.length <= 1) return true
  return expandedIds.value.includes(id)
}

function toggleExpand(id) {
  if (expandedIds.value.includes(id)) {
    expandedIds.value = expandedIds.value.filter(item => item !== id)
  } else {
    expandedIds.value = [...expandedIds.value, id]
  }
}

function briefSummary(action) {
  const p = action.proposedPayload || {}
  if (action.actionType === 'IRRIGATION_TASK') {
    const quota = Number.isFinite(p.waterM3PerMu) ? `${Number(p.waterM3PerMu).toFixed(2)} m³/亩` : ''
    const dur = p.durationMin ? `${p.durationMin} 分钟` : ''
    const total = Number.isFinite(p.totalWaterM3) ? `共 ${Number(p.totalWaterM3).toFixed(2)} m³` : ''
    return [quota, dur, total].filter(Boolean).join(' · ') || '待核对水肥参数'
  }
  if (action.actionType === 'PRESCRIPTION_DRAFT') {
    return p.title || (p.mapType === 'spray' ? '变量植保处方草稿' : '变量施肥处方草稿')
  }
  if (action.actionType === 'FARM_EVENT_BATCH') {
    const n = Array.isArray(p.events) ? p.events.length : 0
    return n ? `待入账 ${n} 条农事记录` : '待确认农事记录'
  }
  if (action.actionType === 'WATCHDOG_CREATE') return p.name || '新建主动监测哨兵'
  if (action.actionType === 'MEMORY_SAVE') return p.title || '保存地块长期记忆'
  if (action.actionType === 'VETOED_BLOCKED') return action.vetoReason || '已触发农学安全红线'
  return '待查看明细'
}

function runTitle(run) {
  if (run.runType === 'MORNING_PATROL' && run.metrics?.manual) return '即时巡检'
  return phases[run.runType] || run.headline || run.runType
}

function runStatusLabel(run) {
  if (run.status === 'NO_ACTION' && run.runType !== 'MORNING_PATROL') return '无新增'
  return statuses[run.status] || run.status
}

function runTime(run) {
  const value = new Date(run.createdAt)
  if (!run.createdAt || !Number.isFinite(+value)) return ''
  if (dateKeyFmt.format(value) !== dateKeyFmt.format(new Date())) return dayFmt.format(value) + ' ' + timeFmt.format(value)
  return timeFmt.format(value)
}

function shouldOpenRun(run, index) {
  return highlightRuns.value.includes(run.id) || index === 0 ? true : undefined
}

async function openAction(id) {
  if (!expandedIds.value.includes(id)) expandedIds.value = [...expandedIds.value, id]
  await nextTick()
  const target = document.getElementById('autonomy-action-' + id)
  target?.focus()
  target?.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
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
      <section class="autonomy-control" aria-label="托管模式与即时巡检">
        <header class="autonomy-head">
          <div class="autonomy-title">
            <h3>{{ field.name }}</h3>
            <span v-if="isDemo" class="autonomy-scene-badge is-demo">演练 · {{ scenarios.scenario.name }}</span>
            <span v-else-if="writable" class="autonomy-scene-badge is-live"><i aria-hidden="true" />自动值守中</span>
            <span v-else class="autonomy-scene-badge is-muted">只读模式</span>
          </div>
          <button
            v-if="writable && !isDemo"
            type="button"
            class="autonomy-cta"
            :disabled="!!busy || !!actionInFlight.length"
            @click="patrolNow"
          >
            <Refresh :class="{ spin: busy === 'patrol' }" aria-hidden="true" />
            <span>{{ busy === 'patrol' ? '巡检中…' : '立即巡检' }}</span>
          </button>
          <button
            v-else-if="writable"
            type="button"
            class="autonomy-cta is-demo"
            :disabled="!!busy || !!actionInFlight.length"
            @click="simulate"
          >
            <Refresh :class="{ spin: busy === 'simulation' }" aria-hidden="true" />
            <span>{{ busy === 'simulation' ? '演练中…' : '演练一天托管' }}</span>
          </button>
        </header>

        <fieldset class="autonomy-modes" :disabled="!writable || !!busy || !!actionInFlight.length">
          <legend class="autonomy-sr">托管模式</legend>
          <label
            v-for="item in modeOptions"
            :key="item.key"
            :class="{ selected: draft.mode === item.key }"
          >
            <input
              type="radio"
              name="autonomy-mode"
              :value="item.key"
              :checked="draft.mode === item.key"
              @change="choose(item.key)"
            >
            <strong>{{ item.label }}</strong>
            <small>{{ item.tag }}</small>
          </label>
        </fieldset>

        <p class="autonomy-explain">{{ modeExplain }}</p>

        <div class="autonomy-meta-row">
          <small v-if="isDemo">当前为沙盘演练，结果与真实农田完全隔离</small>
          <small v-else>{{ scheduleSummary }}</small>
          <button
            type="button"
            class="autonomy-link-btn"
            :aria-expanded="settingsOpen"
            @click="settingsOpen = !settingsOpen"
          >
            <Setting aria-hidden="true" />
            <span>{{ draft.mode === 'GUARDED_AUTO' ? '护栏与作息' : '自定义作息' }}</span>
            <ArrowUp v-if="settingsOpen" aria-hidden="true" />
            <ArrowDown v-else aria-hidden="true" />
          </button>
        </div>

        <Transition name="autonomy-reveal">
          <form v-if="settingsOpen" class="autonomy-settings" @submit.prevent="save({ ...draft })">
            <fieldset :disabled="!writable || !!busy || !!actionInFlight.length">
              <legend class="autonomy-sr">作息与安全护栏设置</legend>

              <div v-if="draft.mode === 'GUARDED_AUTO'" class="autonomy-settings-block">
                <div class="autonomy-block-head">
                  <strong>安全护栏</strong>
                  <div v-if="writable" class="autonomy-presets">
                    <button
                      v-for="preset in guardrailPresets"
                      :key="preset.label"
                      type="button"
                      class="autonomy-preset-btn"
                      :class="{ active: draft.maxAutoWaterM3PerMu === preset.water && draft.maxDailyAutoBudgetYuan === preset.budget }"
                      @click="applyGuardrailPreset(preset)"
                    >
                      {{ preset.label }}
                    </button>
                  </div>
                </div>
                <div class="autonomy-limits">
                  <label>
                    <span>单次补水上限 (m³/亩)</span>
                    <input
                      v-model.number="draft.maxAutoWaterM3PerMu"
                      type="number"
                      min="0.05"
                      max="1"
                      step="0.01"
                      inputmode="decimal"
                      required
                    >
                  </label>
                  <label>
                    <span>日自动预算上限 (元)</span>
                    <input
                      v-model.number="draft.maxDailyAutoBudgetYuan"
                      type="number"
                      min="50"
                      max="50000"
                      step="0.01"
                      inputmode="decimal"
                      required
                    >
                  </label>
                </div>
                <p class="autonomy-guard-note">
                  仅清水滴灌允许自动执行；任何农学红线、强降雨或超限均强制熔断转为人工审批。
                </p>
              </div>

              <div class="autonomy-settings-block">
                <div class="autonomy-block-head">
                  <strong>值守作息与节奏</strong>
                  <small>按北京时间生效</small>
                </div>
                <div class="autonomy-schedule-list">
                  <div class="autonomy-schedule-row">
                    <label class="autonomy-check">
                      <input v-model="draft.morningPatrolEnabled" type="checkbox">
                      <span>晨间巡检</span>
                    </label>
                    <input
                      v-model="draft.morningPatrolTime"
                      type="time"
                      class="autonomy-time-input"
                      aria-label="晨间巡检时间"
                      :disabled="!draft.morningPatrolEnabled"
                      required
                    >
                  </div>

                  <div class="autonomy-schedule-row">
                    <label class="autonomy-check">
                      <input v-model="draft.eveningWrapEnabled" type="checkbox">
                      <span>晚间明日预告</span>
                    </label>
                    <input
                      v-model="draft.eveningWrapTime"
                      type="time"
                      class="autonomy-time-input"
                      aria-label="晚间明日预告时间"
                      :disabled="!draft.eveningWrapEnabled"
                      required
                    >
                  </div>

                  <div class="autonomy-schedule-row">
                    <label class="autonomy-check">
                      <input v-model="draft.eventTriggerEnabled" type="checkbox">
                      <span>异常事件介入</span>
                    </label>
                    <select
                      v-model.number="draft.eventCooldownHours"
                      class="autonomy-select-input"
                      aria-label="异常事件冷却时间"
                      :disabled="!draft.eventTriggerEnabled"
                    >
                      <option v-for="hours in cooldownOptions" :key="hours" :value="hours">
                        冷却 {{ hours }} 小时
                      </option>
                    </select>
                  </div>

                  <div class="autonomy-schedule-row">
                    <label class="autonomy-check">
                      <input v-model="draft.autoReflectionEnabled" type="checkbox">
                      <span>作业后自动复盘</span>
                    </label>
                    <small class="autonomy-row-hint">每 6 小时核对回执</small>
                  </div>

                  <div class="autonomy-schedule-row is-quiet">
                    <label class="autonomy-check">
                      <input v-model="draft.quietHoursEnabled" type="checkbox">
                      <span>夜间免打扰</span>
                    </label>
                    <div class="autonomy-time-range">
                      <input
                        v-model="draft.quietHoursStart"
                        type="time"
                        class="autonomy-time-input"
                        aria-label="免打扰开始时间"
                        :disabled="!draft.quietHoursEnabled"
                        required
                      >
                      <span>至</span>
                      <input
                        v-model="draft.quietHoursEnd"
                        type="time"
                        class="autonomy-time-input"
                        aria-label="免打扰结束时间"
                        :disabled="!draft.quietHoursEnabled"
                        required
                      >
                    </div>
                  </div>
                </div>
                <small v-if="draft.quietHoursEnabled" class="autonomy-quiet-hint">
                  免打扰时段内暂停自动巡检与事件唤醒，传感器异常告警仍在监测页保留。
                </small>
              </div>

              <div v-if="writable" class="autonomy-settings-actions">
                <button type="button" class="autonomy-link-btn autonomy-reset-btn" @click="restoreDefaults">
                  恢复默认
                </button>
                <div class="autonomy-settings-right">
                  <button type="button" class="autonomy-ghost" @click="cancelSettings">取消</button>
                  <button type="submit" class="autonomy-primary" :disabled="!changed">保存设置</button>
                </div>
              </div>
            </fieldset>
          </form>
        </Transition>

        <p
          v-if="feedback"
          class="autonomy-feedback"
          :class="{ 'is-error': feedbackError }"
          :role="feedbackError ? 'alert' : 'status'"
        >
          {{ feedback }}
        </p>
      </section>

      <div v-if="tomorrowWindow" class="autonomy-window" :class="windowBadge.cls">
        <Sunny aria-hidden="true" />
        <div class="autonomy-window-body">
          <div class="autonomy-window-head">
            <strong>明日作业窗 · {{ tomorrowWindow.date }}</strong>
            <span class="autonomy-pill" :class="windowBadge.cls">{{ windowBadge.text }}</span>
          </div>
          <p>{{ tomorrowWindow.advice }}</p>
        </div>
      </div>

      <section class="autonomy-queue" aria-label="待我拍板">
        <header>
          <h3>
            待我拍板
            <span class="autonomy-count-pill" :class="{ 'is-zero': !count }">{{ count }}</span>
          </h3>
          <button
            v-if="writable && safe.length >= 2"
            type="button"
            class="autonomy-batch-btn"
            :disabled="!!busy || !!actionInFlight.length"
            @click="batchApprove"
          >
            {{ busy === 'batch' ? '正在审批…' : `一键批准安全项 (${safe.length})` }}
          </button>
        </header>

        <ul v-if="batchNotes.length" class="autonomy-batch-notes">
          <li v-for="item in batchNotes" :key="item.id">#{{ item.id }} {{ item.reason }}</li>
        </ul>

        <p v-if="!count" class="autonomy-empty-card">
          今日暂无需要拍板的工单，农情有变化时 Agent 会主动通知你。
        </p>

        <div v-for="action in pending" :key="action.id" :id="'autonomy-action-' + action.id" class="autonomy-action-wrap" tabindex="-1">
          <template v-if="pending.length >= 2 && !isExpanded(action.id)">
            <button type="button" class="autonomy-compact-card" @click="toggleExpand(action.id)">
              <span class="autonomy-compact-tag" :class="action.safetyLevel">{{ actionTitles[action.actionType] || '待审批工单' }}</span>
              <span class="autonomy-compact-summary">{{ briefSummary(action) }}</span>
              <span class="autonomy-compact-cta">展开审批 <ArrowDown aria-hidden="true" /></span>
            </button>
          </template>
          <template v-else>
            <div v-if="pending.length >= 2" class="autonomy-collapse-bar">
              <small>{{ actionTitles[action.actionType] }} · #{{ action.id }}</small>
              <button type="button" class="autonomy-link-btn" @click="toggleExpand(action.id)">
                <span>收起</span><ArrowUp aria-hidden="true" />
              </button>
            </div>
            <AgentActionCard
              :action="action"
              :target-field="field.name"
              saved
              :locked="!!busy"
              @busy="markBusy(action.id, $event)"
              @updated="updated"
              @follow-up="emit('follow-up', $event)"
            />
          </template>
        </div>

        <template v-if="recentDecisions.length">
          <h4 class="autonomy-subhead">刚刚已处理</h4>
          <div v-for="action in recentDecisions" :key="'done-' + action.id" :id="'autonomy-action-' + action.id" tabindex="-1">
            <AgentActionCard
              :action="action"
              :target-field="field.name"
              saved
              :locked="!!busy"
              @busy="markBusy(action.id, $event)"
              @updated="updated"
              @follow-up="emit('follow-up', $event)"
            />
          </div>
        </template>
      </section>

      <section class="autonomy-log" aria-label="今日值班记录">
        <header>
          <h3>今日值班记录</h3>
        </header>
        <div class="autonomy-counts">
          <div>
            <strong :class="{ 'is-zero': !Number(model.summaryCounts.autoCompleted) }">{{ model.summaryCounts.autoCompleted }}</strong>
            <small>已完成巡检</small>
          </div>
          <div>
            <strong :class="{ 'is-zero': !Number(model.summaryCounts.pendingApproval), 'is-amber': Number(model.summaryCounts.pendingApproval) > 0 }">{{ model.summaryCounts.pendingApproval }}</strong>
            <small>今日待批</small>
          </div>
          <div>
            <strong :class="{ 'is-zero': !Number(model.summaryCounts.vetoed), 'is-red': Number(model.summaryCounts.vetoed) > 0 }">{{ model.summaryCounts.vetoed }}</strong>
            <small>红线拦截</small>
          </div>
        </div>

        <p v-if="!runs.length" class="autonomy-empty-card">
          {{ isDemo ? '点击上方「演练一天托管」，完整体验 Agent 一天 4 段自动值班流程。' : '今天还没有值班记录，点上方「立即巡检」马上让 Agent 检查一次田块。' }}
        </p>

        <ol v-else class="autonomy-runs">
          <li v-for="(run, index) in runs" :key="run.id">
            <details :open="shouldOpenRun(run, index)">
              <summary>
                <time v-if="runTime(run)" :datetime="run.createdAt">{{ runTime(run) }}</time>
                <strong>{{ runTitle(run) }}</strong>
                <span class="autonomy-run-status" :data-status="run.status">{{ runStatusLabel(run) }}</span>
              </summary>
              <p>{{ run.summary }}</p>
              <button
                v-if="run.actionAuditId && [...pending, ...recentDecisions].some(action => action.id === run.actionAuditId)"
                type="button"
                class="autonomy-jump-btn"
                @click="openAction(run.actionAuditId)"
              >
                查看关联工单 →
              </button>
            </details>
          </li>
        </ol>
      </section>
    </template>
  </div>
</template>

<style scoped>
.autonomy {
  --paper: #f6f9f6;
  --card: #ffffff;
  --line: #dce8e0;
  --ink: #223f32;
  --green: #155e42;
  --muted: #587265;
  --soft: #eaf4ed;
  --amber: #b86b11;
  --amber-bg: #fff7e9;
  --red: #b43a35;
  --red-bg: #fdf3f2;
  grid-area: timeline;
  min-width: 0;
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
  background: var(--paper);
  color: var(--ink);
  font: 14px/1.55 system-ui, -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif;
  font-variant-numeric: tabular-nums;
  padding: 14px 16px 24px;
  display: grid;
  align-content: start;
  gap: 16px;
}
.is-dark .autonomy {
  color-scheme: dark;
  --paper: #10271d;
  --card: #163327;
  --line: #315342;
  --ink: #e7f7ec;
  --green: #9be5b4;
  --muted: #a3c6b2;
  --soft: #1f4434;
  --amber: #ffc780;
  --amber-bg: #3f311c;
  --red: #ffb5ae;
  --red-bg: #462425;
}
.autonomy h3, .autonomy h4, .autonomy p { margin: 0 }
.autonomy h3 { color: var(--green); font-size: 0.98rem; font-weight: 650; display: flex; align-items: center; gap: 6px }
.autonomy small, .autonomy time { color: var(--muted) }
.autonomy header { display: flex; align-items: center; justify-content: space-between; gap: 8px 10px; flex-wrap: wrap }
.autonomy fieldset { border: 0; padding: 0; margin: 0; min-width: 0 }

.autonomy-error {
  color: var(--red);
  background: var(--red-bg);
  border: 1px solid color-mix(in srgb, var(--red) 25%, transparent);
  padding: 10px 12px;
  border-radius: 12px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.autonomy-loading { color: var(--muted); padding: 8px 2px }

.autonomy-control {
  padding: 14px;
  border-radius: 16px;
  background: var(--card);
  border: 1px solid var(--line);
  display: grid;
  gap: 11px;
}
.autonomy-title { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; min-width: 0 }
.autonomy-scene-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 0.74rem;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 999px;
  line-height: 1.4;
}
.autonomy-scene-badge.is-live { background: var(--soft); color: var(--green) }
.autonomy-scene-badge.is-live i { width: 6px; height: 6px; border-radius: 50%; background: #22925c }
.autonomy-scene-badge.is-demo { background: var(--amber-bg); color: var(--amber) }
.autonomy-scene-badge.is-muted { background: var(--paper); color: var(--muted) }

.autonomy button {
  font: inherit;
  font-weight: 600;
  color: var(--green);
  background: var(--soft);
  border: 1px solid var(--line);
  border-radius: 10px;
  min-height: 36px;
  padding: 6px 12px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
}
.autonomy button svg { width: 15px; height: 15px; flex: none }
.autonomy button:disabled { opacity: 0.56; cursor: default }
.autonomy button:enabled:active { transform: scale(0.97) }
.autonomy .autonomy-cta {
  background: #155e42;
  color: #ffffff;
  border-color: #155e42;
  padding: 6px 13px;
  font-size: 0.85rem;
}
.autonomy .autonomy-cta.is-demo {
  background: var(--amber);
  border-color: var(--amber);
  color: #ffffff;
}
.autonomy .autonomy-primary { background: #155e42; color: #ffffff; border-color: #155e42 }
.autonomy .autonomy-ghost { background: transparent; color: var(--muted) }
.autonomy .autonomy-link-btn {
  background: transparent;
  border-color: transparent;
  color: var(--green);
  min-height: 30px;
  padding: 2px 6px;
  font-size: 0.8rem;
  font-weight: 600;
}
.autonomy .autonomy-link-btn:hover { background: var(--soft) }

.autonomy fieldset.autonomy-modes {
  padding: 3px;
  border-radius: 13px;
  background: var(--paper);
  border: 1px solid var(--line);
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 3px;
}
.autonomy-modes label {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 46px;
  text-align: center;
  border-radius: 10px;
  padding: 4px 4px;
  cursor: pointer;
  gap: 1px;
}
.autonomy-modes label strong { font-size: 0.86rem; font-weight: 650; line-height: 1.25 }
.autonomy-modes label small { font-size: 0.7rem; line-height: 1.2; opacity: 0.85 }
.autonomy-modes label.selected {
  color: #ffffff;
  background: #155e42;
  box-shadow: 0 2px 6px rgba(21, 94, 66, 0.22);
}
.autonomy-modes label.selected small { color: #d6f3e2; opacity: 1 }
.autonomy-modes:disabled label { cursor: default }
.autonomy-modes input, .autonomy-sr {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip-path: inset(50%);
  margin: 0;
}
.autonomy-modes label:focus-within { outline: 2px solid var(--green); outline-offset: 2px }

.autonomy-explain {
  font-size: 0.84rem;
  line-height: 1.55;
  color: var(--ink);
  background: var(--soft);
  padding: 9px 11px;
  border-radius: 10px;
}

.autonomy-meta-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px 10px;
  flex-wrap: wrap;
}
.autonomy-meta-row > small { font-size: 0.78rem }

.autonomy-settings {
  padding-top: 12px;
  border-top: 1px dashed var(--line);
}
.autonomy-settings fieldset {
  display: grid;
  gap: 12px;
}
.autonomy-settings-block {
  display: grid;
  gap: 8px;
}
.autonomy-block-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.autonomy-block-head strong {
  font-size: 0.83rem;
  color: var(--green);
  font-weight: 650;
}
.autonomy-block-head small { font-size: 0.74rem }
.autonomy-presets {
  display: inline-flex;
  gap: 4px;
}
.autonomy .autonomy-preset-btn {
  min-height: 26px;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 0.74rem;
  background: var(--paper);
  color: var(--muted);
  border-color: var(--line);
}
.autonomy .autonomy-preset-btn.active {
  background: #155e42;
  border-color: #155e42;
  color: #ffffff;
}

.autonomy-limits {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px 10px;
}
.autonomy-limits label { display: grid; gap: 4px; font-size: 0.79rem; color: var(--muted) }
.autonomy-limits input {
  width: 100%;
  min-height: 36px;
  box-sizing: border-box;
  border: 1px solid var(--line);
  background: var(--paper);
  color: var(--ink);
  border-radius: 9px;
  padding: 5px 9px;
  font: inherit;
  font-size: 14px;
}
.autonomy-guard-note {
  padding: 7px 10px;
  border-radius: 9px;
  background: var(--amber-bg);
  font-size: 0.77rem;
  line-height: 1.5;
  color: var(--amber);
}

.autonomy-schedule-list {
  display: grid;
  gap: 6px;
}
.autonomy-schedule-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 7px 10px;
  border-radius: 10px;
  background: var(--paper);
  border: 1px solid var(--line);
}
.autonomy-check {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 0.84rem;
  font-weight: 550;
  color: var(--ink);
  cursor: pointer;
}
.autonomy-check input {
  width: 15px;
  height: 15px;
  margin: 0;
  accent-color: #155e42;
  cursor: pointer;
}
.autonomy-time-input, .autonomy-select-input {
  min-height: 32px;
  padding: 3px 8px;
  border-radius: 8px;
  border: 1px solid var(--line);
  background: var(--card);
  color: var(--ink);
  font: inherit;
  font-size: 0.83rem;
  font-variant-numeric: tabular-nums;
}
.autonomy-time-input:disabled, .autonomy-select-input:disabled {
  opacity: 0.45;
  cursor: default;
}
.autonomy-time-input:focus-visible, .autonomy-select-input:focus-visible, .autonomy-limits input:focus-visible {
  outline: 2px solid var(--green);
  outline-offset: 1px;
}
.autonomy-row-hint { font-size: 0.77rem }
.autonomy-time-range {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.autonomy-time-range span { font-size: 0.78rem; color: var(--muted) }
.autonomy-quiet-hint { font-size: 0.76rem; line-height: 1.45; color: var(--muted) }

.autonomy-settings-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 2px;
}
.autonomy-settings-right {
  display: inline-flex;
  gap: 8px;
}
.autonomy .autonomy-reset-btn { color: var(--muted); font-weight: 500 }

.autonomy-feedback {
  font-size: 0.82rem;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--soft);
  color: var(--green);
  border: 1px solid color-mix(in srgb, var(--green) 18%, transparent);
}
.autonomy-feedback.is-error {
  background: var(--red-bg);
  color: var(--red);
  border-color: color-mix(in srgb, var(--red) 25%, transparent);
}

.autonomy-window {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  background: var(--card);
  border: 1px solid var(--line);
  padding: 11px 13px;
  border-radius: 14px;
}
.autonomy-window.is-good { background: var(--soft); border-color: color-mix(in srgb, var(--green) 22%, transparent) }
.autonomy-window.is-warn { background: var(--amber-bg); border-color: color-mix(in srgb, var(--amber) 24%, transparent) }
.autonomy-window > svg { width: 18px; height: 18px; flex: none; margin-top: 2px; color: var(--green) }
.autonomy-window.is-warn > svg { color: var(--amber) }
.autonomy-window-body { min-width: 0; flex: 1; display: grid; gap: 3px }
.autonomy-window-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap }
.autonomy-window-head strong { font-size: 0.86rem; color: var(--ink) }
.autonomy-window p { font-size: 0.82rem; color: var(--muted) }

.autonomy-pill {
  font-size: 0.72rem;
  font-weight: 650;
  padding: 2px 8px;
  border-radius: 999px;
}
.autonomy-pill.is-good { background: #155e42; color: #ffffff }
.autonomy-pill.is-warn { background: var(--amber); color: #ffffff }
.autonomy-pill.is-muted { background: var(--paper); color: var(--muted); border: 1px solid var(--line) }

.autonomy-queue, .autonomy-log { display: grid; gap: 9px }
.autonomy-count-pill {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 20px;
  height: 20px;
  padding: 0 6px;
  border-radius: 999px;
  font-size: 0.75rem;
  font-weight: 700;
  background: var(--amber-bg);
  color: var(--amber);
}
.autonomy-count-pill.is-zero { background: var(--paper); color: var(--muted); border: 1px solid var(--line); font-weight: 600 }
.autonomy-batch-btn { font-size: 0.82rem; min-height: 34px; padding: 4px 10px }
.autonomy-batch-notes { list-style: none; margin: 0; padding: 8px 10px; border-radius: 10px; background: var(--amber-bg); color: var(--amber); font-size: 0.81rem }
.autonomy-empty-card {
  padding: 12px 13px;
  border-radius: 12px;
  background: var(--card);
  border: 1px dashed var(--line);
  color: var(--muted);
  font-size: 0.84rem;
}

.autonomy-action-wrap :deep(.action) { margin: 0 }
.autonomy-compact-card {
  width: 100%;
  justify-content: flex-start;
  text-align: left;
  background: var(--card);
  border: 1px solid var(--line);
  border-radius: 12px;
  padding: 10px 12px;
  min-height: 46px;
  color: var(--ink);
  font-weight: 500;
}
.autonomy-compact-card:hover { border-color: var(--green); background: var(--soft) }
.autonomy-compact-tag {
  flex: none;
  font-size: 0.74rem;
  font-weight: 650;
  padding: 2px 7px;
  border-radius: 8px;
  background: var(--soft);
  color: var(--green);
}
.autonomy-compact-tag.L3 { background: var(--amber-bg); color: var(--amber) }
.autonomy-compact-summary {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.84rem;
}
.autonomy-compact-cta {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 0.78rem;
  font-weight: 650;
  color: var(--green);
}
.autonomy-collapse-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 2px 4px;
}
.autonomy-subhead { font-size: 0.84rem; color: var(--muted); font-weight: 600; margin-top: 4px }

.autonomy-counts {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}
.autonomy-counts div {
  padding: 9px 10px;
  background: var(--card);
  border: 1px solid var(--line);
  border-radius: 12px;
}
.autonomy-counts strong, .autonomy-counts small { display: block }
.autonomy-counts strong { font-size: 1.15rem; color: var(--green); line-height: 1.3 }
.autonomy-counts strong.is-amber { color: var(--amber) }
.autonomy-counts strong.is-red { color: var(--red) }
.autonomy-counts strong.is-zero { color: var(--muted); opacity: 0.62 }
.autonomy-counts small { font-size: 0.76rem; margin-top: 2px }

.autonomy-runs { list-style: none; margin: 0; padding: 0; display: grid; gap: 4px }
.autonomy-runs li {
  border-inline-start: 2px solid var(--line);
  margin-left: 6px;
  padding-left: 11px;
}
.autonomy-runs details {
  background: var(--card);
  border: 1px solid var(--line);
  border-radius: 11px;
  padding: 2px 11px;
}
.autonomy-runs summary {
  cursor: pointer;
  min-height: 40px;
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  position: relative;
  list-style: none;
}
.autonomy-runs summary::-webkit-details-marker { display: none }
.autonomy-runs summary::before {
  content: '';
  position: absolute;
  left: -27px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--green);
}
.autonomy-runs summary time { font-size: 0.8rem }
.autonomy-runs summary strong { font-size: 0.86rem; color: var(--ink) }
.autonomy-run-status {
  margin-inline-start: auto;
  background: var(--soft);
  color: var(--green);
  border-radius: 999px;
  padding: 2px 8px;
  font-size: 0.73rem;
  font-weight: 600;
}
.autonomy-run-status[data-status="ACTION_STAGED"] { background: var(--amber-bg); color: var(--amber) }
.autonomy-run-status[data-status="VETOED"] { background: var(--red-bg); color: var(--red) }
.autonomy-runs details p {
  padding: 2px 0 9px;
  font-size: 0.83rem;
  color: var(--muted);
  line-height: 1.55;
}
.autonomy-jump-btn {
  margin-bottom: 9px;
  min-height: 32px;
  padding: 3px 10px;
  font-size: 0.8rem;
}

.autonomy-select { display: grid; gap: 6px }
.autonomy-select :deep(.el-select__wrapper) { min-height: 44px; font-size: 15px }

@keyframes autonomy-spin { to { transform: rotate(360deg) } }
.spin { animation: autonomy-spin 0.9s linear infinite }

@media (prefers-reduced-motion: no-preference) {
  .autonomy button { transition: transform 150ms, background-color 150ms, border-color 150ms }
  .autonomy-reveal-enter-active, .autonomy-reveal-leave-active { transition: opacity 180ms, transform 180ms }
  .autonomy-reveal-enter-from, .autonomy-reveal-leave-to { opacity: 0; transform: translateY(-5px) }
}
@media (max-width: 760px) {
  .autonomy button, .autonomy-limits input, .autonomy-time-input, .autonomy-select-input { min-height: 40px }
  .autonomy-limits input, .autonomy-time-input, .autonomy-select-input { font-size: 15px }
}
@media (max-width: 380px) {
  .autonomy { padding-inline: 10px }
  .autonomy-control { padding: 11px }
  .autonomy-limits { grid-template-columns: 1fr }
}
</style>
