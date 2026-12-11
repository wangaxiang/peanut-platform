import { client, data } from './client'

export const getIrrigationContext = (fieldId, signal) =>
  client.get('/irrigation/context', { params: { fieldId }, signal }).then(data)

export const listIrrigationDevices = (fieldId, signal) =>
  client.get('/irrigation/devices', { params: fieldId ? { fieldId } : {}, signal }).then(data)

export const getIrrigationDevice = (id, signal) =>
  client.get(`/irrigation/devices/${id}`, { signal }).then(data)

export const createIrrigationDevice = body =>
  client.post('/irrigation/devices', body).then(data)

export const createDemoIrrigationDevice = fieldId =>
  client.post('/irrigation/devices/demo', { fieldId }).then(data)

export const updateIrrigationDevice = (id, body) =>
  client.put(`/irrigation/devices/${id}`, body).then(data)

export const retireIrrigationDevice = id =>
  client.delete(`/irrigation/devices/${id}`).then(data)

export const listIrrigationTasks = (params, signal) =>
  client.get('/irrigation/tasks', { params, signal }).then(data)

export const createIrrigationTask = body =>
  client.post('/irrigation/tasks', body).then(data)

export const cancelIrrigationTask = id =>
  client.post(`/irrigation/tasks/${id}/cancel`).then(data)

export const controlIrrigationDevice = (id, body) =>
  client.post(`/irrigation/devices/${id}/control`, body).then(data)

export const updateIrrigationPolicy = (fieldId, body) =>
  client.put(`/irrigation/fields/${fieldId}/policy`, body).then(data)

export const convertPrescriptionToIrrigation = (prescriptionId, signal) =>
  client.get(`/irrigation/from-prescription/${prescriptionId}`, { signal }).then(data)

export const listIrrigationEvents = (params, signal) =>
  client.get('/irrigation/events', { params, signal }).then(data)

export const deviceStatuses = {
  active: '启用',
  inactive: '停用',
  maintenance: '维护中',
  retired: '已退役',
}

export const phaseLabels = {
  idle: '待机就绪',
  pre_flush: '清水润管',
  fertigating: '水肥同施',
  post_flush: '清水洗管',
  running: '灌溉运行中',
  paused: '已暂停',
  fault: '设备故障',
  done: '已完成',
  cancelled: '已取消',
  failed: '执行失败',
}

export const taskStatuses = {
  pending: '待执行',
  running: '执行中',
  paused: '已暂停',
  done: '已完成',
  cancelled: '已取消',
  failed: '执行失败',
}

export const triggerLabels = {
  manual: '手动',
  scheduled: '定时',
  sensor: '自动补灌',
}

export const modeLabels = {
  water_only: '纯水灌溉',
  fertigation: '水肥同施',
}

export const eventTypeLabels = {
  device_registered: '登记控制器',
  device_updated: '更新控制器',
  device_retired: '控制器退役',
  task_pending: '创建任务',
  task_reviewed: '农艺审核',
  task_dispatch_claimed: '定时到点',
  command_start: '下发启动',
  command_stop: '下发停止',
  command_emergency_stop: '紧急停机',
  command_valve_control: '手动阀控',
  valve_override: '手动开阀放行',
  task_running: '阶段推进',
  task_paused: '任务暂停',
  task_done: '作业完工',
  task_cancelled: '作业取消',
  task_failed: '作业失败',
  command_rejected: '下发拒收',
  farm_event_written: '写入农事',
  rain_skip: '降雨避灌',
  sensor_trigger: '墒情自动触发',
  sensor_data_skip: '墒情过期跳过',
  sensor_device_skip: '无可用控制器跳过',
  sensor_guard_skip: '护栏拦截跳过',
}

export function formatZoneLabel(id, name, withPrefix = true) {
  const prefix = new RegExp('^(?:(?:' + id + '\\s*#|分区\\s*' + id + '(?!\\d))[\\s·：:–-]*)+')
  const label = (name || '').trim().replace(prefix, '').trim() || '分区'
  return withPrefix ? id + '#' + label : label
}

export function displayActor(actor) {
  return ({ 'local-admin': '本地管理员', scheduler: '定时调度', sensor: '墒情自动触发' })[actor] ?? actor ?? '—'
}

