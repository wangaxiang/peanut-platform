<script setup>
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Aim, ArrowDown, ArrowRight, Clock, Cpu, DataAnalysis, Delete, FirstAidKit, Grid, Picture, Position, RefreshLeft, UploadFilled } from '@element-plus/icons-vue'
import { ElCheckbox, ElDrawer, ElDropdown, ElDropdownItem, ElDropdownMenu, ElForm, ElFormItem, ElLoading, ElMessage, ElMessageBox, ElTable, ElTableColumn, ElUpload } from 'element-plus'
import { useAuthStore } from '../stores/auth'

import FarmEventForm from '../components/FarmEventForm.vue'
import PestBoxAnnotator from '../components/PestBoxAnnotator.vue'
import { getDevices } from '../api/devices'
import PestInspector from '../components/PestInspector.vue'
import PestModelCenter from '../components/PestModelCenter.vue'
import PestPhoto from '../components/PestPhoto.vue'
import { inField } from '../composables/patrolRoute'
import { tableTime } from '../composables/tableTime'
import { replaceHashParams } from '../composables/hashRoute'
import { operationsLink, pestNames } from '../api/prescriptions'
import {
  clearPestSamples, deletePest, expertStatuses, getPestCatalog, getPestDetail, getPestDetections,
  getPestOverview, handlingStatuses, locationSources, percent, pestError, pestMapLink, pestSources, pestTime, pestTypes,
  reviewPest, scanPestImage, scanPestSample, scanPestSnapshot, getReviewQueue, severity, sprayText, treatPest,
} from '../api/pest'

const props = defineProps({ fieldId: Number, fieldChoices: { type: Array, required: true }, route: String })
const emit = defineEmits(['copilot'])
const vLoading = ElLoading.directive
const auth = useAuthStore()
const writable = computed(() => !auth.enabled || ['ADMIN', 'OPERATOR'].includes(auth.user?.role))
const admin = computed(() => !auth.enabled || auth.user?.role === 'ADMIN')
const fieldName = id => props.fieldChoices.find(field => field.id === id)?.name ?? '地块 #' + id

const DeviceLocationMap = defineAsyncComponent(() => import('../components/DeviceLocationMap.vue'))
const PestMonitoringTrend = defineAsyncComponent(() => import('../components/PestMonitoringTrend.vue'))
const tab = ref('diagnose')
const mode = ref('image')
const slicingMode = ref('adaptive')
const samplesOpen = ref(false)
const devices = ref([])
const device = ref(null)
const queue = ref([])
const queueBusy = ref(false)
const queueError = ref('')
let queueVersion = 0
const expertBoxes = ref()
const annotating = ref(false)
watch(expertBoxes, (boxes, previous) => {
  if (boxes !== undefined && previous === undefined && review.severity === reviewTarget.value?.severity) review.severity = 'auto'
  if (boxes?.length && (review.status === 'rejected' ||
    (review.status === 'agreed' && boxes.some(box => box.source !== 'ai_kept')))) review.status = 'revised'
})
const categories = [{name:'叶斑病',type:'disease'},{name:'锈病',type:'disease'},{name:'茎腐病',type:'disease'},{name:'白绢病',type:'disease'},
  {name:'蚜虫',type:'insect'},{name:'红蜘蛛',type:'insect'},{name:'蛴螬',type:'insect'},{name:'棉铃虫',type:'insect'}]
const accept = computed(() => mode.value === 'video' ? '.mp4,.mov,.webm' : '.jpg,.jpeg,.png,.webp')
async function loadQueue() {
  const version = ++queueVersion
  queueBusy.value = true
  queueError.value = ''
  try {
    const result = await getReviewQueue(props.fieldId)
    if (version === queueVersion) queue.value = result
  } catch (error) {
    if (version === queueVersion) queueError.value = pestError(error, '暂时无法获取复核队列')
  } finally {
    if (version === queueVersion) queueBusy.value = false
  }
}
const quickReviewing = ref(null)
async function quickReview(entry, status) {
  if (!writable.value || quickReviewing.value || queueBusy.value) return
  quickReviewing.value = { id: entry.id, status }
  try {
    const updated = await reviewPest(entry.id, {
      status, severity: status === 'agreed' ? entry.severity : 'none', pestName: null, advice: '',
    })
    toast('success', status === 'agreed' ? '已同意 AI 结论' : '已标记为误报')
    await refreshRecord(updated)
  } catch (error) {
    toast('error', pestError(error, '复核保存失败'))
  } finally {
    quickReviewing.value = null
  }
}
async function reviewFromQueue(entry) {
  try {
    const detail = await getPestDetail(entry.id)
    startReview(detail.detection, true)
  } catch (error) { toast('error', pestError(error, '无法打开复核记录')) }
}
function clearBoxes() {
  review.status = 'rejected'
  review.severity = 'none'
}
const uploadArea = ref(null)
const sampleArea = ref(null)
let focusTarget
const catalog = ref(null)
const overview = ref(null)
const catalogError = ref('')
const modelOpen = ref(false)
let catalogRefresh
const overviewError = ref('')
const scanField = ref(props.fieldId)
const fieldsForMap = computed(() => props.fieldChoices.filter(field => field.id === scanField.value && field.geometry))
const file = ref(null)
const uploader = ref(null)
const preview = ref(null)
const advancedOpen = ref(false)
const pickOpen = ref(false)
const location = ref(null)
const placingSample = ref(true)
const busy = ref('')
const scanError = ref('')
const main = ref(null)
const imageLoading = ref(false)
const imageError = ref('')
let imageRequest = 0
const linkedDetection = computed(() => {
  const params = new URLSearchParams(props.route?.split('?')[1])
  const id = Number(params.get('detectionId'))
  return params.get('tab') !== 'ledger' && Number.isSafeInteger(id) && id > 0 ? id : null
})
const suggestedDetection = computed(() => linkedDetection.value || overview.value?.stats?.latest_pending_id)

