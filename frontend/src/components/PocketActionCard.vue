<script setup>
import { computed } from 'vue'
import { pestNames } from '../api/prescriptions'

const props = defineProps({ action:Object, writable:Boolean, busy:Boolean })
const emit = defineEmits(['decide'])
const names = {
  ALERT_RESOLVE:'处理告警', PEST_REVIEW:'复核病虫害', IRRIGATION_TASK:'水肥补灌任务',
  FARM_EVENT_BATCH:'记下农事', WATCHDOG_CREATE:'开启田间提醒', MEMORY_SAVE:'记住地块情况',
  PATROL_MISSION:'无人机巡田', GROWTH_REPORT:'生成生长周报', PRESCRIPTION_DRAFT:'生成处方草稿',
}
const eventNames = { SOW:'播种', FERTILIZE:'施肥', SPRAY:'施药', IRRIGATE:'浇水', INSPECT:'巡田', HARVEST:'收获', DRAIN:'排涝', CLEARING:'清田', GROWTH_CONTROL:'控旺', FOLIAR_CALCIUM:'补钙', MULCH_WEED:'除草', DRYING:'晾晒' }
const payload = computed(() => props.action.proposedPayload || {})
const title = computed(() => {
  const p = payload.value
  if (props.action.actionType === 'PRESCRIPTION_DRAFT') {
    return p.mapType === 'spray' ? '生成' + (pestNames[p.targetPestCode] || '') + '变量施药处方' : '生成变量施肥处方'
  }
  return names[props.action.actionType] || '请在大屏复核'
})
const summary = computed(() => {
  const p = payload.value
  const facts = [p.treatedAreaMu && p.treatedAreaMu + ' 亩', p.durationMin && p.durationMin + ' 分钟',
    p.totalWaterM3 && '用水 ' + p.totalWaterM3 + ' 立方米', p.fertilizer?.name].filter(Boolean)
  if (facts.length) return facts.join(' · ')
  if (p.events?.length) return p.events.map(e => [e.eventDate,eventNames[e.eventType] || '农事',e.productName, e.dosageText, e.totalCostYuan != null && e.totalCostYuan + ' 元', e.remark].filter(Boolean).join(' ')).join('；')
  if (props.action.actionType === 'ALERT_RESOLVE') return (p.alertTitle || '设备告警') + (p.alertAction === 'resolve' ? ' · 标记已解决' : ' · 确认已知晓')
  if (props.action.actionType === 'PEST_REVIEW') return (p.pestName || '病虫害检出') + (p.reviewStatus === 'rejected' ? ' · 判为误报' : ' · 同意识别结果')
  if (p.autoLaunch) return '创建后请到巡田中心确认起飞 · ' + (p.taskName || '巡田')
  return p.summaryHint || p.content || p.purpose || p.naturalText || p.title || p.advisory || props.action.summary || '请核对后再决定'
})
const block = computed(() => {
  const a = props.action, p = payload.value
  if (a.status === 'REJECTED' || a.status === 'EXECUTED') return ''
  if (p.fieldId !== a.fieldId) return '地块不匹配，请重新提问'
  if (a.vetoReason || a.status === 'VETOED_BLOCKED' || !a.proposedPayload || !names[a.actionType]) return a.vetoReason || '请到大屏复核'
  if (a.actionType === 'PATROL_MISSION' && !p.droneDeviceId) return '没有可用的无人机'
  if (a.actionType !== 'IRRIGATION_TASK') return ''
  if (!p.deviceId || !p.zoneIds?.length) return '请检查控制器和阀区'
  if (!(p.totalWaterM3 > 0 && p.durationMin > 0)) return '请核对水量和时长'
  if (p.maxFlowLMin && p.totalWaterM3 > p.maxFlowLMin * p.zoneIds.length * p.durationMin / 1000) return '用水量超过设备能力'
  if (p.fertilizer?.concentrationPct > p.maxConcentrationPct) return '肥液浓度过高'
  return ''
})
const warning = computed(() => {
  const p = payload.value
  const interval = p.events?.find(e => e.safetyIntervalDays)?.safetyIntervalDays
  if (interval) return '入账后记录 ' + interval + ' 天安全间隔，请核对产品标签'
  return p.warnings?.join('；') || (p.requiresAcknowledgement || props.action.safetyLevel === 'L3' || p.autoLaunch
    ? p.advisory || '请确认现场条件允许执行' : '')
})
</script>

<template>
  <article class="pf-card pf-action">
    <h3>{{ title }}<span v-if="block || (action.status === 'PENDING' && warning)" class="pf-tag">{{ block ? '已拦截' : '需确认' }}</span></h3>
    <p>{{ summary }}</p>
    <div v-if="action.status === 'PENDING' || block" class="pf-check" :class="{ caution:warning, blocked:block }">{{ block || warning || '✓ 安全护栏已通过' }}</div>
    <div v-if="writable && action.status === 'PENDING'" class="pf-pair">
      <button :disabled="busy" @click="emit('decide', action, false)">忽略</button>
      <button class="pf-primary" :disabled="busy || !!block" @click="emit('decide', action, true, warning)">同意执行</button>
    </div>
    <p v-else>{{ action.status === 'EXECUTED' ? '已执行' : action.status === 'REJECTED' ? '已忽略' : '仅供查看' }}</p>
  </article>
</template>

