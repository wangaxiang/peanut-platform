// Platform reference bands for monitoring, expressed in %FC and °C respectively.
const stageBands = {
  苗期: { moisture: [40, 60], temperature: [20, 28], note: '足墒时避免频繁灌水' },
  花针期: { moisture: [60, 75], temperature: [23, 30], note: '低于 50% FC 时关注果针下扎和结实' },
  结荚期: { moisture: [60, 75], temperature: [25, 32], note: '低于 50% FC 时关注结实和荚果膨大' },
  饱果期: { moisture: [50, 60], temperature: [23, 30], note: '注意排涝，避免根荚长时间过湿' },
  收获期: { moisture: [45, 60], temperature: [18, 28], note: '结合荚果成熟度和田间可作业性安排收获' },
}
export const hasFieldCapacity = capacity => Number.isFinite(capacity) && capacity > 0
export function agronomyBand(stage, metric, capacity) {
  const reference = stageBands[stage]
  if (!reference) return null
  if (metric === 'soil_temp_c') {
    const [min, max] = reference.temperature
    return { min, max, text: `当前${stage} · 地温参考 ${min}–${max} °C` }
  }
  const [min, max] = reference.moisture
  const scale = metric === 'relative_fc_pct' ? 1 : hasFieldCapacity(capacity) ? capacity / 100 : null
  return scale === null ? null : {
    min: min * scale, max: max * scale,
    text: `当前${stage} · 墒情参考 ${min}–${max}% FC。${reference.note}`,
  }
}

export function soilMoistureStatus(value, capacity) {
  if (!Number.isFinite(value) || !hasFieldCapacity(capacity)) return null
  const relative = value / capacity * 100
  return {
    percent: Math.round(relative),
    label: relative < 60 ? '偏旱' : relative > 90 ? '偏湿' : '墒情适宜',
    tone: relative < 60 ? 'dry' : relative > 90 ? 'wet' : 'normal',
  }
}
