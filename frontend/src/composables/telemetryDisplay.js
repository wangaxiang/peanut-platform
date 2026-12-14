export function formatMetricValue(value, precision) {
  if (!Number.isFinite(value)) return '—'
  const digits=Number.isInteger(precision)&&precision>=0&&precision<=20?precision:3
  return new Intl.NumberFormat('zh-CN',{maximumFractionDigits:digits}).format(value===0?0:value)
}

export function telemetryGap(step, sampleIntervalSeconds) {
  return Math.max(step*2,(sampleIntervalSeconds??300)*2500)
}
