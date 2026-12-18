<script setup>
import { useAgentSpatial } from '../stores/agentSpatial'
import ProactiveBriefingCard from '../components/ProactiveBriefingCard.vue'
import { getAgentBriefing, getAutonomyInbox } from '../api/agent'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch, watchEffect } from 'vue'
import { Aim, Box, Close, FirstAidKit, Grid, Location, MapLocation, Moon, Plus, Search, Sunny } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import maplibregl from 'maplibre-gl'
import MapboxDraw from '@mapbox/mapbox-gl-draw'
import '@mapbox/mapbox-gl-draw/dist/mapbox-gl-draw.css'
import { basemapName, imagery, labels, labelLayer, street, streetLabels } from '../api/basemap'
import { createEvent, createField, deleteEvent, deleteField, getEvents, getField, getMapMetrics, lookupRegion, searchPlaces, updateEvent, updateField } from '../api/fields'
import { getDeviceMap } from '../api/iot'
import { getPestMap, getPestSpread, getPestStress, pestError } from '../api/pest'
import { latestPrescription, levels, levelNames, palettes } from '../api/prescriptions'
import { prescriptionOverlay } from '../composables/prescriptionOverlay'
import { addPestSpread, addPestStressMarkers } from '../composables/pestRiskLayers'
import { addPestMarkers } from '../composables/pestMapMarkers'
import { useAuthStore } from '../stores/auth'
import { useScenarioStore } from '../stores/scenario'
import { useFields } from '../stores/fields'
import FarmEventForm from '../components/FarmEventForm.vue'
import FieldDetail from '../components/FieldDetail.vue'
import FieldForm from '../components/FieldForm.vue'
import FieldList from '../components/FieldList.vue'
import { isStaleSample, moistureStatusFromFc } from '../api/agronomy'
import { estimateAreaMu, outerRing, validCoordinate } from '../composables/fieldGeometry'
import { addDeviceMarkers, removeDeviceMarkers } from '../components/deviceMapMarkers'

import { addMetricScale, mapMotion, useMapPosition } from '../composables/mapNavigation'

const props = defineProps({ initialFieldId: Number, initialDeviceLayer: Boolean, initialPestLayer: Boolean, initialPestPoint: Array, dark: Boolean })
const emit = defineEmits(['toggle-theme', 'field-change', 'field-deleted', 'copilot','consult','open-agent'])
const fields = useFields()
const auth = useAuthStore()
const canWrite = computed(() => !auth.enabled || ['ADMIN', 'OPERATOR'].includes(auth.user?.role))
const canDelete = computed(() => !auth.enabled || auth.user?.role === 'ADMIN')
const canDraw = computed(() => canDelete.value && mapReady.value && !drawing.value && !fieldForm.value)
const mapElement = ref(null)
const orbDock = ref(null), orbTrigger = ref(null), listTrigger = ref(null), toolsOpen = ref(false), listOpen = ref(false)
const panelTop = ref(16), showLabels = ref(true)
const basemap = ref('satellite')
const query = ref(''), results = ref([]), searching = ref(false), searchMessage = ref('')
const center = ref(null), region = ref('')
let mapResizeObserver, regionTimer, regionRequest = 0, regionKey
const { locatePosition, positionMessage, positionPending } = useMapPosition(() => map)
const hasActiveLayers = computed(() => deviceLayer.value || pestLayer.value || prescriptionLayer.value || theme.value !== 'standard' || props.dark || !showLabels.value)
const showLegend = computed(() => theme.value !== 'standard' || showPrescription.value || deviceLayer.value || pestLayer.value)

function toggleTools() {
  const next = !toolsOpen.value
  toolsOpen.value = next
  if (next) listOpen.value = false
}
function toggleList() {
  const next = !listOpen.value
  listOpen.value = next
  if (next) toolsOpen.value = false
}
function closeTools(restoreFocus = false) {
  if (!toolsOpen.value) return
  toolsOpen.value = false
  if (restoreFocus) orbTrigger.value?.focus()
}
function closeList(restoreFocus = false) {
  if (!listOpen.value) return
  listOpen.value = false
  if (restoreFocus) listTrigger.value?.focus()
}
function closePanels() {
  closeTools()
  closeList()
}
function onSelectFromList(field) {
  closeList()
  selectField(field)
}
function dismissTools(event) {
  if ((toolsOpen.value || listOpen.value) && !orbDock.value?.contains(event.target)) closePanels()
}
function handleToolsKeydown(event) {
  if (event.key !== 'Escape' || event.defaultPrevented || event.target.closest?.('dialog[open], .el-overlay')) return
  if (drawing.value && adjusting.value) {
    event.preventDefault()
    cancelDrawing()
    return
  }
  if (toolsOpen.value) {
    event.stopPropagation()
    closeTools(true)
    return
  }
  if (listOpen.value) {
    event.stopPropagation()
    closeList(true)
    return
  }
  if (selected.value && !fieldForm.value && !eventForm.value) {
    event.stopPropagation()
    closeDetails()
  }
}
function runLocatePosition() {
  closeTools()
  locatePosition()
}

function updateCenter() {
  if (map) center.value = map.getCenter().wrap()
}

function updateRegion() {
  updateCenter()
  if (!center.value) return
  const { lng, lat } = center.value
  const key = lng.toFixed(2) + ',' + lat.toFixed(2)
  if (key === regionKey) return
  regionKey = key
  region.value = ''
  const request = ++regionRequest
  clearTimeout(regionTimer)
  regionTimer = setTimeout(async () => {
    try {
      const {data:place} = await lookupRegion(Number(lng.toFixed(2)), Number(lat.toFixed(2)))
      if (request === regionRequest) {
        region.value = place?.label || ''
      }
    } catch { /* Keep the coordinates visible when the region lookup fails. */ }
  }, 800)
}

function jumpToPlace(longitude, latitude) {
  if (!mapReady.value || !validCoordinate([longitude,latitude])) return
  results.value = []
  closeTools()
  map.flyTo({ center: [longitude, latitude], zoom: 14, duration: mapMotion() })
}

async function findPlace() {
  const value = query.value.trim()
  if (!mapReady.value || !value || searching.value) return
  searchMessage.value = ''
  results.value = []
  if (/^[\d+.,，\s-]+$/.test(value)) {
    const parts = value.split(/[,，]/).map(part => part.trim())
    const [lon, lat] = parts.map(Number)
    if (parts.length !== 2 || parts.some(part => !part) || !Number.isFinite(lon) || !Number.isFinite(lat) ||
        Math.abs(lon) > 180 || Math.abs(lat) > 85.051129) {
      searchMessage.value = '请输入有效的经度, 纬度，例如 115.61, 36.14。'
      return
    }
    jumpToPlace(lon, lat)
    return
  }
  searching.value = true
  try {
    const places = await searchPlaces(value)
    if (query.value.trim() !== value) return
    results.value = places
    if (!places.length) searchMessage.value = '未找到匹配地点，请加上省市名称或输入经纬度。'
  } catch (error) {
    if (query.value.trim()===value) searchMessage.value = error.response?.status===429
      ? '地点搜索已限流，请稍后再试。' : '地点搜索暂不可用，请稍后重试或输入经纬度。'
  } finally {
    searching.value = false
  }
}

function resetView() {
  if (!mapReady.value || !map) return
  closeTools()
  if (outerRing(selected.value?.geometry)) return locate(selected.value)
  const bounds = new maplibregl.LngLatBounds()
  for (const field of fields.mapRows) {
    for (const point of outerRing(field.geometry)??[]) bounds.extend(point)
  }
  if (bounds.isEmpty()) map.flyTo({ center: [115.6107, 36.1367], zoom: 14.8, duration: mapMotion() })
  else fitFields(bounds)
}

watch([basemap,showLabels],([mode,visible])=>{
  if(!mapReady.value) return
  const satellite=mode==='satellite'
  for(const [layer,shown] of [['imagery',satellite],['street',!satellite],['place-labels',satellite&&visible],
    ['street-labels',!satellite&&visible]]) {
    if(map.getLayer(layer)) map.setLayoutProperty(layer,'visibility',shown?'visible':'none')
  }
})
const mapReady = ref(false)
const mapFailure = ref('')
const drawing = ref(false)
const adjusting = ref(false)
const draftArea = ref(null), vertexCount = ref(0)
const keyword = ref('')
const stageFilter = ref(''), alertsOnly = ref(false)
const page = ref(0)
const selected = ref(null)
const scenarios = useScenarioStore()
const prescriptionLayer = ref(false)
const fieldPrescription = ref(null), prescriptionNotice = ref('')
let zonesOverlay
const showPrescription = computed(() => mapReady.value && prescriptionLayer.value && !drawing.value && !fieldForm.value
  && fieldPrescription.value?.fieldId===selected.value?.id && fieldPrescription.value?.zones?.features?.length)
