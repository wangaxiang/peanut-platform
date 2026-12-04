<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import maplibre from 'maplibre-gl'
import { ElSlider } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { imagery, labels, labelLayer } from '../api/basemap'
import { waypointCollection } from '../composables/patrolRoute'

import MapNavigationButtons from './MapNavigationButtons.vue'
import { addMetricScale, mapMotion, useMapPosition } from '../composables/mapNavigation'

const props=defineProps({geometry:Object,points:Array,flight:Object,ndvi:Boolean})
const emit=defineEmits(['waypoint'])
const auth=useAuthStore(), element=ref(), error=ref('')
const opacity=ref(89)
const { locatePosition, positionMessage, positionPending } = useMapPosition(() => map)
const empty=()=>({type:'FeatureCollection',features:[]})
const feature=geometry=>({type:'Feature',properties:{},geometry})
let map, ready=false, resize, overlay
function update(fit=false) {
  if(!ready) return
  const points=props.points??[]
  map.getSource('field').setData(props.geometry?feature(props.geometry):empty())
  map.getSource('waypoints').setData(waypointCollection(points))
  map.getSource('route').setData(points.length>1?feature({type:'LineString',coordinates:points}):empty())
  const url=props.ndvi&&props.flight?.ndviTileUrl
  if(url!==overlay) {
    if(map.getLayer('ndvi')) map.removeLayer('ndvi')
    if(map.getSource('ndvi')) map.removeSource('ndvi')
    overlay=url
    error.value=''
    if(url) {
      const target=new URL(url,location.origin)
      if(target.origin!==location.origin||!target.pathname.startsWith('/api/patrol/flights/')) {
        error.value='NDVI 图层地址无效'
        return
      }
      map.addSource('ndvi',{type:'raster',url:target.href,tileSize:256})
      map.addLayer({id:'ndvi',type:'raster',source:'ndvi',paint:{'raster-opacity':opacity.value / 100,'raster-resampling':'nearest'}},'place-labels')
    }
  }
  if(fit) resetView(0)
}
function resetView(duration=mapMotion()) {
  if(!ready) return
  const coordinates=props.geometry?.coordinates[0]??props.points??[]
  if (!coordinates.length) {
    map.flyTo({center:[115.6107,36.1367],zoom:14,duration})
    return
  }
  const bounds=coordinates.reduce((box,point)=>box.extend(point),new maplibre.LngLatBounds())
  map.fitBounds(bounds,{padding:65,maxZoom:17.8,duration})
}
onMounted(()=>{
  try {
    map=new maplibre.Map({container:element.value,center:[115.6107,36.1367],zoom:14,
      transformRequest:url=>{
        const target=new URL(url,location.origin)
        return target.origin===location.origin&&target.pathname.startsWith('/api/patrol/flights/')&&auth.accessToken
          ? {url,headers:{Authorization:'Bearer '+auth.accessToken}} : {url}
      },
      style:{version:8,sources:{imagery,labels,field:{type:'geojson',data:empty()},
        route:{type:'geojson',data:empty()},waypoints:{type:'geojson',data:empty()}},layers:[
        {id:'background',type:'background',paint:{'background-color':'#233c31'}},
        {id:'imagery',type:'raster',source:'imagery'},
        {id:'field-fill',type:'fill',source:'field',paint:{'fill-color':'#35cf91','fill-opacity':0.22}},
        {id:'field-outline',type:'line',source:'field',paint:{'line-color':'#8af1b2','line-width':2}},
        labelLayer,
        {id:'route-line',type:'line',source:'route',paint:{'line-color':'#ffd77c','line-width':3}},
        {id:'route-points',type:'circle',source:'waypoints',paint:{'circle-radius':4,'circle-color':'#fff1b1','circle-stroke-width':1,'circle-stroke-color':'#334534'}},
      ]}})
    map.addControl(new maplibre.NavigationControl({showCompass:false}))
    addMetricScale(map,'bottom-left')
    map.on('load',()=>{ready=true;update(true)})
    map.on('click',event=>emit('waypoint',[event.lngLat.lng,event.lngLat.lat]))
    map.on('error',event=>{if(event.sourceId==='ndvi')error.value='NDVI 切片暂时无法读取'})
    resize=new ResizeObserver(()=>map.resize())
    resize.observe(element.value)
  } catch { error.value='地图无法初始化，请检查浏览器 WebGL 支持' }
})
watch(()=>props.geometry,()=>update(true))
watch(()=>[props.points,props.flight,props.ndvi],()=>update())
watch(opacity, value => { if (map?.getLayer('ndvi')) map.setPaintProperty('ndvi','raster-opacity',value / 100) })
onBeforeUnmount(()=>{resize?.disconnect();map?.remove()})
</script>
<template>
  <div class="mission-map-shell">
    <div ref="element" class="mission-map" aria-label="卫星影像、航线与 NDVI 地图"></div>
    <MapNavigationButtons :message="positionMessage" :pending="positionPending" @reset="resetView()" @locate="locatePosition" />
    <aside v-if="ndvi && flight?.ndviTileUrl" class="mission-ndvi-key" aria-label="NDVI 长势图例">
      <strong>NDVI 长势</strong>
      <div class="mission-ndvi-band" aria-hidden="true"></div>
      <div class="mission-ndvi-grades"><span>胁迫 &lt;0.3</span><span>中等 0.3–0.6</span><span>良好 ≥0.6</span></div>
      <label for="ndvi-opacity">不透明度 <b>{{ opacity }}%</b></label>
      <el-slider id="ndvi-opacity" v-model="opacity" :show-tooltip="false" aria-label="NDVI 不透明度" />
    </aside>
    <p v-if="error" class="mission-map-error" role="alert">{{ error }}</p>
  </div>
</template>

<style scoped>
.mission-ndvi-key { position:absolute; z-index:1; left:13px; bottom:36px; width:min(250px,calc(100% - 26px)); padding:11px 14px 7px; border:1px solid #6ee7b344; border-radius:13px; background:#0c1c15ed; color:#f5fbf7; font-size:.76rem; font-variant-numeric:tabular-nums; }
.mission-ndvi-band { height:6px; margin-block:6px; border-radius:8px; background:linear-gradient(90deg,#dc3a35 33.3%,#e9b631 33.3% 66.6%,#309e58 66.6%); }
.mission-ndvi-grades { display:grid; grid-template-columns:repeat(3, minmax(0, 1fr)); gap:4px; text-align:center; white-space:nowrap; font-size:.72rem; }
.mission-ndvi-key label { display:flex; align-items:center; justify-content:space-between; gap:6px; margin-top:8px; }
.mission-ndvi-key :deep(.el-slider) { --el-slider-main-bg-color:#8ae4a9; }
@media (max-width: 1280px) { .mission-ndvi-key { bottom:auto; top:72px; } }
</style>