const remarkNumber = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2, useGrouping: false })
export function formatFarmRemark(remark) {
  return remark?.replace(/-?\d+\.\d{3,}/g, value => remarkNumber.format(value)) || '—'
}

function cleanNutrientValue(raw) {
  if (raw == null || raw === '' || raw === '未上报') return { text: '未上报', muted: true }
  const n = Number(raw)
  if (!Number.isFinite(n)) return { text: String(raw), muted: false }
  if (n <= 0) return { text: '未施用', muted: true }
  return { text: `${remarkNumber.format(n)} kg`, muted: false }
}

export function parseFarmRemark(remark) {
  const formatted = formatFarmRemark(remark)
  if (!remark || formatted === '—') {
    return {
      simulated: false, taskId: null, prescriptionId: null, fertilizerLabel: '',
      nutrients: [], nutrientValues: null, extraNote: '',
    }
  }
  let text = formatted.trim()
  let simulated = false
  if (text.startsWith('【模拟执行】')) {
    simulated = true
    text = text.slice('【模拟执行】'.length).trim()
  }
  let taskId = null
  text = text.replace(/水肥任务\s*#(\d+)/, (_, id) => { taskId = Number(id); return '' })

  let fertilizerLabel = ''
  let nutrients = []
  let nutrientValues = null
  const nutrientPattern = /[，,]?\s*(肥料实绩|肥料计划)\s*N\/P₂O₅\/K₂O\/CaO\s*([^\s，,。]+)\s*kg/
  text = text.replace(nutrientPattern, (_, label, values) => {
    fertilizerLabel = label
    const parts = values.split('/')
    const meta = [
      { key: 'N', field: 'nKg', name: '氮', formula: 'N' },
      { key: 'P', field: 'pKg', name: '磷', formula: 'P₂O₅' },
      { key: 'K', field: 'kKg', name: '钾', formula: 'K₂O' },
      { key: 'Ca', field: 'caKg', name: '钙', formula: 'CaO' },
    ]
    const vals = { nKg: 0, pKg: 0, kKg: 0, caKg: 0 }
    nutrients = meta.map((item, idx) => {
      const num = Number(parts[idx])
      if (Number.isFinite(num) && num > 0) vals[item.field] = num
      const parsed = cleanNutrientValue(parts[idx])
      return { ...item, ...parsed }
    })
    nutrientValues = vals
    return ''
  })

  let prescriptionId = null
  text = text.replace(/[，,]?\s*关联处方\s*#(\d+)/, (_, id) => { prescriptionId = Number(id); return '' })

  const extraNote = text.replace(/^[，,。\s]+|[，,。\s]+$/g, '').replace(/[，,]{2,}/g, '，')
  return { simulated, taskId, prescriptionId, fertilizerLabel, nutrients, nutrientValues, extraNote }
}

const oneDecimal = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 1, useGrouping: false })
const twoDecimal = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2, useGrouping: false })

/**
 * 将纯养分 (N / P₂O₅ / K₂O / CaO, kg) 折算为滴灌常用全水溶肥参考称料，避免难溶肥堵塞滴头。
 * 规则：水溶硝酸钙 (CaO 26% · N 15%) -> 磷酸二氢钾 (P₂O₅ 52% · K₂O 34%) -> 水溶硫酸钾 (K₂O 50%) -> 尿素 (N 46%)
 */