const events = ref([])
const eventTotal = ref(0)
const eventPage = ref(0)
const eventsLoading = ref(false)
const eventLoadError = ref('')
const fieldForm = ref(false)
const editing = ref(null)
const fieldSaving = ref(false)
const fieldError = ref('')
const redrawingBoundary = ref(false)
const eventForm = ref(false)
const editingEvent = ref(null)
const eventSaving = ref(false)
const eventError = ref('')
const deviceLayer = ref(props.initialDeviceLayer)
const pestLayer = ref(props.initialPestLayer)
const spreadLayer = ref(false)
const spreadNotice = ref('')
watch(() => props.initialDeviceLayer, enabled => { deviceLayer.value = enabled })
watch(() => props.initialPestLayer, enabled => { pestLayer.value = enabled })
const openPestPopups = new Set()
let pointerOverPopup = false
function pestPopupChanged(popup, open) {
  if (open) {
    openPestPopups.add(popup)
    hover.value = null
  } else openPestPopups.delete(popup)
}
function mapPointerOver(event) {
  pointerOverPopup = Boolean(event.target.closest('.pest-map-marker, .maplibregl-popup'))
  if (pointerOverPopup) hover.value = null
}
let pestMarkers = [], pestRequest = 0
const deviceLoading = ref(false)
const deviceNotice = ref('')
const deviceError = ref('')
const mapMetrics = ref(new Map())
const sampleClock=ref(Date.now())
const isFiltered=computed(()=>!!stageFilter.value || alertsOnly.value)
const filteredRows=computed(()=>{
  if (!isFiltered.value) return []
  const search=keyword.value.trim().toLowerCase()
  return fields.mapRows.filter(field=>
    (!stageFilter.value || field.currentGrowthStage===stageFilter.value)
    && (!alertsOnly.value || mapMetrics.value.get(field.id)?.activeAlertCount>0)
    && (!search || [field.name,field.variety].some(value=>value?.toLowerCase().includes(search))))
})
const listRows=computed(()=>isFiltered.value?filteredRows.value.slice(page.value*20,(page.value+1)*20):fields.rows)
const listTotal=computed(()=>isFiltered.value?filteredRows.value.length:fields.total)
const theme = ref('standard')
const spatial = useAgentSpatial()
const briefing = ref(null)
const briefingPending = ref([])
function openAutonomy(item) {
  const field = fields.mapRows.find(row=>row.id===item.fieldId)
  emit('open-agent',{ fieldId:item.fieldId, field:field ?? { id:item.fieldId,name:item.fieldName },tab:'autonomy' })
}
watch([() => scenarios.revision, () => fields.mapRows, () => spatial.contextRevision, () => spatial.activeWatchdogAlerts.map(e=>e.id).join(',')],
  async ([scene],prev,cleanup) => {
    let current = true
    cleanup(() => { current=false })
    if (scene!==prev?.[0]) {
      briefing.value=null
      briefingPending.value=[]
    }
    try {
      const report = await getAgentBriefing()
      if (!current) return
      briefing.value=report
      const candidates = new Map(fields.mapRows.map(row=>[row.id,row.name]))
      for (const item of report.items) candidates.set(item.fieldId,item.fieldName)
      const entries = [...candidates]
      const pending = []
      for (let i=0; i<entries.length && current; i+=4) {
        const batch = await Promise.allSettled(entries.slice(i,i+4).map(async ([fieldId,fieldName])=>{
          const inbox = await getAutonomyInbox(fieldId)
          if (current) spatial.setAutonomy(fieldId, inbox)
          return {fieldId,fieldName,count:inbox.pendingActions.length}
        }))
        for (const result of batch) if (result.status==='fulfilled' && result.value.count) pending.push(result.value)
      }
      if (current) briefingPending.value=pending
    } catch (error) {
      if (current) {
        briefing.value=null
        ElMessage.warning(message(error,'农情晨报暂不可用'))
      }
    }
  },{immediate:true})
async function consult(item) {
  try {
    const field = fields.mapRows.find(row=>row.id===item.fieldId) ?? await getField(item.fieldId)
    await selectField(field)
    if (selected.value?.id!==item.fieldId) return
    spatial.pendingPrompt={message:item.suggestedPrompt}
    emit('consult')
  } catch (error) {
    ElMessage.error(message(error,'无法读取地块，请重试。'))
  }
}
const note = ref(null)
watch([mapReady, () => spatial.priorityPins, () => fields.mapRows, drawing, fieldForm],
  ([ready,pins,rows,editing,form],_,cleanup) => {
    if (!ready || editing || form || !pins.length) return
    const markers = []
    cleanup(() => markers.forEach(marker => marker.remove()))
    const geometries = new Map(rows.map(field => [field.id,field.geometry]))
    for (const pin of pins) {
      const ring = outerRing(geometries.get(pin.fieldId))
      if (!ring) continue
      // 将坐标平移到首个顶点，减少小地块质心计算的浮点误差。
      const [lng,lat] = ring[0]
      let area = 0, x = 0, y = 0
      for (let i=1; i<ring.length; i++) {
        const [a,b] = ring[i-1], [c,d] = ring[i]
        const weight = (a-lng)*(d-lat)-(b-lat)*(c-lng)
        area += weight
        x += (a+c-2*lng)*weight
        y += (b+d-2*lat)*weight
      }
      if (!area) continue
      const element = document.createElement('div')
      const label = document.createElement('span')
      label.className = 'fleet-pin '+pin.status
      const rank = pin.priority<=20 ? String.fromCodePoint(0x245f+pin.priority) : pin.priority
      label.textContent = rank+' '+(pin.status==='DEFERRED'?'暂缓观察':pin.label)
      element.title = pin.fieldName+' · '+pin.label
      element.append(label)
      markers.push(new maplibregl.Marker({element,anchor:'bottom',offset:[0,-24]}).setLngLat([lng+x/(3*area),lat+y/(3*area)]).addTo(map))
    }
  })
const layerNames = { devices:'设备', ndvi:'长势', prescription:'处方', pest:'病虫害' }
function switchView(layer) {
  if (layer === 'devices') deviceLayer.value = true
  theme.value = layer==='ndvi' ? 'ndvi' : 'standard'
  prescriptionLayer.value = layer==='prescription'
  pestLayer.value = layer==='pest'
}
watch([mapReady, () => spatial.spatialDirective, drawing, fieldForm], async ([ready,directive,editing,form],_,cleanup) => {
  if (!ready || editing || form || !directive?.flyToFieldId) return
  let active = true
  cleanup(() => { active = false })
  const id = directive.flyToFieldId
  try {
    const field = fields.mapRows.find(f => f.id===id) ?? await getField(id)
    if (!active) return
    if (directive.priorityPins?.length) locate(field)
    else selectField(field)
    note.value = directive
    if (directive.switchLayer) switchView(directive.switchLayer)
    spatial.spatialDirective = null
  } catch (e) {
    if (active) ElMessage.error(message(e,'无法定位地块'))
  }
})
const fieldDetail = ref(null)
const prescriptionRevision = ref(0), pestRevision = ref(0), deviceRevision = ref(0)
function refreshAgentContext(actions = []) {
  const kinds = new Set(actions.map(item => item.actionType))
  if (kinds.has('PEST_REVIEW')) pestRevision.value++
  if (kinds.has('ALERT_RESOLVE')) deviceRevision.value++
  if (kinds.has('PRESCRIPTION_DRAFT')) prescriptionRevision.value++
  refreshMetrics()
  if (selected.value) {
    fieldDetail.value?.refreshAgentContext()
    loadEventPage(kinds.has('FARM_EVENT_BATCH') ? 0 : eventPage.value)
  }
}
defineExpose({refreshAgentContext})
const hover = ref(null)
const hoverCard=ref(null)
const unknownColor = '#aeb8b6'
const themes = {
  standard: { label:'标准边界', legend:[['已登记地块','#8ae9a2']] },
  stage: { label:'生育期分布', legend:[
    ['待播种','#aab7c6'],['播种期','#b6b47d'],['出苗期','#8dbe9b'],['苗期','#9fd885'],['花针期','#eed169'],
    ['结荚期','#43c299'],['饱果期','#4d91bb'],['收获期','#e99f58'],['已收获/休耕','#9b9280'],
  ] },
  moisture: { label:'墒情旱涝(%FC)', legend:[['偏旱','#e08f46'],['适宜','#48b67d'],['偏湿','#57a8e7'],['暂无数据',unknownColor]] },
  ndvi: { label:'NDVI长势', legend:[['低 <0.30','#e47065'],['中 0.30–<0.60','#eebc52'],['高 ≥0.60','#56c784'],['暂无数据',unknownColor]] },
  alerts: { label:'活动告警', legend:[['无活动告警','#66bb93'],['1–2 条','#f2a642'],['3 条及以上','#ee6b64'],['暂无数据',unknownColor]] },
}
const hoverField = computed(()=>hover.value && fields.mapRows.find(row=>row.id===hover.value.id))
const hoverMetrics = computed(()=>mapMetrics.value.get(hover.value?.id))
const numeric = (value,digits=1,unit='') => Number.isFinite(value) ? value.toFixed(digits)+unit : '暂无'
const displayStage=stage=>stage==='未播种'?'待播种':stage
function plotBands(field) {
  const metrics=mapMetrics.value.get(field.id)
  const moisture=moistureStatusFromFc(metrics?.relativeFcPct,field.currentGrowthStage)
  const mean=metrics?.ndviStats?.mean, count=metrics?.activeAlertCount
  return {
    stage: themes.stage.legend.findIndex(([label])=>label===displayStage(field.currentGrowthStage)),
    moisture: moisture ? ['dry','normal','wet'].indexOf(moisture.tone) : 3,
    moistureStale: !!moisture && isStaleSample(metrics?.moistureAt,sampleClock.value),
    ndvi: !Number.isFinite(mean)?3:mean<0.3?0:mean<0.6?1:2,
    ndviStale: Number.isFinite(mean) && isStaleSample(metrics?.ndviAt,sampleClock.value),
    alerts: count==null?3:count===0?0:count<3?1:2,
  }
}
const fillLayer = key => key==='standard'?'field-fill':'field-fill-'+key
function applyTheme() {
  if(!mapReady.value) return
  for (const key of Object.keys(themes)) {
    const opacity=key==='moisture'||key==='ndvi'?['case',['get',key+'Stale'],0.2,0.54]:key==='standard'?0.28:0.54
    map.setPaintProperty(fillLayer(key),'fill-opacity',key===theme.value?opacity:0)
  }
  map.setPaintProperty('field-selected','fill-opacity',theme.value==='standard'?0.39:0)
}
async function moveHover(event) {
  if (zonesOverlay?.hit(event.point)) { hover.value=null; return }
  if(drawing.value||fieldForm.value||devicePopup?.isOpen()||openPestPopups.size||pointerOverPopup||event.originalEvent?.pointerType==='touch') return
  const id=event.features?.[0]?.properties.id
  if(!id) return
  const container=mapElement.value
  if (!container) return
  const x=Math.max(8,Math.min(event.point.x+12,container.clientWidth-(hoverCard.value?.offsetWidth ?? 316)-8))
  const y=Math.max(8,Math.min(event.point.y+12,container.clientHeight-(hoverCard.value?.offsetHeight??68)-8))
  hover.value={id,x,y}
  const current=hover.value
  await nextTick()
  if (hover.value===current && hoverCard.value) {
    current.x=Math.max(8,Math.min(x,container.clientWidth-hoverCard.value.offsetWidth-8))
    current.y=Math.max(8,Math.min(y,container.clientHeight-hoverCard.value.offsetHeight-8))
  }
}
let metricsTimer, metricsRequest=0
async function refreshMetrics() {
  const current=++metricsRequest
  sampleClock.value=Date.now()
  try {
    const result=await getMapMetrics()
    if(current===metricsRequest) mapMetrics.value=new Map(result.map(row=>[row.fieldId,row]))
  } catch { /* Keep the last successful snapshot if the refresh is interrupted. */ }
}

