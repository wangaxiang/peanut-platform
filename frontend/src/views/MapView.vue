<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Aim, Box, Close, FirstAidKit, Location, MapLocation, Moon, Plus, Search, Sunny } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import maplibregl from 'maplibre-gl'
import MapboxDraw from '@mapbox/mapbox-gl-draw'
import { basemapName, imagery, labels, labelLayer } from '../api/basemap'
import { createEvent, createField, deleteEvent, deleteField, getEvents, getField, getMapMetrics, lookupRegion, searchPlaces, updateEvent, updateField } from '../api/fields'
import { getDeviceMap } from '../api/iot'
import { getPestMap, getPestSpread, getPestStress, pestError } from '../api/pest'
import { addPestSpread, addPestStressMarkers } from '../composables/pestRiskLayers'
import { addPestMarkers } from '../composables/pestMapMarkers'
import { useAuthStore } from '../stores/auth'
import { useFields } from '../stores/fields'
import FarmEventForm from '../components/FarmEventForm.vue'
import FieldDetail from '../components/FieldDetail.vue'
import FieldForm from '../components/FieldForm.vue'
import FieldList from '../components/FieldList.vue'
import { addDeviceMarkers, removeDeviceMarkers } from '../components/deviceMapMarkers'

import { addMetricScale, mapMotion, useMapPosition } from '../composables/mapNavigation'

const props = defineProps({ initialFieldId: Number, initialDeviceLayer: Boolean, initialPestLayer: Boolean, initialPestPoint: Array, dark: Boolean })
const emit = defineEmits(['toggle-theme', 'field-change', 'field-deleted', 'copilot'])
const fields = useFields()
const auth = useAuthStore()
const canWrite = computed(() => !auth.enabled || ['ADMIN', 'OPERATOR'].includes(auth.user?.role))
const canDelete = computed(() => !auth.enabled || auth.user?.role === 'ADMIN')
const mapElement = ref(null)
const orbDock = ref(null), orbTrigger = ref(null), toolsOpen = ref(false)
const panelTop = ref(80), showLabels = ref(true)
const query = ref(''), results = ref([]), searching = ref(false), searchMessage = ref('')
const center = ref(null), region = ref('')
let mapResizeObserver, regionTimer, regionRequest = 0, regionKey
const { locatePosition, positionMessage, positionPending } = useMapPosition(() => map)
const hasActiveLayers = computed(() => deviceLayer.value || pestLayer.value || theme.value !== 'standard' || props.dark || !showLabels.value)

function toggleTools() {
  toolsOpen.value = !toolsOpen.value
}
function closeTools(restoreFocus = false) {
  if (!toolsOpen.value) return
  toolsOpen.value = false
  if (restoreFocus) orbTrigger.value?.focus()
}
function dismissTools(event) {
  if (toolsOpen.value && !orbDock.value?.contains(event.target)) closeTools()
}
function handleToolsKeydown(event) {
  if (toolsOpen.value && event.key === 'Escape') {
    event.stopPropagation()
    closeTools(true)
  }
}
function runLocatePosition() {
  closeTools()
  locatePosition()
}

function updateCenter() {
  center.value = map.getCenter().wrap()
}

function updateRegion() {
  updateCenter()
  const { lng, lat } = center.value
  const key = lng.toFixed(2) + ',' + lat.toFixed(2)
  if (key === regionKey) return
  regionKey = key
  region.value = ''
  const request = ++regionRequest
  clearTimeout(regionTimer)
  regionTimer = setTimeout(async () => {
    try {
      const place = await lookupRegion(Number(lng.toFixed(2)), Number(lat.toFixed(2)))
      if (request === regionRequest) region.value = place?.label || ''
    } catch {
      if (request === regionRequest) {
        regionKey = null
        region.value = ''
      }
    }
  }, 800)
}

function jumpToPlace(longitude, latitude) {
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
  } catch {
    searchMessage.value = '地点搜索暂不可用，请稍后重试或输入经纬度。'
  } finally {
    searching.value = false
  }
}