export function estimateSolubleFertilizers(nutrients, waterM3) {
  if (!nutrients || typeof nutrients !== 'object') {
    return { items: [], totalKg: 0, commercialConcPct: null }
  }
  const nKg = Math.max(0, Number(nutrients.nKg) || 0)
  const pKg = Math.max(0, Number(nutrients.pKg) || 0)
  const kKg = Math.max(0, Number(nutrients.kKg) || 0)
  const caKg = Math.max(0, Number(nutrients.caKg) || 0)

  const items = []
  let suppliedN = 0
  let suppliedK = 0

  if (caKg > 0.01) {
    const kg = caKg / 0.26
    suppliedN += kg * 0.15
    items.push({ key: 'ca_no3', name: '水溶硝酸钙', grade: 'CaO 26% · 含氮 15%', kg, text: `${oneDecimal.format(kg)} kg` })
  }
  if (pKg > 0.01) {
    const kg = pKg / 0.52
    suppliedK += kg * 0.34
    items.push({ key: 'mkp', name: '磷酸二氢钾', grade: 'P₂O₅ 52% · K₂O 34%', kg, text: `${oneDecimal.format(kg)} kg` })
  }
  const remK = Math.max(0, kKg - suppliedK)
  if (remK > 0.05) {
    const kg = remK / 0.50
    items.push({ key: 'k2so4', name: '水溶硫酸钾', grade: 'K₂O 50%', kg, text: `${oneDecimal.format(kg)} kg` })
  }
  const remN = Math.max(0, nKg - suppliedN)
  if (remN > 0.05) {
    const kg = remN / 0.46
    items.push({ key: 'urea', name: '尿素', grade: 'N 46%', kg, text: `${oneDecimal.format(kg)} kg` })
  }

  // Reorder cleanly: 尿素 -> 磷酸二氢钾 -> 水溶硫酸钾 -> 水溶硝酸钙
  const order = { urea: 1, mkp: 2, k2so4: 3, ca_no3: 4 }
  items.sort((a, b) => (order[a.key] || 9) - (order[b.key] || 9))

  const totalKg = items.reduce((sum, item) => sum + item.kg, 0)
  const water = Number(waterM3) || 0
  const commercialConcPct = water > 0 && totalKg > 0 ? Math.round((totalKg / (water * 10)) * 100) / 100 : null
  return { items, totalKg, totalText: `${oneDecimal.format(totalKg)} kg`, commercialConcPct }
}

/**
 * 将总用水量 (m³) 与地块面积 (亩) 换算为亩均用水量与折合水深 (1 m³/亩 = 1.5 mm)。
 */
export function formatWaterFeel(waterM3, areaMu) {
  const water = Number(waterM3)
  const area = Number(areaMu)
  if (!Number.isFinite(water) || water <= 0 || !Number.isFinite(area) || area <= 0) return null
  const perMuM3 = water / area
  const depthMm = perMuM3 * 1.5
  const feel = depthMm < 3 ? '轻滴追肥' : depthMm <= 12 ? '常规补墒' : '深层透灌'
  const perMuStr = twoDecimal.format(perMuM3)
  const depthStr = depthMm < 1 ? oneDecimal.format(Math.max(0.1, depthMm)) : oneDecimal.format(depthMm)
  return {
    perMuM3,
    depthMm,
    feel,
    perMuText: `亩均 ${perMuStr} m³`,
    shortText: `亩均 ${perMuStr} m³ · 约 ${depthStr} mm`,
    fullText: `亩均 ${perMuStr} m³（约 ${depthStr} mm 水深 · ${feel}）`,
  }
}

export function formatFertilizerChips(fertilizer) {
  if (!fertilizer || typeof fertilizer !== 'object') return []
  const items = [
    ['nKg', '氮 N'],
    ['pKg', '磷 P₂O₅'],
    ['kKg', '钾 K₂O'],
    ['caKg', '钙 CaO'],
  ]
  return items
    .map(([key, label]) => {
      const n = Number(fertilizer[key])
      return Number.isFinite(n) && n > 0 ? { key, label, text: `${remarkNumber.format(n)} kg` } : null
    })
    .filter(Boolean)
}

export function calcWaterM3(maxFlowLmin, zoneCount, durationMin) {
  const flow = Number(maxFlowLmin) || 0
  const zones = Number(zoneCount) || 0
  const mins = Number(durationMin) || 0
  if (flow <= 0 || zones <= 0 || mins <= 0) return 0
  return Math.round((flow * zones * mins) / 10) / 100
}

export function calcConcentrationPct(fertilizer, waterM3) {
  const water = Number(waterM3) || 0
  if (!fertilizer || water <= 0) return 0
  const mass = ['nKg', 'pKg', 'kKg', 'caKg'].reduce((sum, key) => {
    const val = Number(fertilizer[key])
    return sum + (Number.isFinite(val) && val > 0 ? val : 0)
  }, 0)
  if (mass <= 0) return 0
  return Math.ceil((mass / (water * 10)) * 1e6 - 1e-9) / 1e6
}