const formattedArea = computed(() => fields.stats
  ? Number(fields.stats.totalAreaMu).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
  : '—')
const listError = ref('')
const routeError = ref('')
const routeRetry=ref(0)
let map
let draw
let draft
let previousDraft, activePolygon
let selectionRequest=0
let eventRequest = 0
let keywordTimer
let deviceMarkers = []
let devicePopup
let deviceRequest = 0
const labelImages = new Map()

const fieldCollection = () => ({
  type: 'FeatureCollection',
  features: fields.mapRows.filter(field => outerRing(field.geometry)
    && !(drawing.value&&redrawingBoundary.value&&editing.value?.id===field.id)).map(field => ({
    id: field.id,
    type: 'Feature',
    geometry: field.geometry,
    properties: { id: field.id, ...plotBands(field) },
  })),
})
function updateLabels() {
  const source=map?.getSource('field-labels')
  if (!source) return
  const labels=[]
  const activeImages=new Set()
  for (const field of fields.mapRows) {
    if (drawing.value&&redrawingBoundary.value&&editing.value?.id===field.id) continue
    const rings=field.geometry?.coordinates
    if (!rings?.[0]?.length) continue
    const latitudes=rings[0].map(point=>point[1])
    const latitude=(Math.min(...latitudes)+Math.max(...latitudes))/2
    const crossings=[]
    for (const ring of rings) {
      for (let i=0;i<ring.length-1;i++) {
        const [ax,ay]=ring[i], [bx,by]=ring[i+1]
        if ((ay>latitude)!==(by>latitude)) crossings.push(ax+(latitude-ay)*(bx-ax)/(by-ay))
      }
    }
    crossings.sort((a,b)=>a-b)
    let longitude=rings[0][0][0], width=-1
    for (let i=0;i+1<crossings.length;i+=2) {
      if (crossings[i+1]-crossings[i] > width) {
        width=crossings[i+1]-crossings[i]
        longitude=(crossings[i]+crossings[i+1])/2
      }
    }
    const coordinates=width<0?rings[0][0]:[longitude,latitude]
    const text=[field.name,displayStage(field.currentGrowthStage)].filter(Boolean).join(' · ')
    const key='plot-title-'+field.id
    activeImages.add(key)
    if (labelImages.get(key)!==text) {
      const surface=document.createElement('canvas')
      const ctx=surface.getContext('2d')
      const font='600 30px system-ui, Microsoft YaHei, sans-serif'
      ctx.font=font
      surface.width=Math.ceil(ctx.measureText(text).width)+24
      surface.height=56
      ctx.font=font
      ctx.textAlign='center'
      ctx.textBaseline='middle'
      ctx.strokeStyle='#102c20'
      ctx.lineWidth=5
      ctx.lineJoin='round'
      ctx.strokeText(text,surface.width/2,28)
      ctx.fillStyle='#fffdf5'
      ctx.fillText(text,surface.width/2,28)
      if (map.hasImage(key)) map.removeImage(key)
      map.addImage(key,ctx.getImageData(0,0,surface.width,surface.height),{pixelRatio:2})
      labelImages.set(key,text)
    }
    labels.push({type:'Feature',geometry:{type:'Point',coordinates},properties:{label:key}})
  }
  source.setData({type:'FeatureCollection',features:labels})
  for (const key of labelImages.keys()) {
    if (!activeImages.has(key)) {map.removeImage(key);labelImages.delete(key)}
  }
}
const selectedFilter = () => ['==', ['get', 'id'], selected.value?.id ?? -1]