async function showPendingImage() {
  const id = suggestedDetection.value
  if (!id || tab.value !== 'diagnose' || main.value || imageLoading.value || busy.value) return
  const version = ++imageRequest
  imageLoading.value = true
  imageError.value = ''
  try {
    const detail = await getPestDetail(id)
    if (version !== imageRequest || main.value) return
    if (props.fieldId && detail.detection.fieldId !== props.fieldId) {
      imageError.value = '这张照片不属于当前地块，请核对地块。'
      return
    }
    main.value = detail
  } catch (error) {
    if (version === imageRequest) imageError.value = pestError(error, '病斑照片暂时无法读取')
  } finally {
    if (version === imageRequest) imageLoading.value = false
  }
}

function resetImageRequest() {
  imageRequest++
  imageLoading.value = false
  imageError.value = ''
}

const filter = reactive({ fieldId: props.fieldId, pestName: undefined, pestType: undefined, source: undefined,
  handlingStatus: undefined, expertStatus: undefined })
const dates = ref(null)
const page = ref(1)
const entries = ref([])
const total = ref(0)
const ledgerBusy = ref(false)
const ledgerError = ref('')
const detailOpen = ref(false)
const drawer = ref(null)
const detailLoading = ref(false)
const detailError = ref('')
const chosenId = ref(null)
const reviewTarget = ref(null)
const reviewOpen = ref(false)
const review = reactive({ status: 'agreed', severity: '', pestName: '', advice: '' })
const treatTarget = ref(null)
const treatOpen = ref(false)
const saving = ref(false)
const removing = ref(false)
const formError = ref('')
let overviewRequest = 0, pageRequest = 0, detailRequest = 0

const filters = [
  { key: 'pestName', label: '病虫害', options: computed(() => (catalog.value?.labels || []).map(label => [label.name, label.name])) },
  { key: 'pestType', label: '类别', options: Object.entries(pestTypes) },
  { key: 'source', label: '来源', options: Object.entries(pestSources) },
  { key: 'handlingStatus', label: '处置状态', options: Object.entries(handlingStatuses) },
  { key: 'expertStatus', label: '专家复核', options: Object.entries(expertStatuses) },
]
const diagnoses = row => (row.expertBoxes ?? row.detections ?? []).filter(box => box?.name)
const sprayPrescription = computed(() => sprayLinkFor(drawer.value?.detection))
function sprayLinkFor(row) {
  if(!row?.fieldId || row.expertStatus==='rejected' || !writable.value)return undefined
  const names = row.expertPestName ? [row.expertPestName] : diagnoses(row)
    .sort((a,b)=>(b.confidence??-1)-(a.confidence??-1)).map(box=>box.name)
  const code = names.map(name=>Object.entries(pestNames).find(([key,label])=>key===name || label===name)?.[0]).find(Boolean)
  return code ? operationsLink(row.fieldId,{mapType:'spray',targetPestCode:code,create:1,...(row.simulated ? {includeSimulated:1} : {})}) : undefined
}
const highestConfidence = row => {
  const values = diagnoses(row).map(box => box.confidence).filter(Number.isFinite)
  return values.length ? percent(Math.max(...values)) : '—'
}
const sampleCards = computed(() => (catalog.value?.demoSamples || []).map(sample => ({
  ...sample, label: catalog.value.labels.find(label => label.name === sample.name),
})))
const quickSamples = computed(() => {
  const samples = sampleCards.value
  const preferred = ['叶斑病','锈病','蚜虫','红蜘蛛'].map(name => samples.find(item => item.name === name)).filter(Boolean)
  return [...new Set([...preferred, ...samples])].slice(0, 4)
})
const risk = computed(() => overview.value?.risk)
const structure = computed(() => {
  if (!overview.value) return null
  const { distribution } = overview.value
  const disease = distribution.find(item => item.pest_type === 'disease')?.count ?? 0
  const insect = distribution.find(item => item.pest_type === 'insect')?.count ?? 0
  return disease + insect ? { disease, insect, share: disease / (disease + insect) } : null
})
const fileSize = computed(() => {
  const bytes = file.value.size
  return bytes >= 1024 ** 2 ? (bytes / 1024 ** 2).toFixed(1) + ' MB' : (bytes / 1024).toFixed(1) + ' KB'
})
const detailMap = computed(() => {
  const record = drawer.value?.detection
  return Number.isFinite(record?.locationLat) && Number.isFinite(record?.locationLng)
    ? pestMapLink(record.fieldId) : null
})
const toast = (type, message) => ElMessage({ type, message, offset: 90, customClass: 'pest-toast' })
const riskReadings = computed(() => [
  [risk.value?.temperatureC, '°C'], [risk.value?.humidityPct, '% RH'], [risk.value?.leafWetnessPct, '% 叶湿'],
].filter(([value]) => Number.isFinite(value)).map(([value, unit]) => value.toFixed(1) + unit).join(' · '))
const sprayWindow = computed(() => overview.value?.sprayWindow)
const pendingRisk = computed(() => overview.value?.stats?.pending_count ?? 0)
const priorityCount = computed(() => overview.value?.stats?.unreviewed_high_priority_count ?? 0)
const planLink = computed(() => {
  const rx = overview.value?.stats?.latest_auto_prescription_id
  return props.fieldId && rx ? '#/operations?tab=studio&fieldId=' + props.fieldId + '&prescriptionId=' + rx : null
})
const pestSituation = computed(() => {
  if (!overview.value) return overviewError.value ? '植保态势暂不可用' : '正在汇总植保态势…'
  const name = overview.value.stats?.latest_pending_name
  if (pendingRisk.value && name) {
    const advice = sprayWindow.value?.status === 'avoid' ? '当前暂缓施药'
      : planLink.value ? '管家已备好防控方案' : '建议优先复核'
    return '检出「' + name + '」（' + pendingRisk.value + ' 处）· ' + advice
  }
  if (sprayWindow.value?.status === 'avoid') return pendingRisk.value
    ? `有 ${pendingRisk.value} 处病虫风险待处置 · 当前暂缓施药`
    : '当前适药窗口受限，建议先复核再作业'
  if (pendingRisk.value) return `有 ${pendingRisk.value} 处病虫风险待处置，建议优先复核`
  return sprayWindow.value?.status === 'potential'
    ? '当前田间植保态势平稳 · 适药窗口良好'
    : '当前暂无待处置风险 · 适药窗口待核实'
})
const situationNotes = computed(() => [
  risk.value?.tips?.[0] || riskReadings.value,
  sprayWindow.value?.reasons?.[0],
].filter(Boolean).join(' · '))

