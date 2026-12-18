<script setup>
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import maplibre from 'maplibre-gl'
import { Aim, ArrowRight, Brush, CircleCheck, Close, Crop, Fold, RefreshLeft, Setting, View } from '@element-plus/icons-vue'
import { ElPopover, ElSelectV2, ElSlider } from 'element-plus'
import { imagery, labels, labelLayer, basemapName } from '../api/basemap'
import { useAuthStore } from '../stores/auth'
import { addMetricScale, mapMotion } from '../composables/mapNavigation'
import { levels, levelNames, number, palettes, rateFields } from '../api/prescriptions'

const props = defineProps({ record: Object, zones: Object, context: Object, editable: Boolean, dirty: Boolean, busy: Boolean,
  canUndo: Boolean, highlight: String, selected: Number, progress: Number })
const emit = defineEmits(['select','paint','brush-start','boundary','multiply','undo','reset','save','highlight'])
const canvas = ref(), numberCanvas = ref(), layerCard = ref(null), error = ref(''), overlayError = ref(''), hover = ref(null)
const opacity = ref(72), showNumbers = ref(false), ndvi = ref(false), pests = ref(false), soils = ref(false)
const cellPixels = ref(0)
const canShowNumbers = computed(()=>cellPixels.value>=30)
const editMode = ref(false)
const mode = ref('select'), brush = ref('medium'), edge = ref('lower'), multiplier = ref(1), expanded = ref(false)
const auth = useAuthStore()
const colors = computed(() => palettes[props.record.mapType])
const templateHintDismissed = ref(false)
const showTemplateHint = computed(() => {
  if (templateHintDismissed.value || (props.record.flightId && props.record.sourceMode!=='template_manual')) return false
  const features = props.zones?.features
  return !!features?.length && features.every(({properties})=>properties.rate_level===features[0].properties.rate_level)
})
const patrolLink = computed(() => '#/patrol/missions?' + new URLSearchParams({view:'flights',fieldId:props.record.fieldId}))
const gridOptions = computed(()=>props.zones?.features.map(({properties})=>({ value:properties.zone_id, label:'分区 #'+properties.zone_id })))
const cells = computed(()=>new Map((props.zones?.features || []).map(f=>[f.properties.zone_id,f.properties])))
let map, observer, ready = false, stroke, layerFlight, dataFrame, brushFrame
function toggleEditing() {
  editMode.value = !editMode.value
  mode.value = 'select'
  if (!editMode.value) emit('select',undefined)
}
const collection = features => ({ type:'FeatureCollection', features })
const geo = data => ({ type:'geojson', data: data || collection([]) })
const point = (lng,lat,properties={}) => ({ type:'Feature', geometry:{ type:'Point',coordinates:[lng,lat] }, properties })
const showLayer = (id,value) => map.setLayoutProperty(id,'visibility',value?'visible':'none')
const idExpr = ['get','zone_id']