export function evaluateGuardrails(context, task) {
  if (!context) return []
  const guards = []
  const stage = context.field?.growthStage || ''
  const range = context.field?.recommendedFcRange || { min: 55, max: 70 }
  const weather = context.weather || {}
  const moisture = context.moisture || {}

  if (weather.temperatureC == null) {
    guards.push({ level: 'warn', code: 'temperature_unavailable', message: '当前气温暂无，请现场核对后再开启露地灌溉。' })
  } else if (weather.temperatureC <= 0) {
    guards.push({ level: 'block', code: 'freeze', message: '当前气温 ≤ 0°C，暂停露地滴灌，防止冻管和冻苗。' })
  } else if (weather.temperatureC <= 10) {
    guards.push({ level: 'warn', code: 'low_temp', message: '当前气温偏低，请核对地温和管路条件，建议回暖后灌溉。' })
  }

  if (stage.includes('收获') || stage.includes('休耕')) {
    guards.push({ level: 'block', code: 'harvest', message: '收获期、已收获或休耕地块暂停作物灌溉。' })
  }

  if (moisture.relativeFcPct != null) {
    const unverified = !moisture.fresh || !['real', 'scenario'].includes(moisture.source)
    if (unverified) {
      guards.push({ level: 'warn', code: 'moisture_unverified', message: '当前墒情已过期或来自模拟设备，请现场复核。' })
    } else if (stage === '饱果期' && moisture.relativeFcPct > 65) {
      guards.push({ level: 'warn', code: 'wet_full_pod', message: '饱果期控水防烂果与黄曲霉，当前墒情偏高，不建议继续灌溉。' })
    } else if (stage !== '饱果期' && moisture.relativeFcPct > range.max) {
      guards.push({ level: 'warn', code: 'wet_soil', message: `当前墒情超过生育期适宜上限 ${range.max}% FC，建议顺延灌溉。` })
    }
  }

  if ((weather.rainfallMm != null && weather.rainfallMm > 0)
      || (weather.maxPrecipitationProbability48hPct >= 60)) {
    guards.push({ level: 'warn', code: 'rain_skip', message: '正在降雨或未来 48 小时预报有明显降水，建议顺延节水。' })
  }

  if (task?.mode === 'fertigation') {
    const water = Number(task.waterAmountM3) || 0
    const computed = calcConcentrationPct(task.fertilizer, water)
    const declared = task.fertilizer?.concentrationPct
    const concentration = Number.isFinite(declared) ? Math.max(declared, computed) : computed
    if (!Number.isFinite(concentration) || concentration < 0) {
      guards.push({ level: 'block', code: 'concentration_missing', message: '水肥同施需填写肥液浓度。' })
    } else if (concentration > 0.8) {
      guards.push({ level: 'block', code: 'fertilizer_burn', message: '肥液浓度超过 0.8%，有严重烧根风险。' })
    } else if (concentration > 0.5) {
      guards.push({ level: 'warn', code: 'fertilizer_concentration', message: '肥液浓度超过 0.5%，请核对配比并适度稀释。' })
    }
  }

  if ((Number(task?.durationMin) || 0) > 180) {
    guards.push({ level: 'warn', code: 'long_duration', message: '单次作业超过 180 分钟，请核对需水量，防止漫灌。' })
  }

  if (!guards.length) {
    guards.push({ level: 'ok', code: 'moisture_range', message: `当前生育期适宜墒情 ${range.min}–${range.max}% FC，可执行作业。` })
  }
  return guards
}

export function alertIrrigationLink(row) {
  if (!row?.fieldId || !['active', 'acknowledged'].includes(row.status)) return undefined
  const metric = row.metric || ''
  const text = `${row.title || ''} ${row.message || ''}`
  const lowMoistureMetric = metric === 'soil_moisture_vwc_pct'
    && (row.observed == null || row.threshold == null || row.observed <= row.threshold)
  if (lowMoistureMetric || /缺水|干旱|墒情偏低|墒情不足|低墒情/.test(text)) {
    return `#/operations?tab=irrigation&fieldId=${row.fieldId}`
  }
  return undefined
}