onMounted(() => {
  window.addEventListener('peanut:farm-event-saved',onQuickFarmEvent)
  refreshFields()
  metricsTimer=setInterval(()=>{if(!document.hidden) refreshMetrics()},30000)
  try {
    Object.assign(MapboxDraw.constants.classes, {
      CANVAS: 'maplibregl-canvas',
      CONTROL_BASE: 'maplibregl-ctrl',
      CONTROL_PREFIX: 'maplibregl-ctrl-',
      CONTROL_GROUP: 'maplibregl-ctrl-group',
      ATTRIBUTION: 'maplibregl-ctrl-attrib',
    })
    map = new maplibregl.Map({
      container: mapElement.value,
      center: [115.6107, 36.1367],
      zoom: 14.8,
      attributionControl: { compact: true },
      style: {
        version: 8,
        sources: { imagery, labels, street, ...(streetLabels?{streetLabels}:{}) },
        layers: [
          { id: 'map-background', type: 'background', paint: { 'background-color': '#425747' } },
          { id: 'imagery', type: 'raster', source: 'imagery',
            paint: { 'raster-saturation': -0.16, 'raster-brightness-max': 0.9 } },
          labelLayer,
          { id:'street',type:'raster',source:'street',layout:{visibility:'none'} },
          ...(streetLabels?[{id:'street-labels',type:'raster',source:'streetLabels',layout:{visibility:'none'}}]:[]),
        ],
      },
    })
    addMetricScale(map)
    map.addControl(new maplibregl.NavigationControl({ showCompass: false }), 'bottom-right')
    map.on('move', updateCenter)
    map.on('moveend', updateRegion)
    map.on('click', event => { closePanels(); if(!zonesOverlay?.hit(event.point)) zonesOverlay?.close() })
    map.on('dragstart', () => { closePanels(); zonesOverlay?.close() })
    mapResizeObserver = new ResizeObserver(() => map.resize())
    mapResizeObserver.observe(mapElement.value)
    document.addEventListener('pointerdown', dismissTools, true)
    document.addEventListener('keydown', handleToolsKeydown)
    const polygonMode=MapboxDraw.modes.draw_polygon
    draw = new MapboxDraw({ displayControlsDefault: false, modes: {
      ...MapboxDraw.modes,
      draw_polygon: { ...polygonMode, onSetup(options) {
        activePolygon=polygonMode.onSetup.call(this,options)
        return activePolygon
      } },
    } })
    // MapLibre 4 requires a constant dash pattern. Keep Draw's active and inactive appearances.
    draw.options.styles=draw.options.styles.flatMap(style=>{
      if(!style.id.startsWith('gl-draw-lines.') || style.paint?.['line-dasharray']?.[0]!=='case')return [style]
      return [
        {...style,filter:['all',style.filter,['==','active','true']],
          paint:{...style.paint,'line-dasharray':[0.2,2]}},
        {...style,id:style.id+'-solid',filter:['all',style.filter,['!=','active','true']],
          paint:{...style.paint,'line-dasharray':[2,0]}},
      ]
    })
    map.addControl(draw, 'top-right')
    map.once('style.load', () => {
      map.addSource('fields', { type: 'geojson', data: fieldCollection() })
      const transition={duration:matchMedia('(prefers-reduced-motion: reduce)').matches?0:220}
      for (const [key,{legend}] of Object.entries(themes)) {
        const color=key==='standard'?legend[0][1]:
          ['match',['get',key],...legend.flatMap(([,fill],index)=>[index,fill]),unknownColor]
        map.addLayer({id:fillLayer(key),type:'fill',source:'fields',paint:{
          'fill-color':color,'fill-opacity':key==='standard'?0.28:0,'fill-opacity-transition':transition,
        }})
      }
      map.addLayer({ id: 'field-line', type: 'line', source: 'fields',
        paint: { 'line-color': '#9bffad', 'line-width': 2 } })
      map.addLayer({ id: 'field-selected', type: 'fill', source: 'fields', filter: selectedFilter(),
        paint: { 'fill-color': '#ffe77d', 'fill-opacity': 0.39, 'fill-opacity-transition':transition } })
      map.addLayer({ id: 'field-selected-line', type: 'line', source: 'fields', filter: selectedFilter(),
        paint: { 'line-color': '#ffe77d', 'line-width': 3 } })
      zonesOverlay=prescriptionOverlay(map)
      map.addSource('field-labels',{type:'geojson',data:{type:'FeatureCollection',features:[]}})
      map.addLayer({id:'field-labels',type:'symbol',source:'field-labels',
        layout:{'icon-image':['get','label'],'icon-padding':3,'icon-anchor':'center'}})
      updateLabels()
      map.on('mouseenter', 'field-fill', () => { if (!drawing.value) map.getCanvas().style.cursor = 'pointer' })
      map.on('mousemove','field-fill',moveHover)
      map.on('mouseleave', 'field-fill', () => {
        if (!drawing.value) map.getCanvas().style.cursor = ''
        hover.value=null
      })
      map.on('click', 'field-fill', event => {
        if (drawing.value || fieldForm.value || zonesOverlay?.hit(event.point) || (map.getLayer('pest-spread-fill') &&
          map.queryRenderedFeatures(event.point, { layers: ['pest-spread-fill'] }).length)) return
        const row = fields.mapRows.find(field => field.id === event.features?.[0]?.properties.id)
        if (row) selectField(row, true)
      })
      mapReady.value = true
      updateRegion()
      if (selected.value) locate(selected.value)
    })
    map.on('draw.create', event => completeDrawing(event.features[0]))
    map.on('draw.render', updateDraftArea)
    map.on('draw.modechange', event => {
      if (drawing.value && !adjusting.value && event.mode !== 'draw_polygon') {
        drawing.value = false
        activePolygon=null
        resumeAfterCancelledRedraw()
      }
    })
  } catch {
    mapFailure.value = '地图无法初始化，请检查浏览器是否支持 WebGL。'
  }
})

watchEffect(() => {
  if (!mapReady.value) return
  map?.getSource('fields')?.setData(fieldCollection())
})
watch([mapReady, () => fields.mapRows, drawing], () => {
  updateLabels()
})
watch([mapReady,theme],applyTheme)
watch([drawing,fieldForm],()=>{ hover.value=null })
watch([mapReady, () => props.initialFieldId, routeRetry], async ([ready,id],_,cleanup) => {
  routeError.value=''
  if (!ready) return
  if (!id) {
    if (selected.value) closeDetails()
    return
  }
  if (selected.value?.id===id) return
  const field = fields.mapRows.find(row => row.id===id)
  if (field) {
    selectField(field, !props.initialPestPoint)
    return
  }
  let current=true
  cleanup(()=>{current=false})
  try {
    const detail=await getField(id)
    if(current) selectField(detail,!props.initialPestPoint,false)
  } catch (error) {
    if(current) routeError.value=error.response?.status===404?'找不到所选地块。':'暂时无法读取所选地块。'
  }
})
watch([mapReady, () => props.initialPestPoint], ([ready, point], [wasReady, previous]) => {
  if (ready && validCoordinate(point) && (!wasReady || point[0] !== previous?.[0] || point[1] !== previous?.[1])) {
    map.easeTo({ center: point, zoom: Math.max(17, map.getZoom()) })
  }
}, { flush: 'post' })
watch(() => selected.value?.id, () => {
  if (!mapReady.value) return
  for (const layer of ['field-selected', 'field-selected-line']) map.setFilter(layer, selectedFilter())
})
watch(keyword, () => {
  clearTimeout(keywordTimer)
  if(isFiltered.value) {page.value=0;return}
  keywordTimer = setTimeout(() => {
    page.value = 0
    loadList()
  }, 230)
},{flush:'sync'})
watch([stageFilter,alertsOnly],()=>{
  clearTimeout(keywordTimer)
  page.value=0
  if(!isFiltered.value) keywordTimer=setTimeout(loadList,0)
},{flush:'sync'})
watch(listTotal,total=>{
  if (isFiltered.value) page.value=Math.min(page.value,Math.max(0,Math.ceil(total/20)-1))
})
watch([mapReady, deviceLayer, deviceRevision, drawing, fieldForm, () => selected.value?.id], loadDevices)
watch([()=>selected.value?.id,prescriptionLayer,prescriptionRevision],async ([field],_,cleanup)=>{
  fieldPrescription.value=null
  prescriptionNotice.value=''
  if(!field)return
  const request=new AbortController()
  cleanup(()=>request.abort())
  try {
    const data=await latestPrescription(field,request.signal)
    if(!request.signal.aborted){
      fieldPrescription.value=data
      if(!data?.zones?.features?.length)prescriptionNotice.value='此地块暂无可叠加的处方。'
    }
  } catch {
    if(!request.signal.aborted)prescriptionNotice.value='暂时无法读取最新处方。'
  }
},{immediate:true})
watch([showPrescription,fieldPrescription],()=>zonesOverlay?.update(showPrescription.value?fieldPrescription.value:null))
watch([mapReady, pestLayer, pestRevision, drawing, fieldForm, () => selected.value?.id], async () => {
  const version = ++pestRequest
  pestMarkers.forEach(marker => marker.remove())
  pestMarkers = []
  if (!mapReady.value || !pestLayer.value || drawing.value || fieldForm.value) return
  try {
    const rows = await getPestMap(selected.value?.id)
    if (version === pestRequest) pestMarkers = addPestMarkers(map, rows, pestPopupChanged)
  } catch (error) {
    if (version === pestRequest) {
      pestLayer.value = false
      ElMessage.error(pestError(error, '病虫害图层暂不可用'))
    }
  }
})
const stopPestRiskLayers = watch([mapReady, pestLayer, pestRevision, spreadLayer, drawing, fieldForm, () => selected.value?.id], async (_, __, cleanup) => {
  spreadNotice.value = ''
  if (!mapReady.value || !pestLayer.value || drawing.value || fieldForm.value) return
  const request = new AbortController()
  let markers = []
  let removeSpread
  cleanup(() => {
    request.abort()
    markers.forEach(marker => marker.remove())
    removeSpread?.()
  })
  const field = selected.value?.id
  const tasks = [
    getPestStress(field, request.signal).then(rows => {
      if (!request.signal.aborted) markers = addPestStressMarkers(map, rows, pestPopupChanged)
    }),
  ]
  if (spreadLayer.value) tasks.push(getPestSpread(field, request.signal).then(result => {
    if (request.signal.aborted) return
    removeSpread = addPestSpread(map, result.sectors, pestPopupChanged)
    spreadNotice.value = result.degraded || !result.sectors.length ? result.message : ''
  }))
  const results = await Promise.allSettled(tasks)
  if (!request.signal.aborted && results.some(result => result.status === 'rejected')) {
    spreadNotice.value = '部分植保图层暂不可用。'
  }
})
onBeforeUnmount(() => {
  window.removeEventListener('peanut:farm-event-saved',onQuickFarmEvent)
  selectionRequest++
  eventRequest++
  clearTimeout(keywordTimer)
  clearTimeout(regionTimer)
  regionRequest++
  mapResizeObserver?.disconnect()
  document.removeEventListener('pointerdown', dismissTools, true)
  document.removeEventListener('keydown', handleToolsKeydown)
  clearInterval(metricsTimer)
  metricsRequest++
  deviceRequest++
  pestRequest++
  pestMarkers.forEach(marker => marker.remove())
  stopPestRiskLayers()
  removeDeviceMarkers(deviceMarkers)
  map?.remove()
})

function message(error, fallback) {
  return error.response?.data?.msg || fallback
}