async function loadCatalog() {
  catalogError.value = ''
  try { catalog.value = await getPestCatalog() }
  catch (error) { catalogError.value = pestError(error, '无法读取模型与样本目录') }
}
function showModel() {
  modelOpen.value = true
  loadCatalog()
}

async function loadOverview() {
  const version = ++overviewRequest
  overviewError.value = ''
  try {
    const response = await getPestOverview(props.fieldId)
    if (version !== overviewRequest) return
    overview.value = response
    await showPendingImage()
  } catch (error) {
    if (version === overviewRequest) overviewError.value = pestError(error, '概览暂不可用')
  }
}

async function loadLedger() {
  const version = ++pageRequest
  ledgerError.value = ''
  ledgerBusy.value = true
  const [start, end] = dates.value || []
  try {
    const result = await getPestDetections({
      ...filter, page: page.value - 1, size: 10,
      start: start ? start + 'T00:00:00+08:00' : undefined,
      end: end ? end + 'T23:59:59.999999+08:00' : undefined,
    })
    if (version === pageRequest) {
      entries.value = result.content
      total.value = result.totalElements
      if (page.value > 1 && !entries.value.length) page.value = Math.max(1, Math.ceil(total.value / 10))
    }
  } catch (error) {
    if (version === pageRequest) ledgerError.value = pestError(error, '台账加载失败')
  } finally {
    if (version === pageRequest) ledgerBusy.value = false
  }
}
function filterChanged() {
  if (page.value !== 1) page.value = 1
  else loadLedger()
}
function resetFilters() {
  filter.fieldId = props.fieldId
  for (const { key } of filters) filter[key] = undefined
  dates.value = null
  page.value = 1
}

function releasePreview() {
  if (preview.value) URL.revokeObjectURL(preview.value)
  preview.value = null
}
function clearImage() {
  releasePreview()
  uploader.value?.clearFiles()
  file.value = null
  location.value = null
  scanError.value = ''
}
function chooseImage(upload) {
  const raw = upload.raw
  scanError.value = ''
  const video = mode.value === 'video'
  const format = video ? /\.(mp4|mov|webm)$/i : /\.(jpe?g|png|webp)$/i
  if (!raw || !format.test(raw.name)) {
    scanError.value = video ? '请选择 MP4、MOV 或 WebM 视频' : '请选择 JPG、PNG 或 WEBP 图片'
    return
  }
  if (raw.size > (video ? 50 : 100) * 1024 * 1024) {
    scanError.value = video ? '视频须在 50 MB 以内' : '图片须在 100 MB 以内'
    return
  }
  releasePreview()
  file.value = raw
  preview.value = URL.createObjectURL(raw)
}

function pickLocation(point) {
  const polygon = fieldsForMap.value[0]?.geometry
  if (!inField([point.lng, point.lat], polygon)) {
    toast('warning', '请在所选地块边界内标记')
    return
  }
  location.value = { lat: point.lat, lng: point.lng }
}

async function runScan(key) {
  if (busy.value || !scanField.value || (key === 'upload' && !file.value)) return
  const fieldId=scanField.value
  resetImageRequest()
  const version = imageRequest
  busy.value = key
  scanError.value = ''
  try {
    const record = key === 'upload' ? await scanPestImage(fieldId, file.value, location.value, slicingMode.value, mode.value === 'video')
      : key === 'snapshot' ? await scanPestSnapshot({ fieldId, deviceId: device.value })
      : await scanPestSample({ fieldId, demoSample: key, placeOnField: placingSample.value })
    if (scanField.value!==fieldId || version !== imageRequest) return
    main.value = { detection: record }
    if (linkedDetection.value) replaceHashParams({detectionId:null})
    try {
      const detail=await getPestDetail(record.id)
      if (scanField.value===fieldId && version === imageRequest) main.value=detail
    } catch (error) {
      if (scanField.value===fieldId) scanError.value = pestError(error, '记录已保存，详细处方暂不可用')
    }
    await refreshLists()
  } catch (error) { if (scanField.value===fieldId) scanError.value = pestError(error, '识别失败，请重试') }
  finally { busy.value = ''; showPendingImage() }
}

async function focusSection(kind) {
  focusTarget = kind
  if (kind === 'samples') samplesOpen.value = true
  tab.value = 'diagnose'
  await nextTick()
  focusSampling()
}
function heroAction(action) {
  if (action === 'model') showModel()
  if (action === 'map') window.location.hash = pestMapLink(props.fieldId || scanField.value)
  if (action === 'clean') removeRecord()
}
function focusSampling() {
  if (!focusTarget || tab.value !== 'diagnose') return
  const section = focusTarget === 'samples' ? sampleArea.value : uploadArea.value
  if (!section) return
  focusTarget = null
  section.scrollIntoView({ block: 'nearest' })
  section.focus({ preventScroll: true })
}

async function loadDetail(id) {
  const version = ++detailRequest
  chosenId.value = id
  detailOpen.value = true
  detailLoading.value = true
  detailError.value = ''
  drawer.value = null
  try {
    const response = await getPestDetail(id)
    if (version === detailRequest) drawer.value = response
  } catch (error) {
    if (version === detailRequest) detailError.value = pestError(error, '诊断详情暂不可用')
  } finally { if (version === detailRequest) detailLoading.value = false }
}

function showDetails(id) {
  if (tab.value === 'ledger') replaceHashParams({tab:'ledger',detectionId:id,fieldId:props.fieldId})
  else loadDetail(id)
}
function closeDetail() {
  detailOpen.value = false
  detailRequest++
  const params = new URLSearchParams(props.route?.split('?')[1])
  if (params.get('tab') === 'ledger' && params.has('detectionId')) replaceHashParams({detectionId:null})
}

