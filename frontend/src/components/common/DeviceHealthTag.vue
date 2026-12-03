<script setup>
import { computed } from 'vue'
import { ElTag } from 'element-plus'

const props = defineProps({ device: { type: Object, required: true } })
const health = computed(() => {
  const row = props.device
  if (row.status !== 'active') return { label: '关注', tone: 'info', reason: '设备当前未启用' }
  if (row.faultCode) return { label: '异常', tone: 'danger', reason: '设备上报故障' }
  if (!row.online && row.lastSeenAt) return { label: '异常', tone: 'danger', reason: '设备离线' }
  if (!row.online) return { label: '关注', tone: 'warning', reason: '等待首次连接' }
  if (row.batteryPct != null && row.batteryPct < 20) return { label: '关注', tone: 'warning', reason: '电量低于 20%' }
  if (row.signalStrengthPct != null && row.signalStrengthPct < 30) return { label: '关注', tone: 'warning', reason: '信号低于 30%' }
  if (row.metricCodes?.length && (!row.lastTelemetryAt ||
      Date.now() - Date.parse(row.lastTelemetryAt) > (row.sampleIntervalSeconds ?? 60) * 3000)) {
    return { label: '关注', tone: 'warning', reason: '遥测数据可能过期' }
  }
  return { label: '健康', tone: 'success', reason: '设备在线，暂无健康异常' }
})
</script>

<template>
  <ElTag :type="health.tone" effect="plain" size="small" round :title="health.reason">{{ health.label }}</ElTag>
</template>