function resetView() {
  closeTools()
  if (selected.value) return locate(selected.value)
  const bounds = new maplibregl.LngLatBounds()
  for (const field of fields.mapRows) {
    for (const point of field.geometry.coordinates[0]) bounds.extend(point)
  }
  if (bounds.isEmpty()) map.flyTo({ center: [115.6107, 36.1367], zoom: 14.8, duration: mapMotion() })
  else fitFields(bounds)
}

watch(showLabels, visible => {
  if (mapReady.value) map.setLayoutProperty('place-labels', 'visibility', visible ? 'visible' : 'none')
})
const mapReady = ref(false)
const mapFailure = ref('')
const drawing = ref(false)
const keyword = ref('')
const page = ref(0)
const selected = ref(null)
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
watch(() => props.initialPestLayer, enabled => { if (enabled) pestLayer.value = true })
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
const theme = ref('standard')
const hover = ref(null)
const unknownColor = '#aeb8b6'
const themes = {
  standard: { label:'标准边界', legend:[['已登记地块','#8ae9a2']] },
  stage: { label:'生育期分布', legend:[
    ['待播种','#aab7c6'],['苗期','#9fd885'],['花针期','#eed169'],['结荚期','#43c299'],['饱果期','#4d91bb'],['收获期','#e99f58'],
  ] },
  moisture: { label:'墒情旱涝(%FC)', legend:[['偏旱 <60%','#e08f46'],['适宜 60–90%','#48b67d'],['偏湿 >90%','#57a8e7'],['暂无数据',unknownColor]] },
  ndvi: { label:'NDVI长势', legend:[['低 <0.30','#e47065'],['中 0.30–<0.60','#eebc52'],['高 ≥0.60','#56c784'],['暂无数据',unknownColor]] },
  alerts: { label:'活动告警', legend:[['无活动告警','#66bb93'],['1–2 条','#f2a642'],['3 条及以上','#ee6b64'],['暂无数据',unknownColor]] },
}
const hoverField = computed(()=>hover.value && fields.mapRows.find(row=>row.id===hover.value.id))
const hoverMetrics = computed(()=>mapMetrics.value.get(hover.value?.id))
const numeric = (value,digits=1,unit='') => Number.isFinite(value) ? value.toFixed(digits)+unit : '暂无'
const displayStage=stage=>stage==='未播种'?'待播种':stage
function plotBands(field) {
  const metrics=mapMetrics.value.get(field.id)
  const fc=metrics?.relativeFcPct, mean=metrics?.ndviStats?.mean, count=metrics?.activeAlertCount
  return {
    stage: themes.stage.legend.findIndex(([label])=>label===displayStage(field.currentGrowthStage)),
    moisture: !Number.isFinite(fc)?3:fc<60?0:fc<=90?1:2,
    ndvi: !Number.isFinite(mean)?3:mean<0.3?0:mean<0.6?1:2,
    alerts: count==null?3:count===0?0:count<3?1:2,
  }
}
const fillLayer = key => key==='standard'?'field-fill':'field-fill-'+key
function applyTheme() {
  if(!mapReady.value) return
  for (const key of Object.keys(themes)) {
    map.setPaintProperty(fillLayer(key),'fill-opacity',key===theme.value?(key==='standard'?0.28:0.54):0)
  }
  map.setPaintProperty('field-selected','fill-opacity',theme.value==='standard'?0.39:0)
}
function moveHover(event) {
  if(drawing.value||fieldForm.value||openPestPopups.size||pointerOverPopup||event.originalEvent?.pointerType==='touch') return
  const id=event.features[0]?.properties.id
  if(!id) return
  hover.value={id,x:Math.max(8,Math.min(event.point.x+12,mapElement.value.clientWidth-246)),
    y:Math.max(8,Math.min(event.point.y+12,mapElement.value.clientHeight-126))}
}
let metricsTimer, metricsRequest=0
async function refreshMetrics() {
  const current=++metricsRequest
  try {
    const result=await getMapMetrics()
    if(current===metricsRequest) mapMetrics.value=new Map(result.map(row=>[row.fieldId,row]))
  } catch { /* Keep the last successful snapshot if the refresh is interrupted. */ }
}
function diagnoseSelected() {
  if(selected.value) emit('copilot',selected.value)
}

