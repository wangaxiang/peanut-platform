<script setup>
import { computed, nextTick, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import {
  ArrowRight, CircleCheck, Connection, EditPen, Lightning, Location,
  Odometer, Refresh, SwitchButton, VideoPlay, Warning,
} from '@element-plus/icons-vue'
import { ElDrawer, ElMessage, ElMessageBox, ElProgress, ElSlider, ElSwitch } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { useScenarioStore } from '../stores/scenario'
import { useStompClient } from '../composables/useStompClient'
import { tableTime } from '../composables/tableTime'
import { errorMessage, number } from '../api/prescriptions'
import {
  calcConcentrationPct, calcWaterM3, cancelIrrigationTask, controlIrrigationDevice,
  convertPrescriptionToIrrigation, createDemoIrrigationDevice, createIrrigationTask,
  deviceStatuses, displayActor, estimateSolubleFertilizers, evaluateGuardrails, eventTypeLabels,
  formatWaterFeel, formatZoneLabel, getIrrigationContext,
  listIrrigationEvents, listIrrigationTasks, modeLabels, phaseLabels, updateIrrigationPolicy,
} from '../api/irrigation'
import IrrigationDeviceDrawer from './IrrigationDeviceDrawer.vue'
import '../styles/irrigation-panel.css'

const props = defineProps({
  fieldId: Number,
  fieldChoices: { type: Array, default: () => [] },
  fromPrescriptionId: Number,
})
const emit = defineEmits(['update:field-id', 'consumed-prescription', 'open-ledger'])

const auth = useAuthStore()
const scenarios = useScenarioStore()
const writable = computed(() => !auth.enabled || ['ADMIN', 'OPERATOR'].includes(auth.user?.role))
const admin = computed(() => !auth.enabled || auth.user?.role === 'ADMIN')

const loading = ref(false)
const error = ref('')
const revision = ref(0)
const context = shallowRef(null)
const tasks = shallowRef([])
const events = shallowRef([])
const selectedDeviceId = ref(undefined)
const manualDuration = ref(15)
const busy = ref('')
const wsState = ref('connecting')

// Drawer & Policy Dialog
const drawerOpen = ref(false)
const taskDrawerOpen = ref(false)
const editingDevice = ref(null)
const policyOpen = ref(false)
const policySaving = ref(false)
const overrideOpen = ref(false)
const remarkOpen = ref(false)
const policyForm = reactive({
  autoIrrigationEnabled: false,
  autoIrrigationRainSkip: true,
  irrigationThresholdPct: 55,
  defaultIrrigationDurationMin: 30,
  defaultIrrigationDeviceId: null,
})

// Task Dispatch Form
const conversionInfo = ref(null)
const conversionNotes = computed(() => conversionInfo.value?.advisory?.split(/(?<=。)/) ?? [])
const customWater = ref(false)
const defaultTaskForm = {
  zoneIds: [],
  mode: 'water_only',
  durationMin: 30,
  waterAmountM3: null,
  triggerType: 'manual',
  scheduledAt: '',
  nKg: 0,
  pKg: 0,
  kKg: 0,
  caKg: 0,
  prescriptionId: null,
  acknowledgeWarnings: false,
  overrideBlockReason: '',
  remark: '',
}
const taskForm = reactive({ ...defaultTaskForm, zoneIds: [] })

const devices = computed(() => (context.value?.devices || []).filter(d => d.status !== 'retired'))
const activeDevice = computed(() => devices.value.find(d => d.id === selectedDeviceId.value) || devices.value[0] || null)
const onlineCount = computed(() => devices.value.filter(d => d.online).length)
const activeTask = computed(() => activeDevice.value?.activeTask || null)
const openValves = computed(() => (activeDevice.value?.valveStates || []).filter(v => v.valve))
const runningPhase = computed(() => ['pre_flush', 'fertigating', 'post_flush', 'running', 'paused'].includes(activeDevice.value?.currentPhase))
const isFertigationRun = computed(() => activeTask.value?.mode === 'fertigation'
  || ['pre_flush', 'fertigating', 'post_flush'].includes(activeDevice.value?.currentPhase))
const isRunningBanner = computed(() => Boolean(activeTask.value || openValves.value.length || runningPhase.value))
const isFault = computed(() => activeDevice.value?.currentPhase === 'fault')
const showRunDetails = computed(() => isFault.value || runningPhase.value || openValves.value.length > 0
  || Boolean(activeTask.value && activeTask.value.status !== 'pending'))
const deviceState = computed(() => {
  const device = activeDevice.value
  if (!device) return '未接入控制器'
  if (isFault.value) return '设备故障'
  if (!device.online) return '设备离线'
  if (activeTask.value?.status === 'pending') return '指令下发中'
  const phase = activeTask.value?.stagePhase || device.currentPhase
  if (isRunningBanner.value) return phase === 'idle' ? '运行中' : phaseLabels[phase] || '运行中'
  return device.status === 'active' ? '待命' : deviceStatuses[device.status]
})
const telemetry = computed(() => {
  const status = activeDevice.value?.lastStatus
  return [
    ['总流量', status?.totalFlowLmin, 1, ' L/min'],
    ['压力', status?.pressureKpa, 0, ' kPa'],
    ['EC', status?.ecUsCm, 0, ' µS/cm'],
    ['pH', status?.ph, 1, ''],
  ].map(([label, value, digits, unit]) => ({
    label, text: value == null ? '—' : number(Number(value), digits) + unit, quiet: value == null || Number(value) === 0,
  }))
})

// Moisture Gauge Computations
const moisture = computed(() => context.value?.moisture || {})
const fcRange = computed(() => context.value?.field?.recommendedFcRange || { min: 55, max: 70 })
const fcPinLeft = computed(() => {
  const val = moisture.value.relativeFcPct
  if (!Number.isFinite(val)) return null
  return Math.max(2, Math.min(98, val))
})
const fcStateClass = computed(() => {
  const val = moisture.value.relativeFcPct
  if (!Number.isFinite(val)) return ''
  if (val < fcRange.value.min) return 'is-dry'
  if (val > fcRange.value.max) return 'is-wet'
  return 'is-ok'
})
const fcStatusLabel = computed(() => {
  const val = moisture.value.relativeFcPct
  if (!Number.isFinite(val)) return '暂无实测墒情'
  if (!moisture.value.fresh) return '读数待复核'
  if (val < fcRange.value.min) return '墒情偏干'
  if (val > fcRange.value.max) return '墒情偏湿'
  return '墒情适宜'
})
const fieldBlock = computed(() => evaluateGuardrails(context.value).find(guard => guard.level === 'block'))
const heroTone = computed(() => isFault.value || fieldBlock.value ? 'fault' : fcStateClass.value === 'is-dry' ? 'warn' : 'normal')
const heroTitle = computed(() => {
  const dev = activeDevice.value
  if (!dev) return '当前地块尚未接入水肥控制器'
  if (isFault.value) return '控制器发生故障，请先排查设备'
  if (!dev.online) return isRunningBanner.value ? '控制器已离线，请现场确认作业是否停止' : '当前控制器离线，恢复在线后可发起作业'
  if (isRunningBanner.value) {
    if (activeTask.value?.status === 'pending') return '水肥指令已下发，正在等待设备响应'
    if (activeTask.value?.status === 'paused' || dev.currentPhase === 'paused') return '当前水肥作业已暂停'
    return activeTask.value ? '水肥作业正在运行' : '分区阀门已开启，正在灌溉'
  }
  if (dev.status !== 'active') return '当前控制器未启用，请先检查设备配置'
  if (fieldBlock.value?.code === 'freeze') return '当前气温过低，暂停露地灌溉'
  if (fieldBlock.value?.code === 'harvest') return '地块处于收获或休耕阶段，暂停灌溉'
  if (!Number.isFinite(moisture.value.relativeFcPct)) return '暂无实时墒情，请先在田间确认是否缺水'
  if (!moisture.value.fresh) return '墒情读数需要复核，请先确认田间是否缺水'
  if (fcStateClass.value === 'is-wet') return '当前墒情偏湿，暂缓灌溉'
  if (fcStateClass.value === 'is-dry') return '当前墒情偏干，建议核对天气后滴灌补水'
  return '当前墒情适宜，设备在线待命'
})

// 3-stage fertigation progress bars
const stageProgress = computed(() => {
  const pct = Number(activeTask.value?.progressPct) || 0
  const phase = activeTask.value?.stagePhase || activeDevice.value?.currentPhase || 'idle'
  const prePct = phase === 'pre_flush' ? Math.min(100, Math.round((pct / 20) * 100))
    : pct >= 20 || ['fertigating', 'post_flush'].includes(phase) ? 100 : 0
  const fertPct = phase === 'fertigating'
    ? Math.max(0, Math.min(100, Math.round(((pct - 20) / 65) * 100)))
    : pct >= 85 || phase === 'post_flush' ? 100 : 0
  const postPct = phase === 'post_flush'
    ? Math.max(0, Math.min(100, Math.round(((pct - 85) / 15) * 100)))
    : (pct >= 100 ? 100 : 0)
  return [
    { key: 'pre_flush', label: '① 清水润管', pct: prePct, active: phase === 'pre_flush' },
    { key: 'fertigating', label: '② 水肥同施', pct: fertPct, active: phase === 'fertigating' },
    { key: 'post_flush', label: '③ 清水洗管', pct: postPct, active: phase === 'post_flush' },
  ]
})

// Task form derived values
const estimatedWaterM3 = computed(() => {
  if (!activeDevice.value) return 0
  return calcWaterM3(activeDevice.value.maxFlowLmin, taskForm.zoneIds.length, taskForm.durationMin)
})
const effectiveWaterM3 = computed(() => {
  if (customWater.value && Number(taskForm.waterAmountM3) > 0) return Number(taskForm.waterAmountM3)
  return estimatedWaterM3.value
})
const fertilizerPayload = computed(() => {
  if (taskForm.mode !== 'fertigation') return null
  const base = {
    nKg: Number(taskForm.nKg) || 0,
    pKg: Number(taskForm.pKg) || 0,
    kKg: Number(taskForm.kKg) || 0,
    caKg: Number(taskForm.caKg) || 0,
  }
  return {
    ...base,
    concentrationPct: calcConcentrationPct(base, Math.min(effectiveWaterM3.value, estimatedWaterM3.value)),
  }
})
const concentrationPct = computed(() => fertilizerPayload.value?.concentrationPct ?? 0)
const concentrationLevel = computed(() => {
  if (concentrationPct.value > 0.8) return 'block'
  if (concentrationPct.value > 0.5) return 'warn'
  return 'ok'
})
const liveGuardrails = computed(() => evaluateGuardrails(context.value, {
  mode: taskForm.mode,
  durationMin: taskForm.durationMin,
  waterAmountM3: effectiveWaterM3.value,
  fertilizer: fertilizerPayload.value,
}))
const warningGuards = computed(() => liveGuardrails.value.filter(g => g.level === 'warn'))
const blockGuards = computed(() => liveGuardrails.value.filter(g => g.level === 'block'))
const hasWarnGuard = computed(() => warningGuards.value.length > 0)
const hasBlockGuard = computed(() => blockGuards.value.length > 0)
const canOverride = computed(() => hasBlockGuard.value && admin.value && writable.value)
watch([canOverride, () => activeDevice.value?.id, () => blockGuards.value.map(g => g.code).join(',')], closeOverride)
watch(() => warningGuards.value.map(g => g.code).join(','), () => { taskForm.acknowledgeWarnings = false })

function closeOverride() {
  overrideOpen.value = false
  taskForm.overrideBlockReason = ''
}
const deviceBusyForTask = computed(() => {
  const dev = activeDevice.value
  if (!dev || !dev.online || dev.status !== 'active' || dev.currentPhase === 'fault') return true
  if (isRunningBanner.value) return true
  return false
})
const canSubmitTask = computed(() => {
  if (!writable.value || !activeDevice.value || deviceBusyForTask.value || busy.value) return false
  if (!taskForm.zoneIds.length) return false
  if (taskForm.triggerType === 'scheduled' && !taskForm.scheduledAt) return false
  if (hasWarnGuard.value && !taskForm.acknowledgeWarnings) return false
  if (hasBlockGuard.value && (!canOverride.value || !overrideOpen.value || !taskForm.overrideBlockReason.trim())) return false
  return true
})

const policy = computed(() => context.value?.policy || {})
const recent = computed(() => context.value?.recent30Days || {})
const weather = computed(() => context.value?.weather || {})
const fieldAreaMu = computed(() => Number(context.value?.field?.areaMu) || 0)
const scheduledTasks = computed(() => tasks.value.filter(task => task.triggerType === 'scheduled' && task.status === 'pending'))
const plannedWaterFeel = computed(() => formatWaterFeel(effectiveWaterM3.value, fieldAreaMu.value))
const solubleMix = computed(() => taskForm.mode === 'fertigation'
  ? estimateSolubleFertilizers(fertilizerPayload.value, effectiveWaterM3.value)
  : { items: [], totalKg: 0, commercialConcPct: null })

// Sync default selected device & zone selection when context loads or device changes
watch(devices, list => {
  if (!list.length) {
    selectedDeviceId.value = undefined
    return
  }
  if (!selectedDeviceId.value || !list.some(d => d.id === selectedDeviceId.value)) {
    const preferred = policy.value.defaultIrrigationDeviceId
    const ready = list.filter(d => d.online && d.status === 'active')
    const matched = ready.find(d => d.id === preferred) || ready[0] || list.find(d => d.id === preferred) || list[0]
    selectedDeviceId.value = matched.id
  }
})

watch(activeDevice, (dev, prev) => {
  if (!dev) {
    taskForm.zoneIds = []
    return
  }
  if (!prev || prev.id !== dev.id || !taskForm.zoneIds.length) {
    taskForm.zoneIds = Array.from({ length: dev.zoneCount }, (_, i) => i + 1)
  } else {
    taskForm.zoneIds = taskForm.zoneIds.filter(id => id >= 1 && id <= dev.zoneCount)
    if (!taskForm.zoneIds.length) {
      taskForm.zoneIds = Array.from({ length: dev.zoneCount }, (_, i) => i + 1)
    }
  }
})

const refreshTimers = new Set()
let refreshScope = new AbortController()

function clearRefreshTimers() {
  refreshScope.abort()
  for (const timer of refreshTimers) clearTimeout(timer)
  refreshTimers.clear()
}
watch(() => props.fieldId, () => {
  clearRefreshTimers()
  refreshScope = new AbortController()
  taskDrawerOpen.value = false
  context.value = null
  tasks.value = []
  events.value = []
  remarkOpen.value = false
  Object.assign(taskForm, defaultTaskForm, { zoneIds: [] })
  customWater.value = false
  policyOpen.value = false
}, { flush:'sync' })
onBeforeUnmount(clearRefreshTimers)

function refreshAfter(delay, scope = refreshScope) {
  const fieldId = props.fieldId
  if (scope.signal.aborted || !fieldId) return
  const timer = setTimeout(() => {
    refreshTimers.delete(timer)
    if (!scope.signal.aborted) loadAll(fieldId, scope.signal, true)
  }, delay)
  refreshTimers.add(timer)
}

async function loadAll(fieldId, signal, silent = false) {
  if (!fieldId) {
    context.value = null
    tasks.value = []
    events.value = []
    loading.value = false
    error.value = ''
    return
  }
  if (!silent) {
    loading.value = true
    error.value = ''
  }
  try {
    const [ctx, taskPage, eventList] = await Promise.all([
      getIrrigationContext(fieldId, signal),
      listIrrigationTasks({ fieldId, status: 'pending', size: 25 }, signal),
      listIrrigationEvents({ fieldId, limit: 25 }, signal).catch(() => []),
    ])
    if (signal?.aborted || fieldId !== props.fieldId) return
    context.value = ctx
    tasks.value = taskPage?.content || []
    events.value = Array.isArray(eventList) ? eventList : []
  } catch (cause) {
    if (!signal?.aborted) error.value = await errorMessage(cause)
  } finally {
    if (!signal?.aborted) loading.value = false
  }
}

watch([() => props.fieldId, revision, () => scenarios.revision], ([fieldId, reload], [previous, previousReload], cleanup) => {
  const ctl = new AbortController()
  cleanup(() => ctl.abort())
  const changed = fieldId !== previous || reload !== previousReload
  if (changed) {
    conversionInfo.value = null
    taskForm.prescriptionId = null
  }
  taskForm.acknowledgeWarnings = false
  closeOverride()
  loadAll(fieldId, ctl.signal, !changed)
}, { immediate: true })

// Real-time WebSocket updates on /topic/field/{fieldId}/status
watch(() => props.fieldId, (fieldId, _, cleanup) => {
  if (!fieldId) return
  let alive = true
  let refreshTimer = null
  const scheduleRefresh = () => {
    clearTimeout(refreshTimer)
    refreshTimer = setTimeout(() => {
      if (alive) loadAll(fieldId, undefined, true)
    }, 350)
  }

  const socket = useStompClient(
    [`/topic/field/${fieldId}/status`],
    frame => {
      if (!alive) return
      let msg
      try { msg = JSON.parse(frame.body) } catch { return }
      if (msg?.type !== 'irrigation_status' || !context.value) return
      const prevDevices = context.value.devices || []
      const existing = prevDevices.find(d => d.id === msg.deviceId)
      if (!existing) {
        scheduleRefresh()
        return
      }
      const hadActive = Boolean(existing.activeTask)
      const nowActive = Boolean(msg.activeTask)
      const nextDevices = prevDevices.map(d => (d.id === msg.deviceId ? {
        ...d,
        online: msg.online,
        currentPhase: msg.phase,
        valveStates: msg.valves ?? d.valveStates,
        lastStatus: msg.status ?? d.lastStatus,
        activeTask: msg.activeTask ?? null,
      } : d))
      context.value = { ...context.value, devices: nextDevices }

      if (msg.activeTask?.id && msg.activeTask.status !== 'pending') {
        tasks.value = tasks.value.filter(task => task.id !== msg.activeTask.id)
      }
      if (hadActive !== nowActive) {
        scheduleRefresh()
      }
    },
    state => { wsState.value = state },
  )
  socket.activate()

  const fallbackPoll = setInterval(() => {
    if (!alive || document.hidden) return
    if (activeTask.value || wsState.value !== 'live') {
      loadAll(fieldId, undefined, true)
    }
  }, 4000)

  cleanup(() => {
    alive = false
    clearTimeout(refreshTimer)
    clearInterval(fallbackPoll)
    socket.deactivate()
  })
}, { immediate: true })

// Auto-import prescription when routed via ?fromPrescriptionId=
async function importPrescription(prescriptionId, clearRoute = false) {
  if (!prescriptionId || busy.value) return
  const scope = refreshScope
  let redirected = false
  busy.value = 'import'
  try {
    const conv = await convertPrescriptionToIrrigation(prescriptionId)
    if (scope.signal.aborted) return
    if (conv.fieldId && conv.fieldId !== props.fieldId) {
      redirected = true
      emit('update:field-id', conv.fieldId)
      return
    }
    if (conv.deviceId && devices.value.some(d => d.id === conv.deviceId)) {
      selectedDeviceId.value = conv.deviceId
      await nextTick()
      if (scope.signal.aborted) return
    }
    conversionInfo.value = conv
    taskForm.triggerType = 'manual'
    taskForm.scheduledAt = ''
    taskForm.prescriptionId = conv.prescriptionId
    taskForm.mode = 'fertigation'
    taskForm.zoneIds = Array.isArray(conv.zoneIds) && conv.zoneIds.length ? [...conv.zoneIds] : taskForm.zoneIds
    taskForm.durationMin = Math.max(5, Math.min(240, conv.durationMin || 30))
    taskForm.waterAmountM3 = conv.waterAmountM3 ?? null
    customWater.value = Boolean(conv.waterAmountM3)
    taskForm.nKg = Number(conv.fertilizer?.nKg) || 0
    taskForm.pKg = Number(conv.fertilizer?.pKg) || 0
    taskForm.kKg = Number(conv.fertilizer?.kKg) || 0
    taskForm.caKg = Number(conv.fertilizer?.caKg) || 0
    taskForm.acknowledgeWarnings = false
    closeOverride()
    appliedPlan.value = 'import'
    taskDrawerOpen.value = true
    ElMessage.success(`已导入施肥处方 #${conv.prescriptionId}（已自动折算安全配比）`)
  } catch (cause) {
    if (!scope.signal.aborted) ElMessage.error(await errorMessage(cause))
  } finally {
    busy.value = ''
    if (clearRoute && !redirected && !scope.signal.aborted && props.fromPrescriptionId === prescriptionId) emit('consumed-prescription')
  }
}

watch([() => props.fromPrescriptionId, () => context.value?.field.id], ([id, field]) => {
  if (id && field === props.fieldId) importPrescription(id, true)
}, { immediate: true })

const appliedPlan = ref('water')
watch(() => [selectedDeviceId.value, taskForm.mode, taskForm.zoneIds.join(','), taskForm.durationMin,
  taskForm.nKg, taskForm.pKg, taskForm.kKg, taskForm.caKg, taskForm.prescriptionId],
  () => { appliedPlan.value = '' }, { flush: 'sync' })
watch(taskDrawerOpen, open => {
  if (open && !appliedPlan.value && taskForm.mode === 'water_only' && !taskForm.prescriptionId && taskForm.durationMin === 30) {
    appliedPlan.value = 'water'
  }
})

function quickPlan(fertilize) {
  const device = activeDevice.value
  if (!device || busy.value) return
  const stage = context.value.field.growthStage
  const area = fieldAreaMu.value
  const water = calcWaterM3(device.maxFlowLmin, device.zoneCount, 30)
  const recipe = {
    播种期: [2, 3, 3, 1], 出苗期: [2, 3, 3, 1], 苗期: [2, 3, 3, 1],
    花针期: [1, 2, 4, 3], 结荚期: [1, 2, 4, 3], 饱果期: [0, 2, 5, 1],
  }[stage]
  if (fertilize && (!recipe || !(area > 0 && water > 0))) {
    ElMessage.warning('当前无法生成轻施方案，请核对生育期、地块面积与设备流量')
    return
  }
  // 每份按 0.01 kg/亩折算，按实际供水能力限制总质量，向下取整到输入精度。
  const unit = fertilize ? Math.min(area * 0.01, water * 10 * 0.34 / recipe.reduce((a,b) => a+b)) : 0
  const doses = (recipe || [0,0,0,0]).map(part => Math.min(9999, Math.floor(part * unit * 100) / 100))
  if (fertilize && !doses.some(Boolean)) {
    ElMessage.warning('单次用量不足最小计量单位，请核对供水量和面积')
    return
  }
  clearPrescriptionImport()
  overrideOpen.value = false
  Object.assign(taskForm, {
    zoneIds: Array.from({ length: device.zoneCount }, (_, i) => i + 1),
    mode: fertilize ? 'fertigation' : 'water_only', durationMin: 30,
    triggerType: 'manual', scheduledAt: '',
    nKg: doses[0], pKg: doses[1], kKg: doses[2], caKg: doses[3],
    acknowledgeWarnings: false, overrideBlockReason: '',
  })
  appliedPlan.value = fertilize ? 'light' : 'water'
}

function clearPrescriptionImport() {
  conversionInfo.value = null
  taskForm.prescriptionId = null
  customWater.value = false
  taskForm.waterAmountM3 = null
}

function toggleZone(zoneId) {
  if (taskForm.zoneIds.includes(zoneId)) {
    if (taskForm.zoneIds.length === 1) { ElMessage.info('至少保留一个作业分区'); return }
    taskForm.zoneIds = taskForm.zoneIds.filter(id => id !== zoneId)
  } else {
    taskForm.zoneIds = [...taskForm.zoneIds, zoneId].sort((a, b) => a - b)
  }
}

function selectAllZones() {
  if (!activeDevice.value) return
  const all = Array.from({ length: activeDevice.value.zoneCount }, (_, i) => i + 1)
  taskForm.zoneIds = taskForm.zoneIds.length === all.length ? [1] : all
}

async function createDemoDevice() {
  if (!props.fieldId || busy.value) return
  const fieldId = props.fieldId, scope = refreshScope
  busy.value = 'demo'
  try {
    const dev = await createDemoIrrigationDevice(fieldId)
    if (scope.signal.aborted) return
    selectedDeviceId.value = dev.id
    ElMessage.success('模拟水肥一体机已就绪，正在同步在线状态…')
    await loadAll(fieldId, scope.signal, true)
    // Simulator sends first heartbeat within ~150ms; refresh once more to guarantee online state immediately
    refreshAfter(600, scope)
  } catch (cause) {
    ElMessage.error(await errorMessage(cause))
  } finally {
    busy.value = ''
  }
}

function openRegister() {
  editingDevice.value = null
  drawerOpen.value = true
}

function openEdit(device) {
  editingDevice.value = device
  drawerOpen.value = true
}

function onDeviceSaved(saved) {
  if (saved?.id) selectedDeviceId.value = saved.id
  revision.value++
  if (saved?.accessMode === 'simulated') {
    refreshAfter(600)
  }
}

function onDeviceRetired() {
  selectedDeviceId.value = undefined
  revision.value++
}

async function toggleValve(valve) {
  const dev = activeDevice.value
  if (!writable.value || !dev || !dev.online || dev.status !== 'active' || dev.activeTask || busy.value) return
  const opening = !valve.valve, scope = refreshScope
  if (opening && dev.currentPhase === 'fault') return
  const duration = manualDuration.value
  let acknowledgeWarnings = false
  let overrideBlockReason

  if (opening) {
    const guards = evaluateGuardrails(context.value, { mode: 'water_only', durationMin: duration })
    const blocks = guards.filter(g => g.level === 'block')
    const warns = guards.filter(g => g.level === 'warn')
    if (blocks.length) {
      const msg = blocks.map(g => g.message).join('；')
      if (!admin.value) {
        ElMessage.warning(`${msg}（需管理员复核放行）`)
        return
      }
      try {
        const { value } = await ElMessageBox.prompt(
          `${msg}。如为设施大棚、实测核验或模拟演练，请填写管理员复核放行理由：`,
          `农艺安全拦截 · 开启 ${valve.name || `${valve.id}# 分区`}`,
          {
            confirmButtonText: '复核并开阀',
            cancelButtonText: '取消',
            inputPlaceholder: '如：模拟水肥机演练 / 大棚内温正常',
            inputValidator: v => (v && v.trim().length > 0 ? true : '请填写放行理由'),
          },
        )
        overrideBlockReason = value.trim()
        acknowledgeWarnings = true
      } catch {
        return
      }
    } else if (warns.length) {
      try {
        await ElMessageBox.confirm(
          `${warns.map(g => g.message).join('；')}。确认手动开启「${valve.name || `分区 ${valve.id}`}」并自动运行 ${duration} 分钟？`,
          '安全提醒核对',
          { type: 'warning', confirmButtonText: '已核对，开启阀门', cancelButtonText: '取消' },
        )
        acknowledgeWarnings = true
      } catch {
        return
      }
    }
  }

  if (scope.signal.aborted || busy.value || activeDevice.value?.id !== dev.id ||
      (opening && (!writable.value || !activeDevice.value.online || activeDevice.value.currentPhase === 'fault' || activeDevice.value.activeTask))) return
  busy.value = `valve-${valve.id}`
  try {
    await controlIrrigationDevice(dev.id, {
      action: opening ? 'open_valve' : 'close_valve',
      zoneIds: [valve.id],
      durationMin: opening ? duration : undefined,
      acknowledgeWarnings,
      overrideBlockReason,
    })
    ElMessage.success(opening ? `已发送开启 ${valve.name || `分区 ${valve.id}`} 指令` : `已发送关闭 ${valve.name || `分区 ${valve.id}`} 指令`)
    refreshAfter(450, scope)
  } catch (cause) {
    ElMessage.error(await errorMessage(cause))
  } finally {
    busy.value = ''
  }
}

async function emergencyStop() {
  const dev = activeDevice.value
  if (!writable.value || !dev || busy.value) return
  const scope = refreshScope
  busy.value = 'estop'
  try {
    await controlIrrigationDevice(dev.id, { action: 'emergency_stop', acknowledgeWarnings: true })
    ElMessage.warning('已下发紧急停机指令，正在关闭全部阀门')
    refreshAfter(500, scope)
  } catch (cause) {
    ElMessage.error(await errorMessage(cause))
  } finally {
    busy.value = ''
  }
}

async function submitTask() {
  if (!canSubmitTask.value || !activeDevice.value) return
  const scope = refreshScope
  busy.value = 'submit'
  try {
    const body = {
      fieldId: props.fieldId,
      deviceId: activeDevice.value.id,
      zoneIds: [...taskForm.zoneIds],
      triggerType: taskForm.triggerType,
      mode: taskForm.mode,
      durationMin: taskForm.durationMin,
      waterAmountM3: effectiveWaterM3.value > 0 ? effectiveWaterM3.value : undefined,
      fertilizer: taskForm.mode === 'fertigation' ? fertilizerPayload.value : undefined,
      prescriptionId: taskForm.prescriptionId || undefined,
      scheduledAt: taskForm.triggerType === 'scheduled'
        ? new Date(taskForm.scheduledAt).toISOString()
        : undefined,
      acknowledgeWarnings: taskForm.acknowledgeWarnings,
      overrideBlockReason: canOverride.value && overrideOpen.value ? taskForm.overrideBlockReason.trim() : undefined,
      remark: taskForm.remark.trim() || undefined,
    }
    const created = await createIrrigationTask(body)
    if (scope.signal.aborted) return
    ElMessage.success(
      created.triggerType === 'scheduled'
        ? `定时水肥任务 #${created.id} 已预约`
        : `水肥任务 #${created.id} 已下发执行`,
    )
    taskForm.acknowledgeWarnings = false
    taskDrawerOpen.value = false
    closeOverride()
    taskForm.remark = ''
    remarkOpen.value = false
    if (created.triggerType === 'scheduled') {
      taskForm.triggerType = 'manual'
      taskForm.scheduledAt = ''
    }
    await loadAll(props.fieldId, undefined, true)
  } catch (cause) {
    ElMessage.error(await errorMessage(cause))
  } finally {
    busy.value = ''
  }
}

async function cancelTask(task) {
  if (!writable.value || busy.value) return
  const scope = refreshScope
  try {
    await ElMessageBox.confirm(`确认停止并取消水肥任务 #${task.id}？`, '取消作业', {
      type: 'warning', confirmButtonText: '确认取消', cancelButtonText: '继续运行',
    })
  } catch {
    return
  }
  if (scope.signal.aborted || busy.value) return
  busy.value = `cancel-${task.id}`
  try {
    await cancelIrrigationTask(task.id)
    ElMessage.success(`任务 #${task.id} 取消指令已下发`)
    refreshAfter(450, scope)
  } catch (cause) {
    ElMessage.error(await errorMessage(cause))
  } finally {
    busy.value = ''
  }
}

function openPolicyDialog() {
  if (!writable.value) return
  policyForm.autoIrrigationEnabled = Boolean(policy.value.autoIrrigationEnabled)
  policyForm.autoIrrigationRainSkip = policy.value.autoIrrigationRainSkip ?? true
  policyForm.irrigationThresholdPct = policy.value.irrigationThresholdPct ?? fcRange.value.min
  policyForm.defaultIrrigationDurationMin = Number(policy.value.defaultIrrigationDurationMin) || 30
  policyForm.defaultIrrigationDeviceId = policy.value.defaultIrrigationDeviceId ?? null
  policyOpen.value = true
}

async function savePolicy() {
  if (!writable.value || !props.fieldId || policySaving.value) return
  policySaving.value = true
  try {
    const updated = await updateIrrigationPolicy(props.fieldId, {
      autoIrrigationEnabled: policyForm.autoIrrigationEnabled,
      autoIrrigationRainSkip: policyForm.autoIrrigationRainSkip,
      irrigationThresholdPct: policyForm.irrigationThresholdPct,
      defaultIrrigationDurationMin: policyForm.defaultIrrigationDurationMin,
      defaultIrrigationDeviceId: policyForm.defaultIrrigationDeviceId || null,
    })
    if (context.value) {
      context.value = { ...context.value, policy: updated }
    }
    ElMessage.success('避灌保护设置已保存')
    policyOpen.value = false
  } catch (cause) {
    ElMessage.error(await errorMessage(cause))
  } finally {
    policySaving.value = false
  }
}

function copilotPrompt() {
  if (!context.value?.field) return ''
  const f = context.value.field
  const m = moisture.value
  const w = weather.value
  const fc = m.relativeFcPct != null ? `${number(m.relativeFcPct, 1)}% FC（${m.source === 'simulated' ? '模拟' : '实测'}）` : '暂无读数'
  const temp = w.temperatureC != null ? `${number(w.temperatureC, 1)} °C` : '暂无'
  const rain = w.maxPrecipitationProbability48hPct != null ? `48h 最高降水概率 ${number(w.maxPrecipitationProbability48hPct, 0)}%` : ''
  return `花生「${f.name}」生育期为${f.growthStage || '未记录'}，适宜墒情 ${fcRange.value.min}–${fcRange.value.max}% FC。当前墒情：${fc}；气温：${temp}；${rain}；近 30 天累计用水 ${number(recent.value.totalWaterM3, 2)} m³。请结合当前生育期、墒情与天气判断是否需要灌溉或水肥同施；如需作业请直接起草一份可执行的水肥任务卡供我确认，注明时长与安全护栏。`
}

defineExpose({ openRegister, openPolicyDialog, copilotPrompt, refreshTasks: () => loadAll(props.fieldId, undefined, true) })
</script>

<template>
  <section class="irr-root" aria-label="水肥一体控制">
    <!-- No Field Selected -->
    <div v-if="!fieldId" class="ps-card irr-empty">
      <div class="irr-empty-icon"><Odometer aria-hidden="true" /></div>
      <h2>选择一个地块开启水肥一体控制</h2>
      <p>查看墒情，安排灌溉和施肥。</p>
      <div v-if="fieldChoices.length" class="irr-field-pills">
        <el-button
          v-for="f in fieldChoices.slice(0, 8)"
          :key="f.id"
          @click="emit('update:field-id', f.id)"
        >
          <Location aria-hidden="true" style="margin-right: 4px" />{{ f.name }}
        </el-button>
      </div>
    </div>

    <template v-else>
      <div v-if="error" role="alert" class="ps-card ps-error ps-inline">
        {{ error }}
        <el-button text @click="revision++">重试</el-button>
      </div>

      <div v-if="loading && !context" class="ps-card ps-placeholder" role="status">
        正在读取地块墒情与水肥控制器状态…
      </div>

      <template v-else-if="context">
        <section class="ps-card irr-hero" :data-tone="heroTone" aria-labelledby="irr-decision-title">
          <div class="irr-hero-main">
            <h2 id="irr-decision-title">{{ heroTitle }}</h2>
            <div class="irr-hero-moisture">
              <div class="irr-hero-reading">
                <strong v-if="moisture.relativeFcPct != null">{{ number(moisture.relativeFcPct, 1) }}<small>% FC</small></strong>
                <strong v-else>—</strong>
                <span v-if="['scenario','simulated'].includes(moisture.source)" class="ps-sim">{{ moisture.source === 'scenario' ? '演练' : '模拟' }}</span>
              </div>
              <div class="irr-hero-gauge">
                <div class="irr-fc-scale">
                  <span>适宜 {{ fcRange.min }}–{{ fcRange.max }}% FC</span>
                  <span class="irr-hero-status" :class="!isFault && !fieldBlock ? fcStateClass : ''">{{ isFault ? '设备故障' : fieldBlock ? '作业受限' : fcStatusLabel }}</span>
                </div>
                <div class="irr-fc-gauge" :style="{ '--fc-min': fcRange.min + '%', '--fc-max': fcRange.max + '%' }" aria-hidden="true">
                  <div class="irr-fc-band" :style="{ left: `${fcRange.min}%`, width: `${fcRange.max - fcRange.min}%` }"></div>
                  <div v-if="fcPinLeft !== null" class="irr-fc-pin" :class="fcStateClass" :style="{ left: `${fcPinLeft}%` }"></div>
                </div>
              </div>
            </div>
            <div class="irr-hero-summary">
              <span>在线 {{ onlineCount }}/{{ devices.length }}</span>
              <span v-if="weather.temperatureC != null">当前气温 {{ number(weather.temperatureC, 1) }} °C</span>
            </div>
          </div>
          <div v-if="writable" class="irr-hero-actions">
            <button v-if="isRunningBanner || isFault" type="button" class="irr-estop-btn" :disabled="!!busy" @click="emergencyStop">
              <SwitchButton aria-hidden="true" />紧急停机
            </button>
            <el-button v-else type="primary" class="irr-start-task" :icon="VideoPlay" :disabled="deviceBusyForTask || !!busy" @click="taskDrawerOpen = true">
              发起水肥作业
            </el-button>
            <div class="irr-hero-aux">
              <button v-if="scheduledTasks.length" type="button" class="ps-text-button" @click="taskDrawerOpen = true">待执行（{{ scheduledTasks.length }}）</button>
            </div>
          </div>
        </section>

        <!-- Empty State when no devices registered on this field -->
        <div v-if="!devices.length" class="ps-card irr-empty">
          <div class="irr-empty-icon"><Connection aria-hidden="true" /></div>
          <h2>「{{ context.field.name }}」尚未接入水肥控制器</h2>
          <p>
            接入水肥控制器后即可远程控阀与下发任务，也可先创建四分区模拟机体验流程。
          </p>
          <div v-if="writable" class="irr-empty-actions">
            <el-button :loading="busy === 'demo'" :icon="VideoPlay" @click="createDemoDevice">
              一键创建模拟水肥机体验
            </el-button>
          </div>
        </div>

        <section v-else class="ps-card irr-console" aria-labelledby="irr-valves-title">
          <header class="irr-console-head">
            <h3 id="irr-valves-title">{{ activeDevice?.zoneCount === 4 ? '四分区电磁阀直控' : '分区电磁阀直控' }}</h3>
              <div class="irr-device-pick">
                <el-select
                  v-model="selectedDeviceId"
                  class="botanical-select irr-device-select"
                  popper-class="irr-picker-popper"
                  :persistent="false"
                  aria-label="选择水肥控制器"
                >
                  <el-option
                    v-for="d in devices"
                    :key="d.id"
                    :value="d.id"
                    :label="d.deviceName"
                  >
                    <span>{{ d.deviceName }}</span>
                    <small style="margin-left: 6px; color: #526b60">{{ d.online ? '在线' : '离线' }}</small>
                  </el-option>
                </el-select>

                <span
                  v-if="activeDevice"
                  class="irr-online-pill"
                  :class="activeDevice.currentPhase === 'fault' ? 'is-fault' : activeDevice.online ? 'is-online' : ''"
                >
                  {{ isFault ? '故障' : activeDevice.online ? '在线' : '离线' }}
                </span>
                <span v-if="activeDevice?.accessMode === 'simulated'" class="ps-sim">模拟设备</span>
              </div>

              <div class="irr-manual-dur">
                <span>手开定时</span>
                <div class="irr-dur-pills" role="group" aria-label="手动开阀自动定时">
                  <button v-for="m in [15, 30, 45]" :key="m" type="button" :aria-pressed="manualDuration === m" @click="manualDuration = m">
                    {{ m }} 分
                  </button>
                </div>
              </div>
              <div class="ps-inline irr-device-actions">
                <el-button
                  v-if="writable && activeDevice"
                  size="small"
                  :icon="EditPen"
                  @click="openEdit(activeDevice)"
                aria-label="配置控制器" :title="'配置 · 单区 ' + number(Number(activeDevice.maxFlowLmin), 0) + ' L/min'" />
                <el-button size="small" :icon="Refresh" aria-label="刷新控制器状态" :loading="loading" @click="loadAll(fieldId, undefined, true)" />
              </div>
          </header>

          <div v-if="activeDevice && showRunDetails" class="irr-run-banner" :class="{'is-fault':isFault}" role="status" aria-live="polite">
            <div class="irr-run-head">
              <div class="irr-run-title">
                <span class="irr-live-dot" aria-hidden="true"></span>
                <span v-if="isFault">设备故障</span>
                <template v-if="activeTask">
                  <span>
                    任务 #{{ activeTask.id }} · {{ modeLabels[activeTask.mode] || activeTask.mode }} ·
                    {{ phaseLabels[activeTask.stagePhase] || phaseLabels[activeDevice.currentPhase] }}
                  </span>
                </template>
                <span v-else-if="openValves.length">手动阀控运行中（已开 {{ openValves.length }} 个分区）</span>
                <span v-else-if="!isFault">{{ deviceState }}</span>
                <small v-if="!activeDevice.online">离线前上报</small>
              </div>
            </div>

            <!-- 3-Stage Fertigation Bar -->
            <div v-if="isFertigationRun" class="irr-stage-track">
              <div
                v-for="seg in stageProgress"
                :key="seg.key"
                class="irr-stage-seg"
                :class="{ 'is-active': seg.active }"
              >
                <div class="irr-stage-bar"><i :style="{ transform: `scaleX(${seg.pct / 100})` }"></i></div>
                <span>{{ seg.label }}</span>
              </div>
            </div>
            <el-progress
              v-else-if="activeTask"
              :percentage="activeTask.progressPct || 0"
              :stroke-width="8"
              color="#0e7490"
            />

            <div class="irr-run-foot">
              <template v-if="activeTask">
                <span>
                  累计实灌 <strong>{{ number(Number(activeTask.actualWaterM3 ?? 0), 2) }}</strong>
                  / {{ number(Number(activeTask.waterAmountM3 ?? 0), 2) }} m³ · 进度 {{ activeTask.progressPct || 0 }}%
                </span>
                <span>分区：{{ (activeTask.zoneIds || []).map(z => `${z}#`).join('、') }}</span>
                <el-button v-if="writable" text type="danger" :loading="busy === `cancel-${activeTask.id}`" @click="cancelTask(activeTask)">取消当前任务</el-button>
              </template>
              <span v-else-if="openValves.length">可点击对应分区关阀</span>
              <span v-else-if="isFault">请检查控制器状态后再启动作业</span>
            </div>
            <dl class="irr-telemetry-strip" aria-label="实时工程遥测">
              <div v-for="item in telemetry" :key="item.label" class="irr-telemetry-item">
                <dt>{{ item.label }}</dt><dd :class="{'irr-quiet':item.quiet}">{{ item.text }}</dd>
              </div>
            </dl>
          </div>

          <div v-if="activeDevice" class="irr-valves-grid">
            <button
              v-for="valve in activeDevice.valveStates"
              :key="valve.id"
              type="button"
              class="irr-valve-card"
              :class="{ 'is-open': valve.valve }"
              :disabled="!writable || !activeDevice.online || activeDevice.status !== 'active' || !!activeTask || !!busy || (isFault && !valve.valve)"
              :aria-pressed="Boolean(valve.valve)"
              @click="toggleValve(valve)"
            >
              <div class="irr-valve-info">
                <div class="irr-valve-name">
                  <span class="irr-valve-idx">{{ valve.id }}#</span>
                  <span>{{ formatZoneLabel(valve.id, valve.name, false) }}</span>
                </div>
                <div class="irr-valve-flow">
                  <span v-if="!activeDevice.online">设备离线</span>
                  <template v-else-if="valve.valve">
                    <Lightning aria-hidden="true" />
                    <span>已开启<template v-if="valve.flowLmin > 0"> · {{ number(Number(valve.flowLmin), 1) }} L/min</template></span>
                  </template>
                  <span v-else>已关闭<template v-if="activeTask"> · 作业锁定</template></span>
                </div>
              </div>
              <span class="irr-switch" aria-hidden="true"></span>
            </button>
          </div>
          <footer class="irr-console-footer">
            <button type="button" class="ps-text-button" @click="emit('open-ledger')">查看全部水肥与作业台账 <ArrowRight aria-hidden="true" /></button>
            <details class="ps-details irr-history-logs">
              <summary>近期避灌与控制日志（{{ events.length }}）</summary>
              <ol v-if="events.length" class="ps-audit">
                <li v-for="ev in events" :key="ev.id">
                  <strong>{{ eventTypeLabels[ev.eventType] || ev.eventType }}</strong>
                  · {{ tableTime(ev.createdAt) }}
                  <template v-if="ev.actor"> · {{ displayActor(ev.actor) }}</template>
                  <small>{{ ev.summary }}</small>
                </li>
              </ol>
              <p v-else class="ps-muted">暂无避灌或控制日志。</p>
            </details>
          </footer>
        </section>

        <ElDrawer v-model="taskDrawerOpen" title="发起水肥作业" direction="rtl" size="min(520px, 94vw)" append-to-body
          class="ps-drawer irr-task-drawer" :close-on-click-modal="busy !== 'submit'" :close-on-press-escape="busy !== 'submit'">
          <section class="irr-panel-body">
            <div v-if="writable && activeDevice" class="irr-quick-plans" role="group" aria-label="快捷方案">
              <button type="button" :aria-pressed="appliedPlan === 'water'" :disabled="!!busy" @click="quickPlan(false)">纯水补灌</button>
              <button type="button" :aria-pressed="appliedPlan === 'light'" :disabled="!!busy" @click="quickPlan(true)">生育期轻施水肥</button>
              <button type="button" :aria-pressed="appliedPlan === 'import'" :disabled="!!busy || !context.latestPrescription"
                :title="context.latestPrescription?.title || '暂无施肥处方'" @click="importPrescription(context.latestPrescription?.id)">导入最新施肥处方</button>
            </div>
            <details v-if="scheduledTasks.length" class="ps-details irr-scheduled">
              <summary>待执行水肥任务（{{ scheduledTasks.length }}）</summary>
              <ul>
                <li v-for="task in scheduledTasks" :key="task.id">
                  <span>#{{ task.id }} · {{ tableTime(task.scheduledAt) }} · {{ modeLabels[task.mode] }}</span>
                  <el-button v-if="writable" text type="danger" :loading="busy === `cancel-${task.id}`" @click="cancelTask(task)">取消预约</el-button>
                </li>
              </ul>
            </details>
            <!-- Prescription Import Banner -->
            <div v-if="conversionInfo" class="irr-rx-banner">
              <div class="irr-rx-banner-head">
                <strong>已导入施肥处方 #{{ conversionInfo.prescriptionId }}</strong>
                <el-button text size="small" @click="clearPrescriptionImport">清除关联</el-button>
              </div>
              <small>
                单次建议 {{ conversionInfo.durationMin }} 分钟 · 计划用水 {{ number(Number(conversionInfo.waterAmountM3), 2) }} m³
              </small>
              <details v-if="conversionNotes.length" class="irr-rx-notes">
                <summary>溶肥与用量说明</summary>
                <p v-for="(note, index) in conversionNotes" :key="index">{{ note }}</p>
              </details>
            </div>

            <details class="ps-details irr-custom"><summary>自定义分区与模式 · {{ taskForm.triggerType === 'scheduled' && taskForm.scheduledAt ? tableTime(taskForm.scheduledAt) : '定时预约' }}</summary>
            <div v-if="activeDevice" class="ps-control-label irr-form-step">
              <div class="irr-conc-row">
                <h4>选择作业分区</h4>
                <button type="button" class="ps-text-button" style="min-height: 22px; font-size: 0.76rem" @click="selectAllZones">
                  {{ taskForm.zoneIds.length === activeDevice.zoneCount ? '仅留首区' : '全选' }}
                </button>
              </div>
              <div class="irr-zone-pills" role="group" aria-label="选择灌溉分区">
                <button
                  v-for="(name, idx) in activeDevice.zoneNames"
                  :key="idx + 1"
                  type="button"
                  class="irr-zone-pill"
                  :aria-pressed="taskForm.zoneIds.includes(idx + 1)"
                  @click="toggleZone(idx + 1)"
                >
                  {{ formatZoneLabel(idx + 1, name) }}
                </button>
              </div>
            </div>

            <section class="irr-form-step" aria-labelledby="irr-mode-step">
              <h4 id="irr-mode-step">选择模式与时机</h4>
              <div class="irr-time-mode">
                <!-- Mode Switch -->
                <div class="ps-control-label">
                  <span>作业模式</span>
                  <div class="irr-segmented" role="group" aria-label="选择灌溉模式">
                    <button type="button" :aria-pressed="taskForm.mode === 'water_only'" @click="taskForm.mode = 'water_only'">
                      纯水灌溉
                    </button>
                    <button type="button" :aria-pressed="taskForm.mode === 'fertigation'" @click="taskForm.mode = 'fertigation'">
                      水肥同施
                    </button>
                  </div>
                </div>

                <!-- Timing Toggle -->
                <div class="ps-control-label">
                  <span>执行时机</span>
                  <div class="irr-segmented" role="group" aria-label="选择执行时机">
                    <button type="button" :aria-pressed="taskForm.triggerType === 'manual'" @click="taskForm.triggerType = 'manual'">
                      立即执行
                    </button>
                    <button type="button" :aria-pressed="taskForm.triggerType === 'scheduled'" @click="taskForm.triggerType = 'scheduled'">
                      定时预约
                    </button>
                  </div>
                  <el-date-picker
                    v-if="taskForm.triggerType === 'scheduled'"
                    v-model="taskForm.scheduledAt"
                    type="datetime"
                    placeholder="选择未来启动时间"
                    popper-class="irr-picker-popper"
                    style="width: 100%; margin-top: 4px"
                    aria-label="预约执行时间"
                  />
                </div>
              </div>
            </section>
            </details>
            <section class="irr-form-step" aria-labelledby="irr-volume-step">
              <h4 id="irr-volume-step">{{ taskForm.mode === 'fertigation' ? '水肥同施' : '纯水灌溉' }} · 时长与用水</h4>
              <div class="irr-volume-time">
                <div class="ps-control-label">
                  <span>计划时长（分钟）</span>
                  <div class="irr-duration-row">
                    <el-slider v-model="taskForm.durationMin" :min="5" :max="240" :step="5" @input="customWater = false" />
                    <el-input-number
                      v-model="taskForm.durationMin"
                      :min="5"
                      :max="240"
                      :step="5"
                      size="small"
                      aria-label="计划时长分钟"
                      @change="customWater = false"
                    />
                  </div>
                </div>

                <div class="irr-water-chip">
                  <span>预计用水 · {{ taskForm.zoneIds.length }} 区</span>
                  <strong>{{ number(effectiveWaterM3, 2) }} m³</strong>
                  <small v-if="plannedWaterFeel" class="irr-water-feel">{{ plannedWaterFeel.shortText }}</small>
                </div>
              </div>

              <!-- Nutrients 2x2 Grid (only for Fertigation) -->
              <template v-if="taskForm.mode === 'fertigation'">
                <details class="irr-dose-details">
                  <summary>查看/微调养分用量</summary>
                <div class="irr-nutrients-grid">
                  <label class="ps-control-label">
                    <span>纯氮 N (kg)</span>
                    <el-input-number v-model="taskForm.nKg" :min="0" :max="9999" :step="0.5" :precision="2" aria-label="纯氮用量" />
                  </label>
                  <label class="ps-control-label">
                    <span>五氧化二磷 P₂O₅ (kg)</span>
                    <el-input-number v-model="taskForm.pKg" :min="0" :max="9999" :step="0.5" :precision="2" aria-label="磷肥用量" />
                  </label>
                  <label class="ps-control-label">
                    <span>氧化钾 K₂O (kg)</span>
                    <el-input-number v-model="taskForm.kKg" :min="0" :max="9999" :step="0.5" :precision="2" aria-label="钾肥用量" />
                  </label>
                  <label class="ps-control-label">
                    <span>氧化钙 CaO (kg)</span>
                    <el-input-number v-model="taskForm.caKg" :min="0" :max="9999" :step="0.5" :precision="2" aria-label="钙肥用量" />
                  </label>
                </div>

                </details>
                <div class="irr-conc-box" :data-level="concentrationLevel">
                  <div class="irr-conc-row">
                    <span>预计纯养分浓度 · 0.5% 提醒 / 0.8% 阻断</span>
                    <strong>{{ number(concentrationPct, 3) }}%</strong>
                  </div>
                  <div class="irr-conc-track">
                    <i :style="{ transform: `scaleX(${Math.min(1, concentrationPct)})` }"></i>
                  </div>
                  <small>商品肥浓度约为纯养分的 1.5–2.5 倍，请核对包装稀释倍数。</small>
                </div>

                <div v-if="solubleMix.items.length" class="irr-soluble-card">
                  <div class="irr-conc-row">
                    <span>泵房水溶肥参考称料（滴灌专用）</span>
                    <strong v-if="solubleMix.commercialConcPct != null">实配约 {{ number(solubleMix.commercialConcPct, 2) }}%</strong>
                  </div>
                  <div class="irr-soluble-grid">
                    <div v-for="item in solubleMix.items" :key="item.key" class="irr-soluble-item">
                      <span>{{ item.name }}<small>{{ item.grade }}</small></span>
                      <strong>{{ item.text }}</strong>
                    </div>
                  </div>
                </div>
              </template>
            </section>
            <div class="irr-guards" aria-live="polite">
              <div v-if="hasBlockGuard" class="ps-guard" data-level="block">
                <Warning aria-hidden="true" />
                <div>
                  <strong>安全拦截</strong>
                  <p>{{ blockGuards[0].message }}</p>
                  <details v-if="blockGuards.length > 1" class="irr-extra-guards">
                    <summary>其他拦截原因（{{ blockGuards.length - 1 }}）</summary>
                    <ul><li v-for="guard in blockGuards.slice(1)" :key="guard.code">{{ guard.message }}</li></ul>
                  </details>
                </div>
              </div>
              <div v-if="hasWarnGuard" class="ps-guard" data-level="warn">
                <Warning aria-hidden="true" />
                <div>
                  <strong>安全提醒</strong>
                  <p v-for="guard in warningGuards" :key="guard.code">{{ guard.message }}</p>
                  <label v-if="writable" class="ps-check irr-acknowledge">
                    <input v-model="taskForm.acknowledgeWarnings" type="checkbox">已现场核对并确认
                  </label>
                </div>
              </div>
              <p v-if="!hasBlockGuard && !hasWarnGuard && liveGuardrails.length" class="irr-guard-ok">
                <CircleCheck aria-hidden="true" />{{ liveGuardrails[0].message }}
              </p>
            </div>

            <div v-if="canOverride" class="irr-optional">
              <button type="button" class="ps-text-button irr-disclosure" :aria-expanded="overrideOpen"
                aria-controls="irr-override-reason" @click="overrideOpen ? closeOverride() : overrideOpen = true">
                管理员应急放行 <span aria-hidden="true">{{ overrideOpen ? '▴' : '▾' }}</span>
              </button>
              <label v-if="overrideOpen" id="irr-override-reason" class="ps-control-label">
                <span>复核理由（写入审计日志）</span>
                <el-input v-model="taskForm.overrideBlockReason" type="textarea" :rows="2" maxlength="2000"
                  placeholder="填写现场复核依据" aria-label="管理员复核放行理由" />
              </label>
            </div>
            <p v-else-if="hasBlockGuard && writable" class="ps-review">此作业须由管理员复核后放行。</p>

            <div v-if="writable" class="irr-optional">
              <button v-if="!remarkOpen && !taskForm.remark" type="button" class="ps-text-button irr-disclosure"
                aria-expanded="false" aria-controls="irr-remark" @click="remarkOpen = true">+ 添加作业备注</button>
              <label v-else id="irr-remark" class="ps-control-label">
                <span>作业备注（选填）</span>
                <el-input v-model="taskForm.remark" maxlength="500" placeholder="记录补灌目的或肥源批次" aria-label="作业备注" />
              </label>
            </div>

            <p v-if="deviceBusyForTask && writable" class="ps-muted" role="status">
              {{ !activeDevice ? '请先接入水肥控制器' : !activeDevice.online ? '当前控制器离线，上线后可下发任务' : isFault ? '请先排除设备故障' : activeDevice.status !== 'active' ? '请先启用控制器' : '请先等待作业结束或关闭手动阀门' }}
            </p>
          </section>
          <template #footer>
            <div class="ps-drawer-actions">
              <el-button :disabled="busy === 'submit'" @click="taskDrawerOpen = false">关闭</el-button>
              <el-button v-if="writable" type="primary" :loading="busy === 'submit'" :disabled="!canSubmitTask" @click="submitTask">
                {{ taskForm.triggerType === 'scheduled' ? '创建定时水肥任务' : '立即启动' }}
              </el-button>
            </div>
          </template>
        </ElDrawer>
      </template>
    </template>

    <!-- Register / Edit Device Drawer -->
    <IrrigationDeviceDrawer
      v-if="writable"
      v-model="drawerOpen"
      :field-id="fieldId"
      :fields="fieldChoices"
      :device="editingDevice"
      @saved="onDeviceSaved"
      @retired="onDeviceRetired"
    />

    <!-- Auto-Irrigation Policy Dialog -->
    <el-dialog append-to-body v-if="writable" v-model="policyOpen" title="避灌保护设置" width="min(92vw, 600px)" align-center class="ps-dialog irr-policy-dialog">
      <form class="ps-drawer-body" @submit.prevent="savePolicy">
        <p class="irr-policy-intro">设置低温、降雨避灌和设备保护。自动巡检和滴灌请到管家的「托管设置」。</p>
        <label class="ps-check" style="justify-content: space-between">
          <span>启用墒情低阈值自动补灌（仅采信 30 分钟内实测墒情）</span>
          <el-switch v-model="policyForm.autoIrrigationEnabled" />
        </label>

        <label class="ps-check" style="justify-content: space-between">
          <span>启用降雨避灌（预报 48h 降水 ≥ 60% 或降雨中自动节水）</span>
          <el-switch v-model="policyForm.autoIrrigationRainSkip" />
        </label>

        <div class="ps-form-grid">
          <label class="ps-control-label">
            <span>补灌触发阈值 (% FC)</span>
            <el-input-number v-model="policyForm.irrigationThresholdPct" :min="35" :max="80" :step="1" aria-label="补灌触发阈值" />
          </label>
          <label class="ps-control-label">
            <span>默认补灌时长 (分钟)</span>
            <el-input-number v-model="policyForm.defaultIrrigationDurationMin" :min="5" :max="180" :step="5" aria-label="默认补灌时长" />
          </label>
        </div>

        <div class="irr-policy-guide">
          <el-button text :disabled="policyForm.irrigationThresholdPct === fcRange.min"
            @click="policyForm.irrigationThresholdPct = fcRange.min">按当前生育期推荐下限 · {{ fcRange.min }}% FC</el-button>
          <p v-if="policyForm.irrigationThresholdPct >= fcRange.max" class="ps-guard" data-level="warn" role="status">
            阈值已达到或超过生育期适宜上限，易导致偏湿误灌。建议设为 {{ fcRange.max }}% FC 以下。
          </p>
        </div>
        <label class="ps-control-label">
          <span>默认执行水肥控制器</span>
          <el-select
            v-model="policyForm.defaultIrrigationDeviceId"
            class="botanical-select"
            :persistent="false"
            clearable
            placeholder="不指定默认控制器"
            popper-class="irr-picker-popper"
            aria-label="默认执行水肥控制器"
          >
            <el-option v-for="d in devices.filter(device => device.status === 'active')" :key="d.id" :value="d.id" :label="`${d.deviceName} (${d.online ? '在线' : '离线'})`" />
          </el-select>
        </label>

        <div class="ps-drawer-actions">
          <el-button @click="policyOpen = false">取消</el-button>
          <el-button type="primary" native-type="submit" :loading="policySaving">保存策略</el-button>
        </div>
      </form>
    </el-dialog>
  </section>
</template>
