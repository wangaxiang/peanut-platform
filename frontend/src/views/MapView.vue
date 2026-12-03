<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Box, MapLocation, Moon, Plus, Sunny } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import maplibregl from 'maplibre-gl'
import MapboxDraw from '@mapbox/mapbox-gl-draw'
import { basemapName, imagery } from '../api/basemap'
import { createEvent, createField, deleteEvent, deleteField, getEvents, getField, updateEvent, updateField } from '../api/fields'
import { getDeviceMap } from '../api/iot'
import { useAuthStore } from '../stores/auth'
import { useFields } from '../stores/fields'
import FarmEventForm from '../components/FarmEventForm.vue'
import FieldDetail from '../components/FieldDetail.vue'
import FieldForm from '../components/FieldForm.vue'
import FieldList from '../components/FieldList.vue'
import { addDeviceMarkers, removeDeviceMarkers } from '../components/deviceMapMarkers'

const props = defineProps({ initialFieldId: Number, initialDeviceLayer: Boolean, dark: Boolean })
const emit = defineEmits(['toggle-theme', 'field-change', 'field-deleted', 'copilot'])
const fields = useFields()
const auth = useAuthStore()
const canWrite = computed(() => !auth.enabled || ['ADMIN', 'OPERATOR'].includes(auth.user?.role))
const canDelete = computed(() => !auth.enabled || auth.user?.role === 'ADMIN')
const mapElement = ref(null)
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
const deviceLoading = ref(false)
const deviceNotice = ref('')
const deviceError = ref('')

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
    properties: { id: field.id },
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
    const text=[field.name,field.currentGrowthStage].filter(Boolean).join(' · ')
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
        sources: { imagery },
        layers: [
          { id: 'map-background', type: 'background', paint: { 'background-color': '#425747' } },
          { id: 'imagery', type: 'raster', source: 'imagery',
            paint: { 'raster-saturation': -0.16, 'raster-brightness-max': 0.9 } },
        ],
      },
    })
    map.addControl(new maplibregl.NavigationControl({ showCompass: false }), 'top-right')
    draw = new MapboxDraw({ displayControlsDefault: false })
    map.addControl(draw, 'top-right')
    map.on('load', () => {
      map.addSource('fields', { type: 'geojson', data: fieldCollection() })
      map.addLayer({ id: 'field-fill', type: 'fill', source: 'fields',
        paint: { 'fill-color': '#8ae9a2', 'fill-opacity': 0.28 } })
      map.addLayer({ id: 'field-line', type: 'line', source: 'fields',
        paint: { 'line-color': '#9bffad', 'line-width': 2 } })
      map.addLayer({ id: 'field-selected', type: 'fill', source: 'fields', filter: selectedFilter(),
        paint: { 'fill-color': '#ffe77d', 'fill-opacity': 0.39 } })
      map.addLayer({ id: 'field-selected-line', type: 'line', source: 'fields', filter: selectedFilter(),
        paint: { 'line-color': '#ffe77d', 'line-width': 3 } })
      map.addSource('field-labels',{type:'geojson',data:{type:'FeatureCollection',features:[]}})
      map.addLayer({id:'field-labels',type:'symbol',source:'field-labels',
        layout:{'icon-image':['get','label'],'icon-padding':3,'icon-anchor':'center'}})
      updateLabels()
      map.on('mouseenter', 'field-fill', () => { if (!drawing.value) map.getCanvas().style.cursor = 'pointer' })
      map.on('mouseleave', 'field-fill', () => { if (!drawing.value) map.getCanvas().style.cursor = '' })
      map.on('click', 'field-fill', event => {
        if (drawing.value || fieldForm.value) return
        const row = fields.mapRows.find(field => field.id === event.features[0].properties.id)
        if (row) selectField(row, false)
      })
      mapReady.value = true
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
watch([mapReady, () => fields.mapRows], () => {
  if (!mapReady.value || !props.initialFieldId || initialFieldOpened || selected.value) return
  const field = fields.mapRows.find(row => row.id === props.initialFieldId)
  if (field) {
    initialFieldOpened = true
    selectField(field)
  }
  else if (fields.stats) listError.value = '找不到所选地块。'
})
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
onBeforeUnmount(() => {
  clearTimeout(keywordTimer)
  deviceRequest++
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
    await Promise.all([loadList(), fields.loadOverview()])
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
  const camera = map.cameraForBounds(bounds, {
    padding: mapElement.value.clientWidth > 850
      ? { top: 105, left: 285, bottom: 65, right: 345 }
      : { top: 125, left: 28, bottom: 110, right: 28 },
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
  if (!await confirmRemoval(`删除「${field.name}」及其农事记录？`)) return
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
    <main class="map-workspace" :class="{ 'field-device-layer': deviceLayer }" aria-label="地块地图">
        <div ref="mapElement" class="map-canvas"></div>
        <div class="command-map-tools" role="group" aria-label="地图工具">
          <div class="command-map-stat"><MapLocation aria-hidden="true" /><span>地块总数 <strong>{{ fields.stats?.totalCount ?? '—' }}</strong> 块</span></div>
          <div class="command-map-stat"><span>种植面积 <strong>{{ formattedArea }}</strong> 亩</span></div>
          <button class="map-primary" type="button" :disabled="!mapReady || drawing || fieldForm" v-if="!auth.enabled || auth.user?.role === 'ADMIN'" @click="startDrawing">
            <Plus aria-hidden="true" /> 绘制地块
          </button>
          <button type="button" :aria-pressed="deviceLayer" :disabled="!mapReady || drawing || fieldForm"
            @click="deviceLayer = !deviceLayer"><Box aria-hidden="true" /> 设备图层</button>
          <button type="button" :aria-pressed="dark" @click="emit('toggle-theme')">
            <component :is="dark ? Sunny : Moon" aria-hidden="true" />{{ dark ? '浅色地图' : '暗绿指挥模式' }}
          </button>
        </div>
        <FieldList :fields="fields.rows" :selected-id="selected?.id" :loading="fields.loading"
          :total="fields.total" :page="page" v-model:keyword="keyword"
          @update:page="changePage" @select="selectField" />
        <div class="map-caption"><span class="map-dot"></span>{{ basemapName }}</div>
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
        <FieldDetail @copilot="emit('copilot')" :field="selected" :events="events" :total="eventTotal" :page="eventPage"
          :loading="eventsLoading" :error="eventLoadError" @close="closeDetails" @edit="editField"
          @add-event="openEventForm()" @edit-event="openEventForm" @delete-event="removeEvent" @delete="removeField"
          :can-write="canWrite" :can-delete="canDelete" @change-page="loadEventPage" />
        <div class="map-key" aria-label="地图图例">
          <span><i></i> 已登记地块</span><span><i></i> 已选中</span>
        </div>
    </main>
    <FieldForm :model-value="fieldForm" :field="editing" :saving="fieldSaving" :error="fieldError"
      :preserve-values="redrawingBoundary" @update:model-value="setFieldForm" @submit="saveField" @redraw="redrawBoundary" />
    <FarmEventForm v-model="eventForm" :event="editingEvent" :saving="eventSaving" :error="eventError" @submit="saveEvent" />
  </div>
</template>
