import { shallowRef } from 'vue'
import { client, data } from './client'

export const agronomyReferences = shallowRef(null)
let loading
export function loadAgronomyReferences() {
  if (agronomyReferences.value) return Promise.resolve(agronomyReferences.value)
  if (!loading) {
    loading = client.get('/fields/agronomy').then(data).then(value => {
      agronomyReferences.value = value
      return value
    }).finally(() => { loading = undefined })
  }
  return loading
}

const stageBands = {
  苗期: [20, 28], 花针期: [23, 30], 结荚期: [25, 32], 饱果期: [23, 30], 收获期: [18, 28],
}
export const hasFieldCapacity = capacity => Number.isFinite(capacity) && capacity >= 10 && capacity <= 60
const moistureRange = stage => {
  const bands = agronomyReferences.value?.moisture
  return bands?.[stage] ?? bands?.default
}
export function agronomyBand(stage, metric, capacity) {
  if (metric === 'soil_temp_c') {
    if (!stageBands[stage]) return null
    const [min, max] = stageBands[stage]
    return { min, max, text: `当前${stage} · 地温参考 ${min}–${max} °C` }
  }
  const range = moistureRange(stage)
  if (!range) return null
  const { min, max } = range
  const scale = metric === 'relative_fc_pct' ? 1 : hasFieldCapacity(capacity) ? capacity / 100 : null
  return scale === null ? null : {
    min: min * scale, max: max * scale,
    text: `按当前生育期评估 · 墒情适宜 ${min}–${max}% FC`,
  }
}

export function moistureStatusFromFc(relative, growthStage) {
  const range = moistureRange(growthStage)
  if (!Number.isFinite(relative) || !range) return null
  const { min, max } = range
  return {
    percent: Math.round(relative),
    label: relative < min ? '偏旱' : relative > max ? '偏湿' : '墒情适宜',
    tone: relative < min ? 'dry' : relative > max ? 'wet' : 'normal',
    min, max,
  }
}

export function soilMoistureStatus(value, capacity, growthStage) {
  if (!Number.isFinite(value) || value < 0 || value > 100 || !hasFieldCapacity(capacity)) return null
  return moistureStatusFromFc(value / capacity * 100,growthStage)
}

const shanghai = new Intl.DateTimeFormat('sv-SE',{timeZone:'Asia/Shanghai'})
export const shanghaiDate = () => shanghai.format(new Date())
export const isStaleSample = (time, now=Date.now()) => {
  const sampledAt=Date.parse(time)
  return !Number.isFinite(sampledAt) || now-sampledAt>86400000
}
export function sampleAge(time,now=Date.now()) {
  const sampledAt=Date.parse(time)
  if (!Number.isFinite(sampledAt)) return '采样时间未知'
  const minutes=Math.max(0,Math.floor((now-sampledAt)/60000))
  if (minutes===0) return '刚刚'
  if (minutes<60) return `${minutes} 分钟前`
  if (minutes<1440) return `${Math.floor(minutes/60)} 小时前`
  return `${Math.floor(minutes/1440)} 天前`
}