async function loadDevices() {
  const current = ++deviceRequest
  removeDeviceMarkers(deviceMarkers)
  deviceMarkers = []
  devicePopup?.remove()
  deviceNotice.value = ''
  deviceError.value = ''
  deviceLoading.value = false
  if (!mapReady.value || !deviceLayer.value || drawing.value || fieldForm.value) return
  deviceLoading.value = true
  try {
    const result = await getDeviceMap({ fieldId: selected.value?.id })
    if (current !== deviceRequest) return
    deviceMarkers = addDeviceMarkers(map, result.devices, showDevice)
    if (!deviceMarkers.length) deviceNotice.value = '暂无可显示位置的设备'
    else if (result.truncated) deviceNotice.value = '设备较多，选择地块可缩小显示范围'
  } catch (error) {
    if (current === deviceRequest) deviceError.value = message(error, '无法读取设备图层')
  } finally {
    if (current === deviceRequest) deviceLoading.value = false
  }
}

function showDevice(row, coordinates) {
  if (!mapReady.value || !validCoordinate(coordinates)) return
  devicePopup?.remove()
  hover.value=null
  const body = document.createElement('div')
  body.className = 'field-device-popup'
  const name = document.createElement('strong')
  name.textContent = row.name
  const status = document.createElement('span')
  status.textContent = [row.online ? '在线' : '离线', row.locationSource === 'field' ? '地块参考位置' : '设备坐标'].join(' · ')
  const detail = document.createElement('a')
  detail.href = '#/patrol/devices/' + row.id
  detail.textContent = '查看设备详情'
  const history = document.createElement('a')
  history.href = detail.href + '?tab=history'
  history.textContent = '查看历史曲线'
  body.append(name, status, detail, history)
  const popup = new maplibregl.Popup({ offset: 21, className: 'field-device-map-popup' })
    .setLngLat(coordinates).setDOMContent(body).addTo(map)
  devicePopup=popup
  popup.on('close',()=>{ if(devicePopup===popup) devicePopup=null })
}

watch(() => scenarios.revision, async (_, __, cleanup) => {
  let current = true
  cleanup(() => { current = false })
  const id = selected.value?.id
  await Promise.allSettled([refreshFields(), id && getField(id).then(field => {
    if (current && selected.value?.id === id) selected.value = field
  })])
})

async function refreshFields() {
  try {
    await Promise.all([loadList(), fields.loadOverview(), refreshMetrics()])
  } catch (error) {
    listError.value = message(error, '无法获取地块统计，请重试。')
  }
}

async function loadList() {
  clearTimeout(keywordTimer)
  if (isFiltered.value) return
  listError.value = ''
  try {
    const requestedPage=page.value
    const result=await fields.loadList(keyword.value,requestedPage)
    if(result && !isFiltered.value && requestedPage===page.value && requestedPage>=result.totalPages && requestedPage>0) {
      page.value=Math.max(0,result.totalPages-1)
      await fields.loadList(keyword.value,page.value)
    }
  } catch (error) {
    listError.value = message(error, '无法读取地块，请检查后端连接。')
  }
}

function changePage(value) {
  page.value = value
  loadList()
}

function startDrawing() {
  if (!mapReady.value || fieldForm.value) return
  closePanels()
  if (!redrawingBoundary.value) {
    if (!canDraw.value) return
    closeDetails()
    editing.value = null
  }
  vertexCount.value=0
  draftArea.value=null
  adjusting.value=false
  draw.changeMode('draw_polygon')
  drawing.value = true
  map.getCanvas().focus()
}

function finishDrawing() {
  if (adjusting.value) {
    const current=draft && draw.get(draft.id)
    if (!outerRing(current?.geometry) || estimateAreaMu(current.geometry.coordinates)<0.01) {
      ElMessage.warning('地块边界至少需要三个拐点，且面积不得小于 0.01 亩。')
      return
    }
    draw.changeMode('simple_select')
    completeDrawing(current)
    return
  }
  if (!activePolygon || activePolygon.currentVertexPosition<3) {
    ElMessage.warning('请至少标记三个边界点。')
    return
  }
  if (estimateAreaMu([activePolygon.polygon.coordinates[0].slice(0,activePolygon.currentVertexPosition)])<0.01) {
    ElMessage.warning('地块面积至少为 0.01 亩。')
    return
  }
  draw.changeMode('simple_select')
}

function cancelDrawing() {
  if (!drawing.value) return
  drawing.value = false
  if (adjusting.value) discardDraft()
  else draw.trash()
  adjusting.value=false
  activePolygon=null
  resumeAfterCancelledRedraw()
}

function resumeAfterCancelledRedraw() {
  if (!redrawingBoundary.value) return
  if (previousDraft) {
    draw.add(previousDraft)
    draft=previousDraft
    previousDraft=null
  }
  if (editing.value || draft) fieldForm.value = true
  else redrawingBoundary.value = false
}

function completeDrawing(feature) {
  draft=feature
  previousDraft=null
  activePolygon=null
  drawing.value=false
  adjusting.value=false
  if (!redrawingBoundary.value) editing.value=null
  fieldError.value=''
  fieldForm.value=true
}

function updateDraftArea() {
  if (!drawing.value) return
  if (adjusting.value) {
    draftArea.value=estimateAreaMu(draft && draw.get(draft.id)?.geometry.coordinates)
  } else if (activePolygon) {
    vertexCount.value=activePolygon.currentVertexPosition
    draftArea.value=estimateAreaMu(activePolygon.polygon.coordinates)
  }
}

function undoPoint() {
  if (!activePolygon || activePolygon.currentVertexPosition===0) return
  const { polygon }=activePolygon
  const coordinates=polygon.coordinates[0]
  const cursor=coordinates[activePolygon.currentVertexPosition]
  activePolygon.currentVertexPosition--
  const kept=coordinates.slice(0,activePolygon.currentVertexPosition)
  if (cursor) kept.push(cursor)
  polygon.setCoordinates([kept])
  updateDraftArea()
}

function locate(field) {
  if (!mapReady.value || !map) return
  const ring = outerRing(field?.geometry)
  if (!ring) return
  const bounds = ring.reduce((box, point) => box.extend(point), new maplibregl.LngLatBounds(ring[0], ring[0]))
  fitFields(bounds)
}

function fitFields(bounds) {
  if (!map || !mapElement.value || !bounds || bounds.isEmpty()) return
  const width = mapElement.value.clientWidth
  const rightPad = selected.value && width > 820 ? Math.min(416, Math.round(width * 0.48)) : 56
  const leftPad = listOpen.value && width > 820 ? 304 : 56
  const camera = map.cameraForBounds(bounds, {
    padding: width > 760
      ? { top: 72, left: leftPad, bottom: 96, right: rightPad }
      : { top: 72, left: 28, bottom: 110, right: 28 },
    maxZoom: 17,
  })
  if (camera) map.flyTo({ ...camera, duration: matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 320 })
}

async function selectField(field, center = true, fetchDetail = true) {
  const request=++selectionRequest
  if (drawing.value) cancelDrawing()
  selected.value = field
  emit('field-change', field)
  if (center) locate(field)
  events.value = []
  eventTotal.value = 0
  loadEventPage(0)
  if (!fetchDetail) return
  try {
    const detail = await getField(field.id)
    if (request===selectionRequest && selected.value?.id === field.id) {
      selected.value = detail
      emit('field-change', detail)
    }
  } catch (error) {
    if (request===selectionRequest && selected.value?.id === field.id) ElMessage.error(message(error, '无法读取地块详情。'))
  }
}

function closeDetails() {
  selectionRequest++
  selected.value = null
  eventRequest++
  emit('field-change', null)
}

async function loadEventPage(value) {
  const id = selected.value?.id
  if (!id) return
  const request = ++eventRequest
  eventPage.value = value
  eventsLoading.value = true
  eventLoadError.value = ''
  try {
    const result = await getEvents(id, value)
    if (request !== eventRequest) return
    events.value = result.content
    eventTotal.value = result.totalElements
  } catch (error) {
    if (request === eventRequest) eventLoadError.value = message(error, '无法读取农事记录。')
  } finally {
    if (request === eventRequest) eventsLoading.value = false
  }
}

function editField() {
  if (!selected.value) return
  editing.value = selected.value
  fieldError.value = ''
  fieldForm.value = true
}

function discardDraft() {
  if (!draft) return
  draw.delete(draft.id)
  draft = null
}

function setFieldForm(open) {
  if (fieldForm.value === open) return
  fieldForm.value = open
  if (!open) {
    discardDraft()
    redrawingBoundary.value = false
  }
}

function redrawBoundary() {
  previousDraft=draft
  discardDraft()
  vertexCount.value=0
  draftArea.value=null
  fieldForm.value = false
  redrawingBoundary.value = true
  startDrawing()
}

function adjustBoundary() {
  const geometry=draft?.geometry??editing.value?.geometry
  if (!mapReady.value || !outerRing(geometry)) return
  previousDraft=draft
  discardDraft()
  const [id]=draw.add({type:'Feature',properties:{},geometry})
  draft=draw.get(id)
  draftArea.value=estimateAreaMu(geometry.coordinates)
  redrawingBoundary.value=true
  adjusting.value=true
  drawing.value=true
  fieldForm.value=false
  draw.changeMode('direct_select',{featureId:id})
  map.getCanvas().focus()
}