function ask(record, weather) {
  const field = props.fieldChoices.find(field => field.id === record.fieldId) ?? { id: record.fieldId, name: fieldName(record.fieldId) }
  const names = record.expertPestName || [...new Set(diagnoses(record).map(box => box.name))].join('、')
  const observation = record.expertStatus === 'rejected' ? '专家已判为误报'
    : !names ? 'AI 未检出目标' : (record.expertPestName ? '经专家改判为' : '检出') + names + '（' + severity[record.severity] + '）'
  const windowInfo = weather ?? (record.fieldId === props.fieldId ? sprayWindow.value : null)
  const request = names && record.expertStatus !== 'rejected'
    ? '请结合当前生育期与气象窗口给出防治建议，核对登记标签。若需要防治或提前备单，请直接起草一份变量施药处方卡供我确认。窗口受限时请说明暂缓施药的原因。'
    : '请给出复查要点与后续取样建议。'
  emit('copilot', { field, prompt: '当前地块' + (record.simulated ? '的演示样本' : '') + observation
    + '。当前适药窗口为' + sprayText(windowInfo) + '。' + request })
}
function startReview(record, edit = false) {
  reviewTarget.value = record
  expertBoxes.value = undefined
  annotating.value = edit === true
  formError.value = ''
  Object.assign(review, { status: record.expertStatus === 'unreviewed' ? 'agreed' : record.expertStatus,
    severity: record.severity, pestName: record.expertPestName || '', advice: record.expertAdvice || '' })
  reviewOpen.value = true
}
async function submitReview() {
  if (saving.value) return
  saving.value = true
  formError.value = ''
  try {
    const conclusion = review.status
    const result = await reviewPest(reviewTarget.value.id, { ...review, status: conclusion,
      severity: review.severity === 'auto' ? null : review.severity,
      pestName: conclusion === 'revised' ? review.pestName || null : null, expertBoxes: expertBoxes.value })
    reviewOpen.value = false
    toast('success', '复核结果已保存')
    await refreshRecord(result)
  } catch (error) { formError.value = pestError(error, '复核保存失败') }
  finally { saving.value = false }
}
const sprayDefaults = computed(() => {
  const detail = treatTarget.value
  if (!detail) return undefined
  const corrected = detail.detection.expertPestName
  const names = corrected || [...new Set(diagnoses(detail.detection).map(box => box.name))].join('、')
  const reference = detail.advice?.filter(item => !corrected || item.name === corrected)
    .map(item => item.pesticideReference).join('、')
  return { eventType: 'spray', eventDate: new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date()),
    operator: auth.user?.username, remark: (detail.detection.simulated ? '演示记录 · ' : '') +
      names + (reference ? '。药剂参考：' + reference + '。请补记实际施用药剂。' : '。请填写实际施用药剂。') }
})
function startTreat(detail) {
  treatTarget.value = detail
  formError.value = ''
  treatOpen.value = true
}
async function submitTreatment(event) {
  if (saving.value) return
  saving.value = true
  formError.value = ''
  try {
    const result = await treatPest(treatTarget.value.detection.id, event)
    treatOpen.value = false
    toast('success', '已记入打药农事并结案')
    await refreshRecord(result)
  } catch (error) { formError.value = pestError(error, '施药记录保存失败') }
  finally { saving.value = false }
}
function refreshAgentContext(action) {
  if (!['PEST_REVIEW','PRESCRIPTION_DRAFT'].includes(action?.actionType)) return
  const id=main.value?.detection?.id
  return Promise.all([
    loadOverview(), loadLedger(), loadQueue(),
    detailOpen.value && chosenId.value && loadDetail(chosenId.value),
    id && getPestDetail(id).then(detail=>{
      if (main.value?.detection?.id===id) main.value=detail
    }).catch(()=>{}),
  ])
}
defineExpose({refreshAgentContext})
async function refreshRecord(record) {
  if (main.value?.detection.id === record.id) main.value = { ...main.value, detection: record }
  if (drawer.value?.detection.id === record.id) drawer.value = { ...drawer.value, detection: record }
  await Promise.all([
    refreshLists(),
    main.value?.detection.id === record.id && getPestDetail(record.id).then(detail => {
      if (main.value?.detection.id === record.id) main.value = detail
    }).catch(() => {}),
    detailOpen.value && chosenId.value === record.id && loadDetail(record.id),
  ])
}
function refreshLists() { return Promise.all([loadOverview(), tab.value === 'ledger' && loadLedger(), tab.value === 'queue' && loadQueue()]) }
async function removeRecord(row) {
  if (removing.value) return
  const fieldId = props.fieldId
  const scope = fieldId ? fieldName(fieldId) : '全部可见地块'
  const message = !row ? '清理' + scope + '的演示识别及其预警流水？'
    : row.simulated ? '删除这条演示识别及其预警流水？' : '确认永久删除这条实拍识别记录、原图及关联预警流水？此操作不可恢复'
  removing.value = true
  try {
    try {
      await ElMessageBox.confirm(message, row ? '删除识别记录' : '清理演示数据', {
        type: row && !row.simulated ? 'error' : 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消',
        customClass: row && !row.simulated ? 'pest-delete-confirm' : undefined,
      })
    } catch { return }
    if (row) await deletePest(row.id)
    else await clearPestSamples(fieldId)
    const removed = record => record && (row ? record.id === row.id : record.simulated && (!fieldId || record.fieldId === fieldId))
    if (removed(main.value?.detection)) main.value = null
    if (removed(drawer.value?.detection)) closeDetail()
    toast('success', row ? '识别记录已删除' : '演示数据已清理')
    await refreshLists()
  } catch (error) { toast('error', pestError(error, '删除失败')) }
  finally { removing.value = false }
}
watch(() => props.fieldId, id => {
  scanField.value = id
  resetImageRequest()
  main.value = null
  scanError.value = ''
  filter.fieldId = id
  overview.value = null
  loadOverview()
  if (tab.value === 'queue') loadQueue()
})
watch(() => props.fieldChoices, choices => {
  if (!scanField.value && choices.length === 1) scanField.value = choices[0].id
}, { immediate: true })
watch(mode, clearImage)
watch(scanField, () => { location.value = null })
watch([scanField, writable], async ([field, write], _, onCleanup) => {
  devices.value = []
  device.value = null
  let latest = true
  onCleanup(() => { latest = false })
  if (!field || !write) return
  try {
    const response = await getDevices({ fieldId: field, online: true, page: 0, size: 100 })
    if (!latest) return
    devices.value = (response.content ?? []).filter(item => item.online && Number(item.fieldId) === field &&
      (['insect_lamp', 'insect_trap', 'insect_light', 'spore_trap', 'camera', 'field_camera'].includes(item.deviceType)))
    device.value = devices.value[0]?.id ?? null
  } catch { /* Accounts can have scan permissions without device-list access. */ }
}, { immediate: true })
watch([filter, dates], () => { if (tab.value === 'ledger') filterChanged() })
watch(page, loadLedger)
watch(tab, value => {
  if (value === 'ledger') filterChanged()
  else if (value === 'queue') loadQueue()
  else showPendingImage()
})
watch(() => props.route, route => {
  const params = new URLSearchParams(route?.split('?')[1])
  if (params.get('capture') === '1' && params.has('lat') && params.has('lng')) {
    const lat = Number(params.get('lat')), lng = Number(params.get('lng'))
    const field = Number(params.get('fieldId'))
    if (field > 0 && Math.abs(lat) <= 90 && Math.abs(lng) <= 180) {
      scanField.value = field
      nextTick(() => {
        location.value = { lat, lng }
        advancedOpen.value = true
        pickOpen.value = true
        focusSection('upload')
      })
    }
  }
  const id = Number(params.get('detectionId'))
  if (params.get('tab') === 'ledger') {
    tab.value = 'ledger'
    if (Number.isSafeInteger(id) && id > 0) loadDetail(id)
    else if (detailOpen.value) closeDetail()
    return
  }
  if (detailOpen.value) closeDetail()
  if (linkedDetection.value) {
    tab.value = 'diagnose'
    resetImageRequest()
    main.value = null
    showPendingImage()
  }
}, { immediate: true })
onMounted(() => {
  loadCatalog()
  loadOverview()
  catalogRefresh = window.setInterval(() => { if (!document.hidden) loadCatalog() }, 30000)
})
onBeforeUnmount(() => { resetImageRequest(); clearInterval(catalogRefresh); releasePreview(); queueVersion++; overviewRequest++; pageRequest++; detailRequest++ })
</script>

