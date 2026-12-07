import { client, data } from './client'

export const NOTIFICATIONS_CHANGED = 'peanut:notifications-changed'
const changed = response => {
  window.dispatchEvent(new Event(NOTIFICATIONS_CHANGED))
  return data(response)
}

export const getPestCatalog = () => client.get('/pest/catalog').then(data)
export const getPestOverview = fieldId => client.get('/pest/overview', { params: { fieldId } }).then(data)
export const getPestDetections = params => client.get('/pest/detections', { params }).then(data)
export const getPestDetail = id => client.get('/pest/detections/' + id).then(data)
export const getPestMap = fieldId => client.get('/pest/detections/map', { params: { fieldId } }).then(data)
export const scanPestSample = body => client.post('/pest/detect/demo', body).then(changed)
export const scanPestFlight = id => client.post('/pest/detect/flight/' + id, null, { timeout: 250000 }).then(changed)
export const getReviewQueue = fieldId => client.get('/pest/review-queue', { params: { fieldId } }).then(data)
export const getPestSpread = (fieldId, signal) => client.get('/pest/detections/spread-risk', { params: { fieldId }, signal }).then(data)
export const getPestStress = (fieldId, signal) => client.get('/pest/detections/stress-zones', { params: { fieldId }, signal }).then(data)
export const getPestHeatmap = (id, signal) => client.get('/pest/detections/' + id + '/heatmap', { responseType: 'blob', signal, timeout: 250000 }).then(response => response.data)
export const scanPestSnapshot = body => client.post('/pest/detect/iot-snapshot', body, { timeout: 250000 }).then(changed)
export const scanPestImage = (fieldId, file, location, slicingMode, video = false) => {
  const form = new FormData()
  form.append('fieldId', fieldId)
  form.append('file', file)
  if (location) {
    form.append('lat', location.lat)
    form.append('lng', location.lng)
  }
  if (!video && slicingMode) form.append('slicingMode', slicingMode)
  return client.post(video ? '/pest/detect/video' : '/pest/detect/upload', form, { timeout: 250000 }).then(changed)
}
export const reviewPest = (id, body) => client.post('/pest/detections/' + id + '/expert', body).then(changed)
export const treatPest = (id, farmEvent) =>
  client.post('/pest/detections/' + id + '/treat', { status: 'treated', farmEvent }).then(changed)
export const deletePest = id => client.delete('/pest/detections/' + id).then(changed)
export const clearPestSamples = fieldId => client.delete('/pest/detections/simulated', { params: { fieldId } }).then(changed)
export const exportPestDataset = includeSimulated => client.get('/pest/dataset/export', {
  params: { includeSimulated }, responseType: 'blob', timeout: 250000,
}).then(response => response.data)

export const pestMapLink = (fieldId, point) => '#/fields?' + new URLSearchParams({
  ...(fieldId ? { fieldId } : {}), pests: '1', ...(point ? { lat: point.lat, lng: point.lng } : {}),
})

export async function pestImageUrl(path, signal) {
  if (!/^\/api\/pest\/images\/[a-f0-9-]+\.(png|jpg|webp)$/.test(path)) return null
  const response = await client.get(path.slice(4), { responseType: 'blob', signal })
  return URL.createObjectURL(response.data)
}

export const severity = { none: '未检出', low: '轻度', medium: '中度', high: '重度' }
export const pestTypes = { disease: '病害', insect: '虫害' }
export const pestSources = { flight: '无人机巡田', manual_upload: '人工上传', demo: '演示样本', video_patrol: '短视频巡田', iot_trap: '设备抓拍' }
export const handlingStatuses = { pending: '待处置', confirmed: '已确认', treated: '已施药处置', ignored: '已忽略' }
export const expertStatuses = { unreviewed: '待复核', agreed: '核准 AI 结论', revised: '人工改判', rejected: '误报忽略' }
export const locationSources = { flight_geotiff: '巡田影像定位', exif_gps: '照片 GPS', manual_pick: '地图选点' }
const dateTime = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'short' })
export const pestTime = value => value ? dateTime.format(new Date(value)) : '未知时间'
export const percent = value => Number.isFinite(value) ? (value * 100).toFixed(1) + '%' : '—'
export const sprayText = window => ({ potential: '微风适宜施药', avoid: '大风/降雨暂缓喷药' }[window?.status] ?? '气象资料不足')
export const pestError = (error, fallback) => error.response?.data?.msg === 'MODEL_NOT_CONFIGURED'
  ? '实机模型权重待挂载。可使用标准样本体验识别。'
  : error.response?.data?.msg || fallback