async function saveField(values) {
  fieldSaving.value = true
  fieldError.value = ''
  try {
    const previous = editing.value
    const body = {
      ...values,
      geometry: JSON.stringify(draft?.geometry ?? previous.geometry),
    }
    const saved = previous ? await updateField(previous.id, body) : await createField(body)
    fields.mapRows = [saved, ...fields.mapRows.filter(field => field.id !== saved.id)]
    setFieldForm(false)
    if (!previous) {
      keyword.value = ''
      page.value = 0
      stageFilter.value=''
      alertsOnly.value=false
    }
    await Promise.all([selectField(saved, !previous), refreshFields()])
    ElMessage.success(previous ? '地块档案已更新' : '地块已登记')
  } catch (error) {
    fieldError.value = message(error, '保存地块失败，请重试。')
  } finally {
    fieldSaving.value = false
  }
}

async function removeField() {
  const field = selected.value
  if (!field) return
  if (!await confirmRemoval(`删除「${field.name}」及关联的农事、巡田、病虫害、处方和灌溉任务记录？问答记录会保留。`)) return
  try {
    await deleteField(field.id)
    if (selected.value?.id === field.id) closeDetails()
    emit('field-deleted', field.id)
    if (!isFiltered.value && page.value>0 && fields.rows.length===1 && fields.rows[0].id===field.id) page.value--
    await refreshFields()
    ElMessage.success('地块已删除')
  } catch (error) {
    ElMessage.error(message(error, '无法删除地块。'))
  }
}

async function confirmRemoval(text) {
  return ElMessageBox.confirm(text, '确认删除', {
    type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消',
  }).then(() => true, () => false)
}

async function removeEvent(event) {
  const id = selected.value?.id
  if (!id || !await confirmRemoval(`删除 ${event.eventDate} 的农事记录？`)) return
  try {
    await deleteEvent(id, event.id)
    if (changesCrop(event.eventType)) await refreshCrop(id)
    if (selected.value?.id === id) {
      await loadEventPage(events.value.length === 1 && eventPage.value > 0 ? eventPage.value - 1 : eventPage.value)
    }
    ElMessage.success('农事记录已删除')
  } catch (error) {
    ElMessage.error(message(error, '无法删除农事记录。'))
  }
}

function openEventForm(event = null) {
  editingEvent.value = event
  eventError.value = ''
  eventForm.value = true
}

const changesCrop=type=>type==='sow'||type==='harvest'
function onQuickFarmEvent({detail:{fieldId,eventType}}) {
  if(selected.value?.id!==fieldId) return
  loadEventPage(0)
  if(changesCrop(eventType)) refreshCrop(fieldId)
}
async function refreshCrop(id) {
  const request=++selectionRequest
  await Promise.all([
    refreshFields(),
    getField(id).then(detail=>{
      if (request===selectionRequest && selected.value?.id===id) {
        selected.value=detail
        emit('field-change',detail)
      }
    }).catch(error=>ElMessage.error(message(error,'农事已保存，暂时无法刷新地块档案。'))),
  ])
}

async function saveEvent(values) {
  const id = selected.value?.id
  if (!id) return
  eventSaving.value = true
  eventError.value = ''
  try {
    const event = editingEvent.value
    const record = event ? await updateEvent(id, event.id, values) : await createEvent(id, values)
    eventForm.value = false
    if (changesCrop(values.eventType) || changesCrop(event?.eventType)) await refreshCrop(id)
    if (selected.value?.id === id) {
      await loadEventPage(event ? eventPage.value : 0)
      if (events.value.every(event => event.id !== record.id)) {
        ElMessage.success('农事记录已保存，可按日期翻页查看')
        return
      }
    }
    ElMessage.success('农事记录已保存')
  } catch (error) {
    eventError.value = message(error, '保存农事记录失败，请重试。')
  } finally {
    eventSaving.value = false
  }
}
</script>