<template>
  <main class="pest-workbench">
    <header class="bp-page-bar">
      <div><h1>病虫害防控</h1><p>上传照片，看看是什么病虫、该怎么防治。</p></div>
      <div class="pest-actions">
        <el-button v-if="writable" class="bp-page-action is-primary" :icon="UploadFilled" @click="focusSection('upload')">上传图片识别</el-button>
        <el-button v-if="writable" class="bp-page-action is-simulation" :icon="Grid" @click="focusSection('samples')">体验标准样本</el-button>
        <ElDropdown trigger="click" @command="heroAction">
          <el-button class="bp-page-action">更多操作 <ArrowDown aria-hidden="true" /></el-button>
          <template #dropdown><ElDropdownMenu>
            <ElDropdownItem command="model" :icon="Cpu">模型与训练中心</ElDropdownItem>
            <ElDropdownItem command="map" :icon="Position">地图查看落点</ElDropdownItem>
            <ElDropdownItem v-if="admin" command="clean" :icon="Delete" divided>清理演示数据</ElDropdownItem>
          </ElDropdownMenu></template>
        </ElDropdown>
      </div>
    </header>

    <section class="bp-decision-hero pest-situation" :data-tone="pendingRisk || sprayWindow?.status==='avoid' ? 'warn' : 'normal'"
      aria-labelledby="pest-situation-title">
      <div>
        <h2 id="pest-situation-title">{{ pestSituation }}</h2>
        <a v-if="planLink" class="pest-plan-link" :href="planLink">
          <span aria-hidden="true">🤖</span> 管家已自动生成变量施药预案 · 查看处方 →
        </a>
        <p v-if="situationNotes">{{ situationNotes }}</p>
      </div>
      <div class="bp-hero-chips" aria-label="植保态势指标">
        <span class="bp-hero-chip">近 7 日检出 <strong>{{ overview?.stats.detected_last_7_days ?? '—' }}</strong> 条
          <span v-if="structure" class="pest-structure-bar" role="img" :style="{ '--disease-share': structure.share * 100 + '%' }"
            :aria-label="`病害 ${structure.disease} · 虫害 ${structure.insect}`"
            :title="`病害 ${structure.disease} · 虫害 ${structure.insect}`"><span /></span>
        </span>
        <button type="button" class="bp-hero-chip" @click="tab='queue'">待处置风险 <strong>{{ overview ? pendingRisk : '—' }}</strong>
          <small v-if="priorityCount" class="pest-queue-count">优先复核 {{ priorityCount }}</small>
        </button>
        <span class="bp-hero-chip" :data-weather="sprayWindow?.status">适药窗口 · {{ sprayText(sprayWindow) }}</span>
      </div>
    </section>
    <p v-if="overviewError" class="pest-warning" role="alert">{{ overviewError }} <el-button link @click="loadOverview">重试</el-button></p>

    <div class="pest-tabs" role="group" aria-label="植保工作台视图">
      <button type="button" :aria-pressed="tab === 'diagnose'" @click="tab = 'diagnose'"><FirstAidKit />AI 智能问诊台</button>
      <button type="button" :aria-pressed="tab === 'queue'" @click="tab = 'queue'"><Clock />优先复核队列 <span v-if="overview?.stats.unreviewed_high_priority_count" class="pest-queue-count">{{ overview.stats.unreviewed_high_priority_count }}</span></button>
      <button type="button" :aria-pressed="tab === 'ledger'" @click="tab = 'ledger'"><DataAnalysis />监测趋势与台账</button>
    </div>

    <Transition name="pest-fade" mode="out-in" @after-enter="focusSampling">
      <div v-if="tab === 'diagnose'" class="pest-diagnose" key="diagnose">
        <aside class="pest-card pest-sampling" aria-label="智能采样">
          <section ref="uploadArea" tabindex="-1">
            <div class="pest-sampling-title"><h2>智能采样</h2>
              <el-button v-if="catalog" class="pest-model-badge" :data-ready="catalog.ready" @click="showModel"
                :title="catalog.ready ? [catalog.metrics?.modelArch, Number.isFinite(catalog.metrics?.mAP50) ? 'mAP50 '+percent(catalog.metrics.mAP50) : null].filter(Boolean).join(' · ') : '查看模型状态与训练配置'">
                <span class="pest-model-dot" aria-hidden="true"></span>{{ catalog.ready ? 'AI 识别就绪' : '模型待配置' }}
              </el-button>
            </div>
            <p class="pest-muted">{{ scanField ? '采样地块 · '+fieldName(scanField) : '请先在顶栏选择采样地块' }}</p>
            <div v-if="writable" class="pest-actions pest-capture-modes">
              <el-button :aria-pressed="mode === 'image'" :disabled="!!busy" @click="mode = 'image'">单图识别</el-button>
              <el-button :aria-pressed="mode === 'video'" :disabled="!!busy" @click="mode = 'video'">短视频巡田</el-button>
            </div>
            <el-upload v-if="writable" ref="uploader" class="pest-upload" drag :auto-upload="false" :show-file-list="false"
              :accept="accept" :on-change="chooseImage" :disabled="!!busy">
              <video v-if="preview && mode === 'video'" :src="preview" muted preload="metadata" aria-label="待分析视频预览" />
              <img v-else-if="preview" :src="preview" alt="待识别图片预览" />
              <UploadFilled v-else aria-hidden="true" />
              <strong>{{ file ? (mode === 'video' ? '点击更换视频' : '点击更换图片') : '拖拽文件到此处，或点击选择' }}</strong>
              <small v-if="!file">{{ mode === 'video' ? 'MP4、MOV、WebM · 最多 50 MB' : 'JPG、PNG、WEBP' }}</small>
            </el-upload>
            <Transition name="pest-fade">
              <div v-if="file" class="pest-file">
                <Picture aria-hidden="true" /><div><strong :title="file.name">{{ file.name }}</strong><small>{{ fileSize }}</small></div>
                <el-button link :disabled="!!busy" @click="clearImage">清除重选</el-button>
              </div>
            </Transition>
            <p v-if="file && catalog && !catalog.ready" class="pest-warning pest-upload-guide">
              当前尚未挂载微调权重。<el-button link @click="showModel">查看 RTX 3050 训练步骤</el-button>
              或 <el-button link @click="focusSection('samples')">体验标准样本</el-button>
            </p>
            <el-button v-if="writable" type="primary" class="pest-upload-submit" :icon="Position" :loading="busy === 'upload'"
              :disabled="!file || !scanField || !!busy" @click="runScan('upload')">{{ mode === 'video' ? '开始视频巡田' : '开始图片识别' }}</el-button>
            <p v-else class="pest-muted">当前账户可查看识别记录。</p>
            <details v-if="writable" class="pest-advanced-details" :open="advancedOpen" @toggle="advancedOpen=$event.currentTarget.open">
              <summary>高级采样设置 · 精检策略与定位
                <small v-if="devices.length" class="pest-badge">{{ devices.length }} 台设备可抓拍</small>
              </summary>
              <div class="pest-advanced-content">
                <label v-if="mode === 'image'" class="pest-strategy">
                  <span>精检策略</span>
                  <el-select v-model="slicingMode" aria-label="精检策略" :disabled="!!busy">
                    <el-option label="自适应局部精检" value="adaptive" /><el-option label="固定 SAHI" value="fixed_sahi" />
                    <el-option label="普通全图" value="standard" />
                  </el-select>
                </label>
                <div class="pest-location">
                  <el-button link :icon="Aim" :disabled="!scanField || !!busy" :aria-expanded="pickOpen"
                    @click="pickOpen = !pickOpen">发病位置标记</el-button>
                  <small>{{ location ? location.lat.toFixed(5) + ', ' + location.lng.toFixed(5) : '不标记位置' }}</small>
                </div>
                <div v-if="advancedOpen && pickOpen && scanField" class="pest-picker">
                  <DeviceLocationMap v-if="fieldsForMap.length" :key="scanField" :fields="fieldsForMap" :devices="[]"
                    :pickable="!busy" :picked-location="location" @pick="pickLocation" />
                  <p v-else>所选地块当前没有可用边界。</p>
                  <p>点击地块内的真实发病点。照片含 GPS 时优先采用照片位置。</p>
                  <el-button v-if="location" link :disabled="!!busy" @click="location = null">清除位置</el-button>
                </div>
                <div v-if="devices.length" class="pest-actions pest-snapshot-controls">
                  <el-select v-model="device" aria-label="在线抓拍设备" :disabled="!!busy">
                    <el-option v-for="item in devices" :key="item.id" :value="item.id" :label="item.deviceName || item.name" />
                  </el-select>
                  <el-button :disabled="!device || !!busy" @click="runScan('snapshot')">虫情/相机即时抓拍识别</el-button>
                </div>
              </div>
            </details>
          </section>
          <section ref="sampleArea" class="pest-samples" tabindex="-1">
            <h2><button type="button" class="pest-sample-toggle" :aria-expanded="samplesOpen"
              aria-controls="pest-sample-content" @click="samplesOpen=!samplesOpen">花生 8 大病虫害标准样本 <ArrowDown aria-hidden="true" /></button></h2>
            <Transition name="pest-fade">
              <div v-if="samplesOpen" id="pest-sample-content">
                <p v-if="catalogError" class="pest-warning" role="alert">{{ catalogError }} <el-button link @click="loadCatalog">重试</el-button></p>
                <el-checkbox v-if="writable" v-model="placingSample" :disabled="!!busy">在地块内添加模拟落点</el-checkbox>
                <div class="pest-sample-grid">
                  <button v-for="sample in sampleCards" :key="sample.key" type="button" :data-kind="sample.label?.type"
                    :disabled="!writable || !scanField || !!busy" @click="runScan(sample.key)">
                    <component :is="sample.label?.type === 'insect' ? Aim : FirstAidKit" aria-hidden="true" />
                    <span><strong>{{ sample.name }}</strong><small>{{ pestTypes[sample.label?.type] }}</small></span>
                    <ArrowRight aria-hidden="true" />
                  </button>
                </div>
              </div>
            </Transition>
          </section>
        </aside>
        <section class="pest-card pest-diagnosis">
          <p v-if="scanError" class="pest-warning" role="alert">{{ scanError }}</p>
          <p v-if="busy" class="pest-muted" role="status">正在识别影像并生成诊断…</p>
          <PestInspector v-if="main" :detail="main" :writable="writable" :spray-link="sprayLinkFor(main.detection)"
            @ask="ask" @review="startReview" @treat="startTreat" @detail="showDetails" />
          <p v-else-if="imageLoading || (!overview && !overviewError && !busy)" class="pest-muted" role="status">正在读取病斑影像…</p>
          <p v-else-if="imageError" class="pest-warning" role="alert">
            {{ imageError }} <el-button link @click="showPendingImage">重新加载</el-button>
          </p>
          <div v-else class="pest-empty">
            <div><Picture aria-hidden="true" /></div><h2>影像检视</h2>
            <p>上传田间照片或选择标准样本，查看目标画框、置信度与防治建议。</p>
            <section v-if="writable && scanField && quickSamples.length" class="pest-quick-samples" aria-label="快速体验标准样本">
              <button v-for="sample in quickSamples" :key="sample.key" type="button" :disabled="!!busy" @click="runScan(sample.key)">
                {{ busy === sample.key ? '识别中…' : sample.name }}
              </button>
            </section>
          </div>
        </section>
      </div>
      <section v-else-if="tab === 'queue'" v-loading="queueBusy" class="pest-card pest-queue" key="queue">
        <header class="pest-section-head"><h2>优先复核队列</h2><el-button @click="loadQueue">刷新队列</el-button></header>
        <p v-if="queueError" class="pest-warning" role="alert">{{ queueError }}</p>
        <p v-else-if="!queueBusy && !queue.length" class="pest-muted">这块田没有待复核的照片。</p>
        <div v-else class="pest-queue-grid">
          <article v-for="entry in queue" :key="entry.id" class="pest-queue-item">
            <PestPhoto :path="entry.imageUrl" />
            <div><div class="pest-section-head"><strong>{{ fieldName(entry.fieldId) }}</strong><b>{{ entry.priorityScore }} 分</b></div>
              <p class="pest-muted">{{ pestSources[entry.source] }} · {{ pestTime(entry.createdAt) }}</p>
              <div class="pest-actions"><span v-for="reason in entry.priorityReasons" :key="reason" class="pest-badge" :data-conflict="reason.includes('冲突')">{{ reason }}</span>
                <span v-if="entry.similarCount" class="pest-badge is-simulated">已折叠 {{ entry.similarCount }} 张相似连拍</span></div>
              <div class="pest-actions pest-closure">
                <template v-if="writable">
                  <el-button v-for="[status,label] in [['agreed','同意 AI 结论'],['rejected','误报忽略']]" :key="status"
                    :type="status==='agreed'?'primary':'danger'" :plain="status==='rejected'" :disabled="!!quickReviewing"
                    :loading="quickReviewing?.id===entry.id && quickReviewing.status===status" @click="quickReview(entry,status)">{{ label }}</el-button>
                  <el-button :disabled="!!quickReviewing" @click="reviewFromQueue(entry)">精修框并复核</el-button>
                </template>
                <el-button @click="showDetails(entry.id)">诊断详情</el-button>
              </div>
            </div>
          </article>
        </div>
      </section>
      <section v-else class="pest-card pest-ledger" key="ledger">
        <PestMonitoringTrend :trend="overview?.monitoringTrend" />
        <header class="pest-section-head"><div><h2>预警台账</h2><p>共 {{ total }} 条识别记录</p></div>
          <el-button :icon="RefreshLeft" @click="resetFilters">重置筛选</el-button></header>
        <div class="pest-filters">
          <label v-for="item in filters" :key="item.key">{{ item.label }}
            <el-select v-model="filter[item.key]" :aria-label="'筛选' + item.label" clearable filterable :placeholder="'全部' + item.label">
              <el-option v-for="[value, label] in (item.options.value ?? item.options)" :key="value" :label="label" :value="value" />
            </el-select>
          </label>
          <label class="pest-date-filter">识别日期
            <el-date-picker v-model="dates" type="daterange" value-format="YYYY-MM-DD" start-placeholder="开始日期" end-placeholder="结束日期" />
          </label>
        </div>
        <p v-if="ledgerError" class="pest-warning" role="alert">{{ ledgerError }} <el-button link @click="loadLedger">重试</el-button></p>
        <div class="pest-ledger-scroll">
        <el-table v-loading="ledgerBusy" :data="entries" row-key="id" empty-text="当前筛选范围没有识别记录">
          <el-table-column label="影像与检出" min-width="176">
            <template #default="{ row }"><div class="pest-table-image">
              <PestPhoto :path="row.imageUrl" /><div>
                <div class="pest-actions">
                  <template v-if="row.expertPestName"><strong>{{ row.expertPestName }}</strong><span class="pest-badge is-revised">人工改判</span></template>
                  <template v-else>
                    <span v-for="name in new Set(diagnoses(row).map(box => box.name))" :key="name" class="pest-badge">{{ name }}</span>
                    <span v-if="!diagnoses(row).length">未检出</span>
                  </template>
                  <span v-if="row.expertStatus === 'rejected'" class="pest-badge is-ignored">误报已忽略</span>
                </div>
                <div class="pest-confidence">
                  <small :title="'最高置信度 · '+pestSources[row.source]">{{ highestConfidence(row) }}</small>
                  <span v-if="row.simulated" class="pest-badge is-simulated">演示样本</span>
                </div>
              </div>
            </div></template>
          </el-table-column>
          <el-table-column label="地块与坐标" min-width="100"><template #default="{ row }">
            <strong>{{ fieldName(row.fieldId) }}</strong><small>{{ locationSources[row.locationSource] || '未标记位置' }}</small>
          </template></el-table-column>
          <el-table-column label="识别时间" min-width="137"><template #default="{ row }">
            <time class="pest-time" :datetime="row.createdAt" :title="pestTime(row.createdAt)">{{ row.createdAt ? tableTime(row.createdAt) : '未知时间' }}</time>
          </template></el-table-column>
          <el-table-column label="等级与预警" min-width="92"><template #default="{ row }">
            <span class="pest-badge" :data-severity="row.severity">{{ severity[row.severity] }}</span>
            <span>{{ row.alertSent ? '已预警' : '已记录' }}</span>
          </template></el-table-column>
          <el-table-column label="处置与复核" min-width="104"><template #default="{ row }">
            <strong>{{ handlingStatuses[row.handlingStatus] }}</strong><small>{{ expertStatuses[row.expertStatus] }}</small>
          </template></el-table-column>
          <el-table-column label="操作" min-width="194"><template #default="{ row }"><div class="pest-actions pest-ledger-actions">
            <el-button link type="primary" @click="showDetails(row.id)">诊断详情</el-button>
            <el-button v-if="writable" link @click="startReview(row)">专家复核</el-button>
            <el-button v-if="admin" link type="danger" :disabled="removing" @click="removeRecord(row)">删除</el-button>
          </div></template></el-table-column>
        </el-table>
        </div>
        <el-pagination v-if="total > 10" v-model:current-page="page" :page-size="10" :total="total" layout="prev, pager, next" />
      </section>
    </Transition>

    <el-drawer :model-value="detailOpen" @update:model-value="value => { if (!value) closeDetail() }"
      title="诊断详情与专家复核" size="min(760px, 100vw)" append-to-body class="pest-drawer">
      <template v-if="sprayPrescription" #footer>
        <el-button tag="a" :href="sprayPrescription" type="primary" :icon="Aim">一键生成施药处方</el-button>
      </template>
      <template #header="{ titleId }">
        <div class="pest-detail-heading">
          <h2 :id="titleId">诊断详情与专家复核</h2>
          <div v-if="drawer" class="pest-detail-meta">
            <span><strong>{{ fieldName(drawer.detection.fieldId) }}</strong></span>
            <span>{{ pestSources[drawer.detection.source] }}</span>
            <time :datetime="drawer.detection.createdAt">{{ pestTime(drawer.detection.createdAt) }}</time>
            <a v-if="detailMap" :href="detailMap"><Position aria-hidden="true" />地图查看落点</a>
            <el-button v-if="admin" link type="danger" :icon="Delete" :disabled="removing" @click="removeRecord(drawer.detection)">删除</el-button>
          </div>
        </div>
      </template>
      <p v-if="detailLoading" role="status">正在读取诊断详情…</p>
      <p v-else-if="detailError" class="pest-warning" role="alert">{{ detailError }} <el-button link @click="loadDetail(chosenId)">重试</el-button></p>
      <template v-else-if="drawer">
        <PestInspector :detail="drawer" :writable="writable" @ask="ask" @review="startReview" @treat="startTreat" @detail="showDetails" />
        <section class="pest-alert-log">
          <h2>预警去重流水</h2>
          <ul v-if="drawer.alerts.length"><li v-for="alert in drawer.alerts" :key="alert.id">
            <strong>{{ alert.message }}</strong><small>{{ pestTime(alert.created_at) }} · {{ alert.channel === 'platform' ? '平台预警' : alert.channel }}</small>
          </li></ul>
          <p v-else>已记录</p>
        </section>
      </template>
    </el-drawer>

    <el-drawer v-model="reviewOpen" title="专家复核" :size="annotating ? 'min(790px, 100vw)' : 'min(470px, 100vw)'" append-to-body class="pest-drawer"
      :close-on-click-modal="!saving" :close-on-press-escape="!saving" :show-close="!saving">
      <el-form label-position="top" :disabled="saving" @submit.prevent="submitReview">
        <el-button v-if="!annotating" @click="annotating = true">精修检测框</el-button>
        <PestBoxAnnotator v-if="annotating && reviewTarget" :key="reviewTarget.id" v-model="expertBoxes"
          :record="reviewTarget" :labels="catalog?.labels ?? categories" @negative="clearBoxes" />
        <el-form-item label="复核结论"><el-select v-model="review.status">
          <el-option v-for="status in ['agreed','revised','rejected']" :key="status" :label="expertStatuses[status]" :value="status" />
        </el-select></el-form-item>
        <el-form-item v-if="review.status === 'revised'" label="改判类别"><el-select v-model="review.pestName" filterable>
          <el-option v-for="label in (catalog?.labels ?? categories)" :key="label.name" :value="label.name" :label="label.name" />
        </el-select></el-form-item>
        <el-form-item label="严重度"><el-select v-model="review.severity">
          <el-option v-if="annotating" label="按精修框自动计算" value="auto" />
          <el-option v-for="(name, key) in severity" :key="key" :label="name" :value="key" />
        </el-select></el-form-item>
        <el-form-item label="专家防治指导意见"><el-input v-model="review.advice" type="textarea" :rows="4" /></el-form-item>
        <el-form-item label="复核人署名"><el-input :model-value="auth.user?.username || 'local'" readonly /></el-form-item>
        <p v-if="formError" class="pest-warning" role="alert">{{ formError }}</p>
        <el-button type="primary" native-type="submit" :loading="saving" :disabled="(review.status === 'revised' && !review.pestName && !expertBoxes?.length) || (review.status === 'rejected' && !!expertBoxes?.length)">保存复核</el-button>
      </el-form>
    </el-drawer>
    <FarmEventForm v-model="treatOpen" :defaults="sprayDefaults" :saving="saving" :error="formError" fixed-type="spray" @submit="submitTreatment" />
    <PestModelCenter v-model="modelOpen" :catalog="catalog" :catalog-error="catalogError" :admin="admin" />
  </main>
</template>