function fieldData() {
  const geometry = props.context?.field?.geometry
  return collection(geometry ? [{ type:'Feature', geometry, properties:{} }] : [])
}
function fit() {
  if (!ready) return
  const bounds = new maplibre.LngLatBounds()
  const visit = coordinates => { if (!coordinates?.length) return; if (typeof coordinates[0]==='number') bounds.extend(coordinates); else coordinates.forEach(visit) }
  const shape = props.context?.field?.geometry
  if (shape) visit(shape.coordinates)
  else props.zones?.features.forEach(z=>visit(z.geometry.coordinates))
  if (!bounds.isEmpty()) map.fitBounds(bounds,{ padding:38, maxZoom:18.5, duration:Math.min(mapMotion(),350) })
}
function drawZones() {
  if (!ready) return
  const features = props.zones?.features || []
  map.getSource('zones').setData(collection(features))
  drawProgress()
}
function updateCellPixels() {
  const unitsPerMeter=maplibre.MercatorCoordinate.fromLngLat(map.getCenter()).meterInMercatorCoordinateUnits()
  cellPixels.value=props.record.gridSizeM*unitsPerMeter*512*2**map.getZoom()
}
function drawLabels() {
  if (!ready || !showNumbers.value || !canShowNumbers.value) return
  const surface=numberCanvas.value
  const width=canvas.value.clientWidth, height=canvas.value.clientHeight
  const ratio=Math.min(window.devicePixelRatio,2)
  const pixelWidth=Math.round(width*ratio), pixelHeight=Math.round(height*ratio)
  if(surface.width!==pixelWidth || surface.height!==pixelHeight) {
    surface.width=pixelWidth
    surface.height=pixelHeight
  }
  const ctx=surface.getContext('2d')
  ctx.setTransform(ratio,0,0,ratio,0,0)
  ctx.clearRect(0,0,width,height)
  ctx.font='600 10px system-ui, sans-serif'
  ctx.textAlign='center'
  ctx.textBaseline='middle'
  const bounds=map.getBounds(), placed=new Map()
  const seen=new Set()
  for(const feature of map.queryRenderedFeatures({layers:['grid-fill']})){
    const id=feature.properties.zone_id
    if(seen.has(id))continue
    seen.add(id)
    const p=cells.value.get(id)
    if(!p || !Number.isFinite(p.center_lng) || !Number.isFinite(p.center_lat))continue
    const center=[p.center_lng,p.center_lat]
    if(!bounds.contains(center))continue
    const {x,y}=map.project(center)
    const label = props.record.mapType==='spray'
      ? number(p.dose_per_mu,p.dose_per_mu<1?1:0)+(p.dose_unit?.split('/')[0] || '')
      : number(rateFields.fertilize.reduce((sum,[k])=>sum+p[k],0))
    const textWidth=Math.min(ctx.measureText(label).width,cellPixels.value-8,54)
    const badgeWidth=textWidth+4
    if(x<badgeWidth/2 || x>width-badgeWidth/2 || y<7 || y>height-7)continue
    const column=Math.floor(x/64), row=Math.floor(y/64)
    const nearby=[]
    for(let dx=-1;dx<=1;dx++)for(let dy=-1;dy<=1;dy++){
      const bucket=placed.get((column+dx)+','+(row+dy))
      if(bucket)nearby.push(...bucket)
    }
    if(nearby.some(b=>Math.abs(y-b.y)<16 && Math.abs(x-b.x)<(badgeWidth+b.width)/2+2))continue
    const key=column+','+row
    if(!placed.has(key))placed.set(key,[])
    placed.get(key).push({x,y,width:badgeWidth})
    ctx.fillStyle='rgba(255,255,255,.78)'
    ctx.beginPath()
    ctx.roundRect(x-badgeWidth/2,y-7,badgeWidth,14,3)
    ctx.fill()
    ctx.fillStyle='#123c2b'
    ctx.fillText(label,x,y,textWidth)
  }
}
function drawProgress() {
  if (!ready) return
  const features = props.zones?.features || []
  const active = features.filter(z=>z.properties.rate_level!=='skip')
  const area = active.reduce((sum,z)=>sum+z.properties.area_mu,0)
  const target = (props.record.status==='executed'?100:props.progress || 0)*area/100
  let covered = 0
  const highlighted = []
  if (target>0 && ['executing','executed'].includes(props.record.status)) {
    for (const feature of active) {
      covered+=feature.properties.area_mu
      if (covered>target+1e-7) break
      highlighted.push(feature)
    }
  }
  map.getSource('completed').setData(collection(highlighted))
}
function drawContext() {
  if (!ready) return
  map.getSource('field').setData(fieldData())
  map.getSource('pests').setData(collection((props.context?.pest?.hotspots || []).map(p=>point(p.lng,p.lat,{label:p.name,simulated:p.simulated}))))
  map.getSource('soil').setData(collection((props.context?.soilPoints || []).map(p=>point(p.lng,p.lat,{label:p.deviceName,simulated:p.source==='simulated'}))))
  fit()
}
function drawLayers() {
  if (!ready) return
  showLayer('pest-points',pests.value)
  showLayer('soil-points',soils.value)
  map.setPaintProperty('grid-fill','fill-opacity',props.highlight
    ? ['case',['==',['get','rate_level'],props.highlight],opacity.value/100,0.16] : opacity.value/100)
  map.setFilter('selected',['==',idExpr,props.selected || -1])
  const next = ndvi.value ? props.record.flightId : undefined
  if (next===layerFlight) return
  if (map.getLayer('ndvi')) map.removeLayer('ndvi')
  if (map.getSource('ndvi')) map.removeSource('ndvi')
  layerFlight=next
  overlayError.value=''
  if (next) {
    map.addSource('ndvi',{ type:'raster',tiles:[location.origin+'/api/patrol/flights/'+next+'/ndvi/tiles/{z}/{x}/{y}.png'],tileSize:256 })
    map.addLayer({ id:'ndvi',type:'raster',source:'ndvi',paint:{'raster-opacity':0.7,'raster-resampling':'nearest'} },'grid-fill')
  }
}
const hit = (x,y) => map.queryRenderedFeatures([x,y],{layers:['grid-fill']})[0]?.properties.zone_id
const position = event => { const box=canvas.value.getBoundingClientRect(); return [event.clientX-box.left,event.clientY-box.top] }
function brushMove(x,y) {
  const [px,py]=stroke.last, steps=Math.max(1,Math.ceil(Math.hypot(x-px,y-py)/5)), ids=[]
  for(let i=1;i<=steps;i++){
    const id=hit(px+(x-px)*i/steps,py+(y-py)*i/steps)
    if (id!=null && !stroke.ids.has(id)) {stroke.ids.add(id);ids.push(id)}
  }
  stroke.last=[x,y]
  if (ids.length) emit('paint',ids,brush.value)
}
function down(event) {
  if (!ready || !editMode.value || !props.editable || props.busy || mode.value!=='brush' || !event.isPrimary || event.button!==0) return
  const coords=position(event)
  if (hit(...coords)==null) return
  event.preventDefault()
  event.stopPropagation()
  stroke={ pointer:event.pointerId,last:coords,ids:new Set() }
  hover.value=null
  emit('brush-start')
  map.getCanvas().setPointerCapture(event.pointerId)
  brushMove(...coords)
}
function move(event) {
  if (!ready) return
  const [x,y]=position(event)
  if (stroke?.pointer===event.pointerId) {
    event.preventDefault()
    stroke.target=[x,y]
    if (!brushFrame) brushFrame=requestAnimationFrame(()=>{
      brushFrame=undefined
      if(stroke?.target) brushMove(...stroke.target)
    })
    return
  }
  if (event.pointerType==='touch') return
  const id=hit(x,y)
  const p=cells.value.get(id)
  map.getCanvas().style.cursor=p && editMode.value ? (mode.value==='brush'?'crosshair':'pointer') : ''
  if (!p) { hover.value=null; return }
  const width=canvas.value.clientWidth
  const height=canvas.value.clientHeight
  const card=layerCard.value
  const tipWidth=Math.min(208,width-16)
  const tipHeight=168
  let left=Math.max(8,Math.min(x+12,width-tipWidth-8))
  let top=Math.max(8,Math.min(y+12,height-tipHeight-32))
  if (card && left+tipWidth+8>card.offsetLeft && top+tipHeight+8>card.offsetTop) {
    if (card.offsetLeft-tipWidth-8>=8) left=card.offsetLeft-tipWidth-8
    else top=Math.max(8,card.offsetTop-tipHeight-8)
  }
  hover.value={p,x:left,y:top}
}
function end(event) {
  if(stroke?.pointer!==event.pointerId)return
  if(brushFrame){cancelAnimationFrame(brushFrame);brushFrame=undefined}
  if(stroke.target)brushMove(...stroke.target)
  stroke=undefined
}
function keyboard(event) {
  const typing = event.target?.closest?.('input,textarea,select,[contenteditable="true"]')
  if (!typing && editMode.value && props.editable && !props.busy && (event.ctrlKey || event.metaKey) && event.key.toLowerCase()==='z' && props.canUndo) {
    event.preventDefault(); emit('undo')
  }
}
onMounted(()=>{
  try {
    map=new maplibre.Map({ container:canvas.value, center:[115.61,36.13],zoom:14,
      transformRequest(url) { const target=new URL(url,location.origin); return target.origin===location.origin &&
        target.pathname.startsWith('/api/patrol/flights/') && auth.accessToken ? {url,headers:{Authorization:'Bearer '+auth.accessToken}} : {url} },
      style:{ version:8,
        sources:{ imagery,labels,field:geo(),zones:geo(),completed:geo(),pests:geo(),soil:geo() },
        layers:[
          {id:'background',type:'background',paint:{'background-color':'#183c30'}},
          {id:'imagery',type:'raster',source:'imagery'},labelLayer,
          {id:'grid-fill',type:'fill',source:'zones',paint:{'fill-color':['match',['get','rate_level'],...levels.flatMap((level,i)=>[level,colors.value[i]]),colors.value[0]],'fill-opacity':0.72}},
          {id:'grid-line',type:'line',source:'zones',paint:{'line-color':'#21483b','line-opacity':0.52,'line-width':0.65}},
          {id:'field-outline',type:'line',source:'field',paint:{'line-color':'#d9ffeb','line-width':2}},
          {id:'completion',type:'line',source:'completed',paint:{'line-color':'#00f7e8','line-width':2}},
          {id:'selected',type:'line',source:'zones',filter:['==',idExpr,-1],paint:{'line-color':'#fff','line-width':3}},
          ...[['pest-points','pests','#fb7556'],['soil-points','soil','#54c4ee']].map(([id,source,color])=>({
            id,type:'circle',source,layout:{visibility:'none'},paint:{'circle-radius':6,'circle-color':['case',['boolean',['get','simulated'],false],'#786b89',color],
              'circle-stroke-color':'#fff','circle-stroke-width':1.5}
          })),
        ]} })
    map.addControl(new maplibre.NavigationControl({showCompass:false}),'top-right')
    addMetricScale(map,'bottom-left')
    map.once('style.load',()=>{ready=true;drawZones();drawContext();drawLayers();updateCellPixels()})
    map.on('zoom',updateCellPixels)
    map.on('moveend',updateCellPixels)
    map.on('render',drawLabels)
    map.on('error',event=>{if(event.sourceId==='ndvi')overlayError.value='NDVI 切片暂时无法读取'})
    map.on('click',event=>{
      if (!ready || !editMode.value || !props.editable || mode.value!=='select') return
      const cell=hit(event.point.x,event.point.y)
      if (cell!=null) emit('select',cell)
    })
    const surface=map.getCanvas()
    surface.addEventListener('pointerdown',down,{capture:true,passive:false})
    surface.addEventListener('pointermove',move,{passive:false})
    surface.addEventListener('pointerup',end)
    surface.addEventListener('pointercancel',end)
    surface.addEventListener('lostpointercapture',end)
    surface.addEventListener('pointerleave',()=>hover.value=null)
    observer=new ResizeObserver(()=>map.resize()); observer.observe(canvas.value)
    window.addEventListener('keydown',keyboard)
  } catch { error.value='地图无法初始化，请检查浏览器 WebGL 支持。可打开「微调分区」搜索网格。' }
})
watch(()=>props.zones,()=>{
  if(!dataFrame)dataFrame=requestAnimationFrame(()=>{dataFrame=undefined;drawZones()})
})
watch(()=>props.editable, editable=>{
  if(!editable && editMode.value) toggleEditing()
})
watch(showNumbers,()=>map?.triggerRepaint())
watch(()=>props.context,drawContext)
watch(()=>[props.progress,props.record.status],drawProgress)
watch(()=>[opacity.value,ndvi.value,pests.value,soils.value,props.highlight,props.selected],drawLayers)
onBeforeUnmount(()=>{
  if(dataFrame)cancelAnimationFrame(dataFrame)
  if(brushFrame)cancelAnimationFrame(brushFrame)
  observer?.disconnect();map?.remove();window.removeEventListener('keydown',keyboard)
})
</script>

