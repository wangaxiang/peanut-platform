import { client, data } from './client'

const path = id => '/prescriptions/' + id
const post = (id, action, body) => client.post(path(id) + '/' + action, body).then(data)

export const getPrescriptionContext = (fieldId, signal) => client.get('/prescriptions/context', { params: { fieldId }, signal }).then(data)
export const listPrescriptions = (params, signal) => client.get('/prescriptions', { params, signal }).then(data)
export const getPrescription = (id, signal) => client.get(path(id), { signal }).then(data)
export const latestPrescription = (fieldId, signal) => client.get('/prescriptions/latest-by-field', { params:{ fieldId }, signal }).then(data)
export const createPrescription = body => client.post('/prescriptions', body, { timeout: 90000 }).then(data)
export const savePrescription = (id, body) => client.put(path(id) + '/zones', body, { timeout: 90000 }).then(data)
export const resetPrescription = id => post(id, 'reset-zones')
export const copyPrescription = id => post(id, 'duplicate')
export const confirmPrescription = (id, body) => post(id, 'confirm', body)
export const completePrescription = (id, body) => post(id, 'complete', body)
export const cancelPrescription = id => post(id, 'cancel')
export const deletePrescription = id => client.delete(path(id)).then(data)
export const getOperationsLedger = (params, signal) => client.get('/prescriptions/ledger', { params, signal }).then(data)

export async function downloadPrescription(id, format) {
  const { data: blob } = await client.get(path(id) + '/export', { params: { format }, responseType: 'blob', timeout: 90000 })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = 'prescription-' + id + (format === 'shapefile' ? '.zip' : '.geojson')
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

export const levels = ['skip', 'low', 'medium', 'high']
export const levelNames = {
  fertilize: { skip:'免施', low:'轻施', medium:'标准', high:'重施' },
  spray: { skip:'免喷', low:'轻防', medium:'常防', high:'重点防治' },
}
export const palettes = { fertilize: ['#eef4f0', '#a7dfc0', '#38a169', '#145b40'], spray: ['#eef7f1', '#fde68a', '#f59e0b', '#dc2626'] }
export const statuses = { draft: '草稿', confirmed: '已确认', executing: '执行中', executed: '已完成', failed: '执行失败', cancelled: '已取消' }
export const pestNames = { leaf_spot: '叶斑病', rust: '锈病', stem_rot: '茎腐病', southern_blight: '白绢病', aphid: '蚜虫', spider_mite: '红蜘蛛', grub: '蛴螬', bollworm: '棉铃虫' }
export function operationsLink(fieldId, options={}) {
  return '#/operations?'+new URLSearchParams({fieldId,...options})
}

export function alertPrescriptionLink(row) {
  if(!row.fieldId || !['active','acknowledged'].includes(row.status)) return undefined
  const metric=row.metric || ''
  let mapType
  if (/^soil_(?:[npk]_mg_kg|moisture(?:_|$))/.test(metric) || /土壤养分|土壤水分|墒情/.test(row.title || '')) mapType='fertilize'
  else if (/insect|spore|pest|disease/.test(metric) || /虫情|孢子|病害|虫害/.test(row.title || '')) mapType='spray'
  return mapType ? operationsLink(row.fieldId,{mapType,create:1}) : undefined
}
export const rateFields = {
  fertilize: [['amount_n', '氮 N'], ['amount_p', '磷 P₂O₅'], ['amount_k', '钾 K₂O'], ['amount_ca', '钙 CaO']],
  spray: [['dose_per_mu', '亩用药量'], ['water_l_per_mu', '亩兑水量']],
}
export const number = (value, places = 1) => Number.isFinite(value) ? value.toLocaleString('zh-CN', {
  maximumFractionDigits: places, minimumFractionDigits: places,
}) : '—'
export const dateTime = value => value ? new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false }) : '—'
export const errorMessage = async error => {
  const body = error.response?.data
  if (body instanceof Blob) {
    try { return JSON.parse(await body.text()).msg || error.message } catch { return error.message }
  }
  return body?.msg || error.message || '作业请求失败'
}

export function zoneGroups(zones, type) {
  const groups = levels.map(level => ({ level, area: 0, count: 0, sums: {} }))
  for (const { properties: p } of zones?.features || []) {
    const group = groups[levels.indexOf(p.rate_level)]
    if (!group) continue
    group.area += p.area_mu
    group.count++
    for (const [key] of rateFields[type]) group.sums[key] = (group.sums[key] || 0) + p[key] * p.area_mu
  }
  return groups
}

export function previewSummary(record, groups) {
  const prior = record.summary || {}
  const total = key => groups.reduce((sum, group) => sum + (group.sums[key] || 0), 0)
  const compare = (baseline, amount) => baseline ? 100 * (baseline - amount) / baseline : 0
  if (record.mapType === 'spray') {
    const dose = total('dose_per_mu'), water = total('water_l_per_mu')
    const count = prior.tank_capacity_l ? Math.ceil(water / prior.tank_capacity_l) : 0
    return { ...prior, total_dose: dose, total_water_l: water, tank_count: count, dose_per_tank: count ? dose / count : 0,
      saving_pct: compare(prior.uniform_dose, dose), estimated_saving_yuan: (prior.uniform_dose - dose) * prior.reference_price_yuan_per_l_or_kg / 1000 }
  }
  const keys = ['n', 'p2o5', 'k2o', 'cao']
  const summary = { ...prior }
  const products = (prior.commercial_fertilizers || []).map((product, i) => {
    const nutrient = total(rateFields.fertilize[i][0])
    const kg = nutrient / product.nutrient_fraction
    summary['total_' + keys[i] + '_kg'] = nutrient
    return { ...product, total_kg: kg, reference_bags: Math.ceil(kg / product.bag_kg) }
  })
  const costDifference = products.reduce((sum, product, i) => sum +
    (prior.commercial_fertilizers[i].total_kg - product.total_kg) * product.reference_price_yuan_per_kg, 0)
  return { ...summary, commercial_fertilizers: products, saving_pct: compare(prior.uniform_product_kg, products.reduce((sum, p) => sum + p.total_kg, 0)),
    estimated_saving_yuan: prior.estimated_saving_yuan + costDifference }
}