<template>
  <div class="command-map" :class="{ 'is-dark': dark }">
    <main class="map-workspace" :style="{'--map-panels-top': panelTop + 'px','--detail-top': panelTop + 'px'}"
      :class="{ 'field-device-layer': deviceLayer, 'has-detail':selected, 'has-tools':toolsOpen, 'has-list':listOpen }"
      aria-label="地块地图" @pointerover="mapPointerOver">
        <div ref="mapElement" class="map-canvas"></div>
        <Transition name="agent-fade">
          <ProactiveBriefingCard v-if="briefing && !selected && !drawing && !fieldForm && !toolsOpen && !listOpen" :briefing="briefing"
            :compact="!!spatial.priorityPins.length || !!note" :pending="briefingPending"
            @consult="consult" @autonomy="openAutonomy" />
        </Transition>
        <Transition name="agent-fade">
          <div v-if="spatial.priorityPins.length && !toolsOpen && !drawing && !fieldForm" class="spatial-note" role="status">
            <span>优先排程 · {{ spatial.priorityPins.length }} 块田</span>
            <button @click="spatial.clearPriorityPins(); note=null">清除排程标号</button>
          </div>
          <div v-else-if="note && !note.priorityPins?.length && selected?.id===note.flyToFieldId && !toolsOpen" class="spatial-note" role="status">
            <span>Agri-Agent 已定位至 {{ note.fieldName }}</span>
            <button v-if="note.switchLayer" @click="switchView(note.switchLayer)">查看{{ layerNames[note.switchLayer] }}</button>
            <button v-else @click="locate(selected)">重新定位</button>
            <button aria-label="关闭定位提示" @click="note=null"><Close /></button>
          </div>
        </Transition>
        <div ref="orbDock" class="map-orb-dock">
          <div class="map-unified-bar" role="toolbar" aria-label="地图操作栏">
            <button ref="listTrigger" type="button" class="dock-btn" :class="{ 'is-active': listOpen }"
              :aria-expanded="listOpen" aria-controls="map-field-list"
              :title="listOpen ? '收起地块列表' : '查看地块列表'" @click="toggleList">
              <MapLocation aria-hidden="true" />
              <span>地块</span>
              <em class="dock-badge" :class="{ 'has-risk': briefing && !briefing.calm }">
                {{ fields.stats?.totalCount ?? listTotal ?? 0 }}
              </em>
            </button>
            <span class="dock-sep" aria-hidden="true" />
            <button ref="orbTrigger" type="button" class="dock-btn" :class="{ 'is-active': toolsOpen }"
              :aria-expanded="toolsOpen" aria-controls="map-toolbox-panel"
              :title="toolsOpen ? '收起图层与工具' : '展开图层与工具'" @click="toggleTools">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9"
                stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M12 3 3 7.5 12 12l9-4.5L12 3Z" />
                <path d="M3 12l9 4.5 9-4.5" />
                <path d="M3 16.5 12 21l9-4.5" />
              </svg>
              <span>图层</span>
              <span v-if="hasActiveLayers && !toolsOpen" class="dock-active-dot" aria-hidden="true" />
            </button>
            <template v-if="canDelete">
              <span class="dock-sep" aria-hidden="true" />
              <button type="button" class="dock-btn dock-primary" :disabled="!canDraw" @click="startDrawing">
                <Plus aria-hidden="true" />
                <span>绘制</span>
              </button>
            </template>
          </div>
          <Transition name="map-orb-pop">
            <FieldList v-if="listOpen && !drawing && !fieldForm" id="map-field-list" class="dock-list-popover"
              :fields="listRows" :metrics="mapMetrics" :selected-id="selected?.id" :loading="fields.loading"
              :total="listTotal" :page="page" :can-draw="canDraw" :has-fields="fields.mapRows.length>0 || fields.total>0"
              v-model:keyword="keyword" v-model:stage="stageFilter" v-model:alerts-only="alertsOnly"
              @update:page="changePage" @select="onSelectFromList" @draw="startDrawing" @close="closeList(true)" />
          </Transition>
          <Transition name="map-orb-pop">
            <section v-if="toolsOpen" id="map-toolbox-panel" class="map-orb-panel" role="group" aria-label="地图工具">
              <div class="map-orb-head">
                <div class="map-orb-stats">
                  <span class="command-map-stat"><MapLocation aria-hidden="true" />地块 <strong>{{ fields.stats?.totalCount ?? '—' }}</strong> 块</span>
                  <span class="command-map-stat">面积 <strong>{{ formattedArea }}</strong> 亩</span>
                </div>
              </div>
              <form class="map-search" role="search" @submit.prevent="findPlace">
                <el-input v-model="query" maxlength="100" clearable aria-label="地点或经纬度" placeholder="搜索地点 / 输入经度, 纬度"
                  @update:model-value="results = []; searchMessage = ''" />
                <button type="submit" aria-label="搜索地点" :disabled="!mapReady || searching || !query.trim()"><Search aria-hidden="true" /></button>
                <div v-if="results.length" class="map-search-results" aria-label="地点搜索结果">
                  <button v-for="place in results" :key="place.label + place.longitude + place.latitude" type="button"
                    @click="jumpToPlace(place.longitude, place.latitude)">{{ place.label }}</button>
                </div>
              </form>
              <p v-if="searchMessage" class="map-search-message" role="status">{{ searchMessage }}</p>
              <div class="map-orb-section">
                <span class="map-orb-label">图层与定位</span>
                <small v-if="spreadNotice" role="status" class="pest-spread-notice">{{ spreadNotice }}</small>
                <small v-if="prescriptionLayer && prescriptionNotice" role="status" class="pest-spread-notice">{{ prescriptionNotice }}</small>
                <div class="map-orb-grid">
                  <button type="button" :aria-pressed="deviceLayer" :disabled="!mapReady || drawing || fieldForm"
                    @click="deviceLayer = !deviceLayer"><Box aria-hidden="true" /> 设备图层</button>
                  <button type="button" :aria-pressed="pestLayer" :disabled="!mapReady || drawing || fieldForm"
                    @click="pestLayer = !pestLayer"><FirstAidKit aria-hidden="true" /> 病虫害图层</button>
                  <button type="button" :aria-pressed="prescriptionLayer" :disabled="!mapReady || drawing || fieldForm || !selected"
                    @click="prescriptionLayer = !prescriptionLayer"><Grid aria-hidden="true" /> 处方分区</button>
                  <button v-if="pestLayer" type="button" :aria-pressed="spreadLayer" :disabled="!mapReady || drawing || fieldForm"
                    @click="spreadLayer = !spreadLayer"><MapLocation aria-hidden="true" /> 风向传播扇区</button>
                  <button type="button" :disabled="!mapReady" :aria-pressed="showLabels" @click="showLabels = !showLabels">
                    <MapLocation aria-hidden="true" /> 地名路网
                  </button>
                  <button type="button" :disabled="!mapReady" :aria-pressed="basemap==='street'"
                    @click="basemap=basemap==='street'?'satellite':'street'">
                    <MapLocation aria-hidden="true" />{{ basemap==='street'?'切换卫星图':'切换矢量图' }}
                  </button>
                  <button type="button" :aria-pressed="dark" @click="emit('toggle-theme')">
                    <component :is="dark ? Sunny : Moon" aria-hidden="true" />{{ dark ? '浅色地图' : '暗绿指挥' }}
                  </button>
                  <button type="button" :disabled="!mapReady || positionPending" @click="runLocatePosition">
                    <Location aria-hidden="true" /> 我的位置
                  </button>
                  <button type="button" :disabled="!mapReady" @click="resetView"><Aim aria-hidden="true" /> 回到地块</button>
                </div>
              </div>
              <div class="map-orb-section">
                <span class="map-orb-label">地图专题</span>
                <div class="map-themes" role="group" aria-label="地图专题">
                  <button v-for="(item,key) in themes" :key="key" type="button" :aria-pressed="theme===key"
                    :disabled="!mapReady" @click="theme=key">{{ item.label }}</button>
                </div>
              </div>
            </section>
          </Transition>
        </div>
        <div class="map-bottom-stack">
        <p v-if="positionMessage" class="map-position-message" role="status">{{ positionMessage }}</p>
        <div v-if="deviceLoading || deviceNotice || deviceError" class="field-device-tools">
          <span v-if="deviceLoading" role="status">正在读取设备…</span>
          <span v-else-if="deviceNotice" role="status">{{ deviceNotice }}</span>
          <span v-if="deviceError" role="alert">{{ deviceError }} <button type="button" @click="loadDevices">重试</button></span>
        </div>
        <div v-if="listError" class="map-notice map-error" role="alert">
          {{ listError }} <button type="button" @click="refreshFields">重试</button>
        </div>
        <div v-else-if="routeError" class="map-notice map-error" role="alert">{{ routeError }}
          <button type="button" @click="routeRetry++">重试读取地块</button>
        </div>
        <div v-if="mapFailure" class="map-notice map-error" role="alert">{{ mapFailure }}</div>
        <div v-if="showLegend" class="map-key" aria-label="地图图例">
          <span v-for="[label,color] in themes[theme].legend" :key="label"><i :style="{background:color}"></i>{{ label }}</span>
          <span v-if="theme==='moisture'">按当前生育期评估</span>
          <span v-if="theme==='moisture'||theme==='ndvi'">浅色表示采样过期或时效未知</span>
          <span v-if="selected"><i style="background:#ffe77d"></i>已选中</span>
          <template v-if="showPrescription">
            <span v-for="(level,i) in levels" :key="level"><i :style="{background:palettes[fieldPrescription.mapType][i]}"></i>{{ levelNames[fieldPrescription.mapType][level] }}</span>
          </template>
          <template v-if="deviceLayer">
            <span><i style="background:#087754"></i>在线设备</span><span><i style="background:#475467"></i>离线设备</span>
            <span><i style="background:var(--simulation-marker)"></i>在线模拟</span>
          </template>
          <template v-if="pestLayer">
            <span><i style="background:#dc2626"></i>病害</span><span><i style="background:#d97706"></i>虫害</span>
            <span><i style="background:#d97706;transform:rotate(45deg)"></i>NDVI 待复核</span>
            <span v-if="spreadLayer"><i style="background:#d9770638;border-style:dashed;border-color:#d97706"></i>传播风险</span>
          </template>
        </div>
        <div class="map-caption map-region">
          <span v-if="region || !center" class="map-region-label" :title="region">{{ region || (basemap==='street'?'矢量底图':basemapName) }}</span>
          <span v-if="center" class="map-region-coords">{{ center.lng.toFixed(5) }}, {{ center.lat.toFixed(5) }}</span>
        </div>
        </div>
        <div v-if="drawing" class="map-notice drawing-notice" role="status">
          <span>{{ adjusting ? '拖动或添加拐点微调边界。' : '沿地块边缘依次点击拐点，避免边界交叉。' }}</span>
          <span>{{ draftArea===null ? '待估算面积' : '预估面积 '+draftArea.toFixed(2)+' 亩' }}</span>
          <button v-if="!adjusting" type="button" :disabled="vertexCount===0" @click="undoPoint">撤销上一点</button>
          <button type="button" @click="finishDrawing">{{ adjusting?'完成微调':'完成绘制' }}</button>
          <button type="button" @click="cancelDrawing">取消绘制</button>
        </div>
        <FieldDetail ref="fieldDetail" @copilot="emit('copilot',$event)" :field="selected" :prescription="fieldPrescription" :events="events" :total="eventTotal" :page="eventPage"
          :loading="eventsLoading" :error="eventLoadError" @close="closeDetails" @edit="editField"
          @add-event="openEventForm()" @edit-event="openEventForm" @delete-event="removeEvent" @delete="removeField"
          :can-write="canWrite" :can-delete="canDelete" @change-page="loadEventPage" />
        <Transition name="map-hover">
          <aside v-if="hoverField" ref="hoverCard" class="map-hover-card" :style="{left:hover.x+'px',top:hover.y+'px'}" role="tooltip">
            <div><strong>{{ hoverField.name }}</strong><span>{{ displayStage(hoverField.currentGrowthStage) }}</span></div>
            <p>{{ numeric(Number(hoverField.areaMu),2) }} 亩 · 墒情 {{ numeric(hoverMetrics?.relativeFcPct,1,'%') }} · NDVI {{ numeric(hoverMetrics?.ndviStats?.mean,2) }}<b v-if="hoverMetrics?.activeAlertCount > 0"> · {{ hoverMetrics.activeAlertCount }} 告警</b></p>
          </aside>
        </Transition>
    </main>
    <FieldForm :model-value="fieldForm" :field="editing" :saving="fieldSaving" :error="fieldError"
      :preserve-values="redrawingBoundary" @update:model-value="setFieldForm" @submit="saveField" @redraw="redrawBoundary" @adjust="adjustBoundary" />
    <FarmEventForm v-model="eventForm" :event="editingEvent" :area-mu="Number(selected?.areaMu)"
      :saving="eventSaving" :error="eventError" @submit="saveEvent" />
  </div>
</template>