<template>
  <section class="ps-card ps-map-card" aria-label="交互处方图">
    <header class="ps-map-top">
      <div class="ps-map-heading"><strong>处方地图</strong><span>{{ basemapName }} · {{ record.gridSizeM }} m 网格</span></div>
      <div v-if="editable" class="ps-map-heading-actions">
        <span v-if="dirty" class="ps-unsaved" role="status">未保存改动</span>
        <button type="button" class="ps-icon-action" :aria-expanded="editMode" :disabled="busy || (editMode && dirty)" @click="toggleEditing">
          <Aim aria-hidden="true" />{{ editMode ? '完成微调' : '微调分区' }}
        </button>
      </div>
    </header>
    <Transition name="ps-fade">
      <div v-if="editable && editMode" class="ps-map-tools" aria-label="地图编辑工具">
        <div class="ps-edit-mode" role="group" aria-label="分区编辑模式">
          <button type="button" class="ps-icon-action" :aria-pressed="mode==='select'" @click="mode='select'"><Aim />点选微调</button>
          <button type="button" class="ps-icon-action" :aria-pressed="mode==='brush'" @click="mode='brush'"><Brush />画笔涂抹</button>
        </div>
        <el-select v-if="mode==='brush'" v-model="brush" class="botanical-select ps-map-select ps-brush-select" aria-label="画笔档位"><el-option v-for="l in levels" :key="l" :value="l" :label="levelNames[record.mapType][l]" /></el-select>
        <el-select-v2 v-else class="botanical-select ps-grid-picker" :model-value="selected" :options="gridOptions" filterable
          placeholder="搜索分区号" aria-label="搜索分区号" @change="emit('select',$event)" />
        <el-popover trigger="click" :width="216" popper-class="ps-popover">
          <template #reference><button type="button" class="ps-icon-action" :disabled="busy"><Crop />地边处理</button></template>
          <label class="ps-control-label">一键地边处理
            <el-select v-model="edge" class="botanical-select ps-map-select" aria-label="地边处理方式"><el-option value="lower" label="地边降一档" /><el-option value="skip" :label="'地边'+levelNames[record.mapType].skip" /></el-select>
          </label>
          <el-button type="primary" @click="emit('boundary',edge)">应用到地边</el-button>
        </el-popover>
        <el-popover trigger="click" :width="225" popper-class="ps-popover">
          <template #reference><button type="button" class="ps-icon-action" :disabled="busy"><Setting />全局倍率</button></template>
          <label class="ps-control-label">用量倍率 {{ multiplier.toFixed(2) }}×
            <el-slider v-model="multiplier" aria-label="用量倍率" :min="0.8" :max="1.2" :step="0.05" />
          </label>
          <el-button type="primary" @click="emit('multiply',multiplier);multiplier=1">应用倍率</el-button>
        </el-popover>
        <button type="button" class="ps-icon-action ps-compact-action" :disabled="!canUndo || busy" title="Ctrl+Z" @click="emit('undo')"><RefreshLeft />撤销</button>
        <button type="button" class="ps-icon-action ps-compact-action" :disabled="busy || !record.originalZones" @click="emit('reset')">恢复推荐</button>
        <button type="button" class="ps-icon-action ps-action-primary" :disabled="!dirty || busy" @click="emit('save')"><CircleCheck />保存修改</button>
      </div>
    </Transition>
    <div class="ps-map-frame">
      <div ref="canvas" class="ps-map" aria-label="地块处方卫星地图"></div>
      <canvas v-show="showNumbers && canShowNumbers" ref="numberCanvas" class="ps-map-numbers" aria-hidden="true"></canvas>
      <p v-if="showNumbers && !canShowNumbers" class="ps-map-zoom-hint" role="status">放大地图即可查看每格用量数值</p>
      <p v-if="error || overlayError" class="ps-map-error" role="status">{{ error || overlayError }}</p>
      <div v-if="hover" class="ps-map-hover" :style="{left:hover.x+'px',top:hover.y+'px'}">
        <strong>分区 #{{ hover.p.zone_id }} · {{ number(hover.p.area_mu,3) }} 亩</strong>
        <span>NDVI {{ number(hover.p.ndvi_mean,2) }}</span>
        <span v-for="[key,label] in rateFields[record.mapType]" :key="key">{{ label }} {{ number(hover.p[key],2) }} {{ key==='dose_per_mu'?hover.p.dose_unit:key==='water_l_per_mu'?'L/亩':'kg/亩' }}</span>
        <small>{{ hover.p.reason }}</small>
      </div>
      <div ref="layerCard" class="ps-layer-card" :class="{ 'is-expanded': expanded }">
        <button type="button" class="ps-icon-action" :aria-expanded="expanded" @click="expanded=!expanded"><component :is="expanded?Fold:View" />图层与图例</button>
        <Transition name="ps-fade">
          <div v-if="expanded" class="ps-layer-body">
            <label>分区透明度 {{ opacity }}% <el-slider v-model="opacity" aria-label="分区透明度" :min="30" :max="95" /></label>
            <div class="ps-layer-options">
              <label><input v-model="showNumbers" type="checkbox">格子数值</label>
              <label><input v-model="ndvi" type="checkbox" :disabled="!record.flightId">NDVI 影像</label>
              <label><input v-model="pests" type="checkbox" :disabled="!context?.pest?.hotspots?.length">病虫害热点</label>
              <label><input v-model="soils" type="checkbox" :disabled="!context?.soilPoints?.length">土壤传感器</label>
            </div>
            <div class="ps-legend" aria-label="按档位高亮">
              <button v-for="(l,i) in levels" :key="l" type="button" :aria-pressed="highlight===l" @click="emit('highlight',highlight===l?undefined:l)">
                <i :style="{background:colors[i]}"></i>{{ levelNames[record.mapType][l] }}
              </button>
            </div>
            <small v-if="record.status==='executing'">青色描边按已报告进度估算</small>
          </div>
        </Transition>
      </div>
    </div>
    <Transition name="ps-fade">
      <div v-if="showTemplateHint" class="ps-map-template-hint">
        <p>当前为均匀网格 · <a :href="patrolLink">前往无人机巡田 <ArrowRight aria-hidden="true" /></a></p>
        <button type="button" class="ps-icon-action" aria-label="关闭均匀网格提示" @click="templateHintDismissed=true"><Close aria-hidden="true" /></button>
      </div>
    </Transition>
  </section>
</template>