const formattedArea = computed(() => fields.stats
  ? Number(fields.stats.totalAreaMu).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
  : '—')
const listError = ref('')
let map
let draw
let draft
let eventRequest = 0
let keywordTimer
let deviceMarkers = []
let devicePopup
let deviceRequest = 0
let initialFieldOpened = false
const labelImages = new Map()

const fieldCollection = () => ({
  type: 'FeatureCollection',
  features: fields.mapRows.map(field => ({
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
        sources: { imagery, labels },
        layers: [
          { id: 'map-background', type: 'background', paint: { 'background-color': '#425747' } },
          { id: 'imagery', type: 'raster', source: 'imagery',
            paint: { 'raster-saturation': -0.16, 'raster-brightness-max': 0.9 } },
          labelLayer,
        ],
      },
    })
    map.addControl(new maplibregl.NavigationControl({ showCompass: false }), 'top-right')
    addMetricScale(map)
    map.on('move', updateCenter)
    map.on('moveend', updateRegion)
    map.on('click', () => closeTools())
    map.on('dragstart', () => closeTools())
    mapResizeObserver = new ResizeObserver(() => map.resize())
    mapResizeObserver.observe(mapElement.value)
    document.addEventListener('pointerdown', dismissTools, true)
    document.addEventListener('keydown', handleToolsKeydown)
    draw = new MapboxDraw({ displayControlsDefault: false })
    map.addControl(draw, 'top-right')
    map.on('load', () => {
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
        if (drawing.value || fieldForm.value || (map.getLayer('pest-spread-fill') &&
          map.queryRenderedFeatures(event.point, { layers: ['pest-spread-fill'] }).length)) return
        const row = fields.mapRows.find(field => field.id === event.features[0].properties.id)
        if (row) selectField(row, false)
      })
      mapReady.value = true
      updateRegion()
      if (selected.value) locate(selected.value)
    })
    map.on('draw.create', event => {
      discardDraft()
      draft = event.features[0]
      drawing.value = false
      if (!redrawingBoundary.value) editing.value = null
      fieldError.value = ''
      fieldForm.value = true
    })
    map.on('draw.modechange', event => {
      if (event.mode !== 'draw_polygon') {
        drawing.value = false
        resumeAfterCancelledRedraw()
      }
    })
  } catch {
    mapFailure.value = '地图无法初始化，请检查浏览器是否支持 WebGL。'
  }
})