<style scoped>
.map-orb-dock { position:absolute; top:16px; left:16px; z-index:7; display:flex; align-items:center; gap:8px; }
.map-unified-bar {
  display:inline-flex; align-items:center; gap:2px; padding:4px;
  border-radius:14px;
  background:rgba(255, 255, 255, 0.94);
  backdrop-filter:blur(12px);
  border:1px solid rgba(21, 94, 66, 0.14);
  box-shadow:0 8px 24px rgba(12, 38, 26, 0.16), 0 1px 3px rgba(12, 38, 26, 0.08);
}
.dock-btn {
  position:relative; display:inline-flex; align-items:center; justify-content:center; gap:6px;
  height:34px; padding:0 11px; border:0; border-radius:10px;
  background:transparent; color:#1c3f30;
  font:inherit; font-size:13px; font-weight:650; white-space:nowrap; cursor:pointer;
  transition:background 140ms ease, color 140ms ease, transform 140ms ease;
}
.dock-btn svg { width:15px; height:15px; flex:none; }
.dock-btn:hover:not(:disabled) { background:#edf5f0; color:#155e42; }
.dock-btn:active:not(:disabled) { transform:scale(0.97); }
.dock-btn:disabled { opacity:0.45; cursor:default; }
.dock-btn.is-active { background:#e3f1e8; color:#155e42; }
.dock-btn.dock-primary {
  background:#155e42; color:#ffffff; padding-inline:12px;
}
.dock-btn.dock-primary:hover:not(:disabled) { background:#114e36; color:#ffffff; }
.dock-sep {
  width:1px; height:18px; background:rgba(21, 94, 66, 0.14); margin-inline:2px; flex:none;
}
.dock-badge {
  display:inline-flex; align-items:center; justify-content:center;
  min-width:19px; height:19px; padding:0 5px; border-radius:999px;
  background:#e6f2ea; color:#155e42;
  font-style:normal; font-size:11.5px; font-weight:700; font-variant-numeric:tabular-nums;
}
.dock-badge.has-risk {
  background:#fef0d7; color:#9a5208;
}
.dock-active-dot {
  position:absolute; top:5px; right:5px; width:7px; height:7px; border-radius:50%;
  background:#d97706; box-shadow:0 0 0 2px #fff;
}
.dock-list-popover {
  position:absolute !important; top:50px !important; left:0 !important; right:auto !important; bottom:auto !important;
  width:min(296px, calc(100vw - 32px)) !important;
  max-height:calc(100dvh - 180px) !important;
  transform-origin:top left;
}
.map-orb-panel {
  position:absolute; top:50px; left:0; width:min(404px, calc(100vw - 32px));
  max-height:calc(100dvh - 180px); overflow-y:auto;
  display:grid; gap:12px; padding:14px; border-radius:16px;
  color:var(--command-ink); background:rgba(255, 255, 255, 0.96); backdrop-filter:blur(12px);
  border:1px solid var(--command-line);
  box-shadow:0 14px 36px rgba(10, 31, 22, 0.22);
  transform-origin:top left;
}
.map-orb-panel button {
  display:inline-flex; align-items:center; justify-content:center; gap:5px;
  min-height:36px; padding:6px 10px; border-radius:10px;
  border:1px solid var(--command-line); color:var(--command-ink); background:transparent;
  font-size:13px; font-weight:600; cursor:pointer;
  transition:transform 150ms ease, opacity 150ms ease;
}
.map-orb-panel button svg { width:15px; height:15px; flex:0 0 15px; }
.map-orb-panel button:hover:not(:disabled) { background:rgba(98, 184, 139, 0.14); }
.map-orb-panel button:active:not(:disabled) { transform:scale(0.97); }
.map-orb-panel button:disabled { opacity:0.46; cursor:default; }
.map-orb-panel button[aria-pressed=true] { background:rgba(21, 97, 68, 0.14); border-color:rgba(21, 97, 68, 0.42); color:#125139; }
.map-orb-panel .map-primary { background:#156144; border-color:#156144; color:#fff; }
.map-orb-panel .map-primary:hover:not(:disabled) { background:#1d7a56; }
.map-orb-head {
  display:flex; align-items:center; justify-content:space-between; gap:10px;
  padding-bottom:10px; border-bottom:1px solid var(--command-line);
}
.map-orb-stats { display:flex; flex-wrap:wrap; align-items:center; gap:4px 10px; }
.map-orb-stats .command-map-stat { padding:0; font-size:12.5px; white-space:nowrap; }
.map-orb-stats .command-map-stat strong { font-size:15px; }
.map-orb-section { display:grid; gap:7px; }
.map-orb-label { font-size:11.5px; font-weight:700; letter-spacing:0.04em; color:var(--command-muted); }
.map-orb-grid { display:grid; grid-template-columns:repeat(3, minmax(0, 1fr)); gap:6px; }
.map-search { position:relative; display:flex; gap:6px; width:100%; min-width:0; }
.map-search > button[type=submit] { flex:0 0 38px; padding:0; }
.map-search-message { margin:0; color:var(--command-ink); font-size:.8rem; }
.map-search-results {
  position:absolute; top:calc(100% + 6px); left:0; right:0; z-index:3;
  display:grid; gap:4px; max-height:200px; overflow-y:auto; padding:6px;
  border-radius:12px; border:1px solid var(--command-line);
  background:var(--command-frost); box-shadow:0 10px 26px rgba(12, 42, 30, 0.28);
}
.map-search-results button { justify-content:flex-start; text-align:left; }
.map-themes { display:flex; flex-wrap:wrap; gap:6px; }
.map-themes button { flex:0 0 auto; white-space:nowrap; border-radius:999px; min-height:32px; padding:4px 11px; font-size:12.5px; }
.command-map.is-dark .map-unified-bar {
  background:rgba(12, 28, 21, 0.88);
  border-color:rgba(110, 231, 183, 0.22);
  box-shadow:0 10px 28px rgba(0, 0, 0, 0.44);
}
.command-map.is-dark .dock-btn { color:#e2f7e9; }
.command-map.is-dark .dock-btn:hover:not(:disabled),
.command-map.is-dark .dock-btn.is-active { background:rgba(110, 231, 183, 0.16); color:#ffffff; }
.command-map.is-dark .dock-badge { background:#214a37; color:#b5f0c9; }
.command-map.is-dark .dock-sep { background:rgba(110, 231, 183, 0.18); }
.command-map.is-dark .map-orb-panel { background:var(--command-frost); }
.command-map.is-dark .map-orb-panel button[aria-pressed=true] {
  background:rgba(110, 231, 183, 0.22); border-color:rgba(110, 231, 183, 0.46); color:#eafff2;
}
.map-orb-pop-enter-active, .map-orb-pop-leave-active {
  transition:opacity 170ms cubic-bezier(0.2, 0.8, 0.2, 1), transform 170ms cubic-bezier(0.2, 0.8, 0.2, 1);
}
.map-orb-pop-enter-from, .map-orb-pop-leave-to { opacity:0; transform:translateY(-6px) scale(0.96); }
.map-region {
  display:inline-flex; align-items:center; gap:6px;
  padding:4px 10px; border-radius:999px;
  background:rgba(12, 29, 21, 0.56) !important;
  backdrop-filter:blur(8px);
  border:1px solid rgba(255, 255, 255, 0.14) !important;
  color:rgba(244, 252, 247, 0.92) !important;
  font-size:11.5px; font-weight:500; font-variant-numeric:tabular-nums;
  white-space:nowrap; max-width:100%; box-shadow:none !important;
}
.map-region-label { min-width:0; overflow:hidden; text-overflow:ellipsis; }
.map-region-coords { flex-shrink:0; white-space:nowrap; overflow:visible; opacity:0.92; }
.map-position-message { margin:0; padding:8px 12px; border-radius:12px; background:var(--command-frost); color:var(--command-ink); }
.command-map .map-key { flex-wrap:wrap; border-radius:12px; gap:6px 12px; padding:6px 11px; font-size:12px; }
.command-map .map-key i { flex:none; margin-inline-end:4px; border:1px solid var(--command-line); }
.map-hover-card { position:absolute; z-index:4; pointer-events:none; width:max-content; min-width:min(212px, 90%); max-width:calc(100% - 16px);
  max-height:calc(100% - 16px); overflow:hidden; padding:9px 11px; border:1px solid var(--command-line);
  border-radius:12px; background:var(--command-frost); color:var(--command-ink); box-shadow:0 5px 18px #182e2250; }
.map-hover-card > div { display:flex; align-items:center; justify-content:space-between; gap:14px; }
.map-hover-card strong { overflow:hidden; white-space:nowrap; text-overflow:ellipsis; max-width:200px; }
.map-hover-card span { flex:none; font-size:12px; padding:2px 7px; border-radius:12px; color:var(--forest); background:#49ae7024; }
.map-hover-card p { margin:5px 0 0; white-space:nowrap; font-size:13px; font-variant-numeric:tabular-nums; }
.map-hover-card b { color:#b33026; }
.is-dark .map-hover-card b { color:#ffa9a2; }
.command-map.is-dark .dock-badge.has-risk { color:#ffda9b; background:#634225; }
.map-hover-enter-active,.map-hover-leave-active { transition:opacity 140ms ease,transform 140ms ease; }
.map-hover-enter-from,.map-hover-leave-to { opacity:0; transform:translateY(4px); }
@media (max-width:360px) {
  .map-hover-card p { font-size:11.5px; }
  .dock-btn { padding-inline:8px; }
}
@media (max-width:900px) {
  .map-orb-grid { grid-template-columns:repeat(2, minmax(0, 1fr)); }
  .map-search :deep(input) { font-size:16px; min-height:44px; }
}
@media (pointer:coarse) {
  .dock-btn { min-height:40px; }
}
@media (prefers-reduced-motion:reduce) {
  .map-hover-enter-active,.map-hover-leave-active,.map-orb-pop-enter-active,.map-orb-pop-leave-active,.dock-btn { transition:none; }
}
</style>