watch(() => fields.mapRows, () => {
  map?.getSource('fields')?.setData(fieldCollection())
  updateLabels()
})
watch(mapMetrics,()=>map?.getSource('fields')?.setData(fieldCollection()))
watch(theme,applyTheme)
watch([drawing,fieldForm],()=>{ hover.value=null })
watch([mapReady, () => fields.mapRows], () => {
  if (!mapReady.value || !props.initialFieldId || initialFieldOpened || selected.value) return
  const field = fields.mapRows.find(row => row.id === props.initialFieldId)
  if (field) {
    initialFieldOpened = true
    selectField(field, !props.initialPestPoint)
    if (props.initialPestPoint) map.easeTo({ center: props.initialPestPoint, zoom: Math.max(17, map.getZoom()) })
  }
  else if (fields.stats) listError.value = '找不到所选地块。'
})
watch([mapReady, () => props.initialPestPoint], ([ready, point]) => {
  if (ready && point && !props.initialFieldId) map.easeTo({ center: point, zoom: Math.max(17, map.getZoom()) })
}, { flush: 'post' })
watch(() => selected.value?.id, () => {
  if (!mapReady.value) return
  for (const layer of ['field-selected', 'field-selected-line']) map.setFilter(layer, selectedFilter())
})
watch(keyword, () => {
  clearTimeout(keywordTimer)
  keywordTimer = setTimeout(() => {
    page.value = 0
    loadList()
  }, 230)
})
watch([mapReady, deviceLayer, drawing, fieldForm, () => selected.value?.id], loadDevices)
watch([mapReady, pestLayer, drawing, fieldForm, () => selected.value?.id], async () => {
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
const stopPestRiskLayers = watch([mapReady, pestLayer, spreadLayer, drawing, fieldForm, () => selected.value?.id], async (_, __, cleanup) => {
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
  devicePopup?.remove()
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
  devicePopup = new maplibregl.Popup({ offset: 21, className: 'field-device-map-popup' })
    .setLngLat(coordinates).setDOMContent(body).addTo(map)
}

async function refreshFields() {
  try {
    await Promise.all([loadList(), fields.loadOverview(), refreshMetrics()])
  } catch (error) {
    listError.value = message(error, '无法获取地块统计，请重试。')
  }
}

async function loadList() {
  listError.value = ''
  try {
    await fields.loadList(keyword.value, page.value)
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
  closeTools()
  if (!redrawingBoundary.value) {
    closeDetails()
    editing.value = null
  }
  draw.changeMode('draw_polygon')
  drawing.value = true
  map.getCanvas().focus()
}

function finishDrawing() {
  const ring = draw.getAll().features.find(feature => feature.id !== draft?.id)?.geometry.coordinates[0]
  if (!ring || ring.length < 5) {
    ElMessage.warning('请至少标记三个边界点。')
    return
  }
  draw.changeMode('simple_select')
  drawing.value = false
}

function cancelDrawing() {
  draw.trash()
  drawing.value = false
  resumeAfterCancelledRedraw()
}

function resumeAfterCancelledRedraw() {
  if (!redrawingBoundary.value) return
  if (editing.value || draft) fieldForm.value = true
  else redrawingBoundary.value = false
}

function locate(field) {
  if (!mapReady.value) return
  const ring = field.geometry.coordinates[0]
  const bounds = ring.reduce((box, point) => box.extend(point), new maplibregl.LngLatBounds(ring[0], ring[0]))
  fitFields(bounds)
}

function fitFields(bounds) {
  const camera = map.cameraForBounds(bounds, {
    padding: mapElement.value.clientWidth > 850
      ? { top: panelTop.value, left: 270, bottom: 65, right: 324 }
      : { top: panelTop.value, left: 28, bottom: 110, right: 28 },
    maxZoom: 17,
  })
  if (camera) map.flyTo({ ...camera, duration: matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 320 })
}

async function selectField(field, center = true) {
  if (drawing.value) cancelDrawing()
  selected.value = field
  emit('field-change', field)
  if (center) locate(field)
  events.value = []
  eventTotal.value = 0
  loadEventPage(0)
  try {
    const detail = await getField(field.id)
    if (selected.value?.id === field.id) {
      selected.value = detail
      emit('field-change', detail)
    }
  } catch (error) {
    if (selected.value?.id === field.id) ElMessage.error(message(error, '无法读取地块详情。'))
  }
}

function closeDetails() {
  selected.value = null
  eventRequest++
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
  fieldForm.value = false
  redrawingBoundary.value = true
  startDrawing()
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

async function saveEvent(values) {
  const id = selected.value?.id
  if (!id) return
  eventSaving.value = true
  eventError.value = ''
  try {
    const event = editingEvent.value
    const record = event ? await updateEvent(id, event.id, values) : await createEvent(id, values)
    eventForm.value = false
    if (selected.value?.id === id) {
      if (!event && values.eventType === 'sow' && !selected.value.sowDate) {
        const detail = await getField(id)
        if (selected.value?.id === id) {
          selected.value = detail
          emit('field-change', detail)
        }
      }
      if (selected.value?.id !== id) return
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
    <main class="map-workspace" :style="{'--map-panels-top': panelTop + 'px'}" :class="{ 'field-device-layer': deviceLayer }"
      aria-label="地块地图" @pointerover="mapPointerOver">
        <div ref="mapElement" class="map-canvas"></div>
        <div ref="orbDock" class="map-orb-dock">
          <button ref="orbTrigger" type="button" class="map-orb-btn" :class="{ 'is-open': toolsOpen }"
            :aria-expanded="toolsOpen" aria-controls="map-toolbox-panel"
            :title="toolsOpen ? '收起地图工具箱' : '展开地图工具箱'"
            :aria-label="toolsOpen ? '收起地图工具箱' : '展开地图工具箱'"
            @click="toggleTools">
            <Close v-if="toolsOpen" aria-hidden="true" />
            <svg v-else viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9"
              stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M12 3 3 7.5 12 12l9-4.5L12 3Z" />
              <path d="M3 12l9 4.5 9-4.5" />
              <path d="M3 16.5 12 21l9-4.5" />
            </svg>
            <span v-if="hasActiveLayers && !toolsOpen" class="map-orb-dot" aria-hidden="true"></span>
          </button>
          <Transition name="map-orb-pop">
            <section v-if="toolsOpen" id="map-toolbox-panel" class="map-orb-panel" role="group" aria-label="地图工具">
              <div class="map-orb-head">
                <div class="map-orb-stats">
                  <span class="command-map-stat"><MapLocation aria-hidden="true" />地块 <strong>{{ fields.stats?.totalCount ?? '—' }}</strong> 块</span>
                  <span class="command-map-stat">面积 <strong>{{ formattedArea }}</strong> 亩</span>
                </div>
                <button class="map-primary map-orb-draw" type="button" :disabled="!mapReady || drawing || fieldForm"
                  v-if="!auth.enabled || auth.user?.role === 'ADMIN'" @click="startDrawing">
                  <Plus aria-hidden="true" /> 绘制地块
                </button>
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
              <div class="map-orb-section">
                <span class="map-orb-label">图层与定位</span>
                <small v-if="spreadNotice" role="status" class="pest-spread-notice">{{ spreadNotice }}</small>
                <div class="map-orb-grid">
                  <button type="button" :aria-pressed="deviceLayer" :disabled="!mapReady || drawing || fieldForm"
                    @click="deviceLayer = !deviceLayer"><Box aria-hidden="true" /> 设备图层</button>
                  <button type="button" :aria-pressed="pestLayer" :disabled="!mapReady || drawing || fieldForm"
                    @click="pestLayer = !pestLayer"><FirstAidKit aria-hidden="true" /> 病虫害图层</button>
                  <button v-if="pestLayer" type="button" :aria-pressed="spreadLayer" :disabled="!mapReady || drawing || fieldForm"
                    @click="spreadLayer = !spreadLayer"><MapLocation aria-hidden="true" /> 风向传播扇区</button>
                  <button type="button" :disabled="!mapReady" :aria-pressed="showLabels" @click="showLabels = !showLabels">
                    <MapLocation aria-hidden="true" /> 地名路网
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
        <FieldList :fields="fields.rows" :metrics="mapMetrics" :selected-id="selected?.id" :loading="fields.loading"
          :total="fields.total" :page="page" v-model:keyword="keyword"
          @update:page="changePage" @select="selectField" />
        <div class="map-caption map-region">
          <span class="map-dot"></span><span>{{ region || basemapName }}</span>
          <span v-if="center">{{ center.lng.toFixed(5) }}, {{ center.lat.toFixed(5) }}</span>
        </div>
        <p v-if="positionMessage || searchMessage" class="map-position-message" role="status">{{ searchMessage || positionMessage }}</p>
        <div v-if="deviceLoading || deviceNotice || deviceError" class="field-device-tools">
          <span v-if="deviceLoading" role="status">正在读取设备…</span>
          <span v-else-if="deviceNotice" role="status">{{ deviceNotice }}</span>
          <span v-if="deviceError" role="alert">{{ deviceError }} <button type="button" @click="loadDevices">重试</button></span>
        </div>
        <div v-if="listError" class="map-notice map-error" role="alert">
          {{ listError }} <button type="button" @click="refreshFields">重试</button>
        </div>
        <div v-if="mapFailure" class="map-notice map-error" role="alert">{{ mapFailure }}</div>
        <div v-if="drawing" class="map-notice drawing-notice" role="status">
          <span>沿地块边缘依次点击拐点，避免边界交叉。</span>
          <button type="button" @click="finishDrawing">完成绘制</button>
          <button type="button" @click="cancelDrawing">取消绘制</button>
        </div>
        <FieldDetail @copilot="diagnoseSelected" :field="selected" :events="events" :total="eventTotal" :page="eventPage"
          :loading="eventsLoading" :error="eventLoadError" @close="closeDetails" @edit="editField"
          @add-event="openEventForm()" @edit-event="openEventForm" @delete-event="removeEvent" @delete="removeField"
          :can-write="canWrite" :can-delete="canDelete" @change-page="loadEventPage" />
        <div class="map-key" aria-label="地图图例">
          <span v-for="[label,color] in themes[theme].legend" :key="label"><i :style="{background:color}"></i>{{ label }}</span>
          <span v-if="selected"><i style="background:#ffe77d"></i>已选中</span>
        </div>
        <Transition name="map-hover">
          <aside v-if="hoverField" class="map-hover-card" :style="{left:hover.x+'px',top:hover.y+'px'}" role="tooltip">
            <strong>{{ hoverField.name }}</strong>
            <p>{{ numeric(Number(hoverField.areaMu),2) }} 亩 · {{ hoverField.variety || '品种未登记' }} · {{ displayStage(hoverField.currentGrowthStage) }}</p>
            <p>墒情 {{ numeric(hoverMetrics?.relativeFcPct,1,'% FC') }}<span v-if="hoverMetrics?.moistureSource==='simulated'">（模拟）</span> · 地温 {{ numeric(hoverMetrics?.soilTempC,1,' °C') }}</p>
            <p>NDVI {{ numeric(hoverMetrics?.ndviStats?.mean,2) }} · 活动告警 {{ hoverMetrics?.activeAlertCount ?? '暂无' }}</p>
          </aside>
        </Transition>
    </main>
    <FieldForm :model-value="fieldForm" :field="editing" :saving="fieldSaving" :error="fieldError"
      :preserve-values="redrawingBoundary" @update:model-value="setFieldForm" @submit="saveField" @redraw="redrawBoundary" />
    <FarmEventForm v-model="eventForm" :event="editingEvent" :saving="eventSaving" :error="eventError" @submit="saveEvent" />
  </div>
</template>

<style scoped>
.map-orb-dock { position:absolute; top:18px; left:18px; z-index:7; }
.map-orb-btn {
  position:relative; width:48px; height:48px; border-radius:50%; padding:0;
  display:grid; place-items:center; cursor:pointer;
  color:#f4fcf7; background:linear-gradient(145deg, #1d7a56, #114c35);
  border:1.5px solid rgba(255, 255, 255, 0.34);
  box-shadow:0 10px 26px rgba(10, 35, 24, 0.38), inset 0 1px 0 rgba(255, 255, 255, 0.24);
  transition:transform 170ms ease, box-shadow 170ms ease;
}
.map-orb-btn svg { width:21px; height:21px; }
.map-orb-btn:hover { transform:translateY(-1px) scale(1.06); box-shadow:0 14px 30px rgba(10, 35, 24, 0.44), inset 0 1px 0 rgba(255, 255, 255, 0.28); }
.map-orb-btn:active { transform:scale(0.95); }
.map-orb-btn.is-open { box-shadow:0 0 0 4px rgba(21, 97, 68, 0.24), 0 10px 26px rgba(10, 35, 24, 0.38); }
.map-orb-dot {
  position:absolute; top:2px; right:2px; width:10px; height:10px; border-radius:50%;
  background:#f59e0b; border:2px solid #fff; box-shadow:0 1px 4px rgba(0, 0, 0, 0.28);
}
.map-orb-panel {
  position:absolute; top:58px; left:0; width:min(412px, calc(100vw - 36px));
  max-height:calc(100dvh - 175px); overflow-y:auto;
  display:grid; gap:12px; padding:14px; border-radius:18px;
  color:var(--command-ink); background:var(--command-frost); border:1px solid var(--command-line);
  box-shadow:0 16px 40px rgba(10, 31, 22, 0.3); backdrop-filter:blur(14px);
  transform-origin:top left;
}
.map-orb-panel button {
  display:inline-flex; align-items:center; justify-content:center; gap:5px;
  min-height:36px; padding:6px 10px; border-radius:10px;
  border:1px solid var(--command-line); color:var(--command-ink); background:transparent;
  font-size:13px; font-weight:600; cursor:pointer;
  transition:transform 150ms ease, background 150ms ease, opacity 150ms ease;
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
.map-orb-draw { flex:0 0 auto; white-space:nowrap; padding:6px 12px; }
.map-orb-section { display:grid; gap:7px; }
.map-orb-label { font-size:11.5px; font-weight:700; letter-spacing:0.04em; color:var(--command-muted); }
.map-orb-grid { display:grid; grid-template-columns:repeat(3, minmax(0, 1fr)); gap:6px; }
.map-search { position:relative; display:flex; gap:6px; width:100%; min-width:0; }
.map-search > button[type=submit] { flex:0 0 38px; padding:0; }
.map-search-results {
  position:absolute; top:calc(100% + 6px); left:0; right:0; z-index:3;
  display:grid; gap:4px; max-height:200px; overflow-y:auto; padding:6px;
  border-radius:12px; border:1px solid var(--command-line);
  background:var(--command-frost); box-shadow:0 10px 26px rgba(12, 42, 30, 0.28); backdrop-filter:blur(12px);
}
.map-search-results button { justify-content:flex-start; text-align:left; }
.map-themes { display:flex; flex-wrap:wrap; gap:6px; }
.map-themes button { flex:0 0 auto; white-space:nowrap; border-radius:999px; min-height:32px; padding:4px 11px; font-size:12.5px; }
.command-map.is-dark .map-orb-btn {
  border-color:rgba(110, 231, 183, 0.45);
  box-shadow:0 10px 26px rgba(0, 0, 0, 0.5), 0 0 0 1px rgba(110, 231, 183, 0.16);
}
.command-map.is-dark .map-orb-panel button[aria-pressed=true] {
  background:rgba(110, 231, 183, 0.22); border-color:rgba(110, 231, 183, 0.46); color:#eafff2;
}
.map-orb-pop-enter-active, .map-orb-pop-leave-active {
  transition:opacity 180ms cubic-bezier(0.2, 0.8, 0.2, 1), transform 180ms cubic-bezier(0.2, 0.8, 0.2, 1);
}
.map-orb-pop-enter-from, .map-orb-pop-leave-to { opacity:0; transform:translateY(-6px) scale(0.94); }
.map-region { gap:6px; font-variant-numeric:tabular-nums; white-space:nowrap; max-width:calc(100% - 36px); }
.map-region span:nth-child(2) { overflow:hidden; text-overflow:ellipsis; }
.map-region a { color:inherit; font-size:.68rem; }
.map-position-message { position:absolute; bottom:80px; left:18px; z-index:4; margin:0; max-width:calc(100% - 36px); padding:8px 12px; border-radius:12px; background:var(--command-frost); color:var(--command-ink); }
.command-map .map-key { inset:auto auto 48px 18px; flex-wrap:wrap; max-width:calc(100% - 36px); border-radius:14px; gap:6px 12px; }
.command-map .map-key i { flex:none; margin-inline-end:4px; border:1px solid var(--command-line); }
.map-hover-card { position:absolute; z-index:4; pointer-events:none; width:234px; padding:9px 11px; border:1px solid var(--command-line);
  border-radius:12px; background:var(--command-frost); color:var(--command-ink); box-shadow:0 5px 18px #182e2250; }
.map-hover-card p { margin:3px 0 0; font-size:.78rem; }
.map-hover-enter-active,.map-hover-leave-active { transition:opacity 140ms ease,transform 140ms ease; }
.map-hover-enter-from,.map-hover-leave-to { opacity:0; transform:translateY(4px); }
@media (max-width:900px) {
  .map-orb-grid { grid-template-columns:repeat(2, minmax(0, 1fr)); }
  .command-map .map-key { left:9px; bottom:55px; max-width:calc(100% - 18px); }
  .map-region { bottom:24px; }
  .map-search :deep(input) { font-size:16px; min-height:44px; }
}
@media (prefers-reduced-motion:reduce) {
  .map-hover-enter-active,.map-hover-leave-active,.map-orb-pop-enter-active,.map-orb-pop-leave-active { transition:none; }
}
</style>
