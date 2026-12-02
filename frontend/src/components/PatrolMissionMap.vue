<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import maplibre from 'maplibre-gl'
import { useAuthStore } from '../stores/auth'
import { imagery } from '../api/basemap'
import { waypointCollection } from '../composables/patrolRoute'

const props=defineProps({geometry:Object,points:Array,flight:Object,ndvi:Boolean})
const emit=defineEmits(['waypoint'])
const auth=useAuthStore(), element=ref(), error=ref('')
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
      map.addLayer({id:'ndvi',type:'raster',source:'ndvi',paint:{'raster-opacity':0.89,'raster-resampling':'nearest'}},'route-line')
    }
  }
  const coordinates=props.geometry?.coordinates[0]??points
  if(fit&&coordinates.length) {
    const bounds=coordinates.reduce((box,point)=>box.extend(point),new maplibre.LngLatBounds())
    map.fitBounds(bounds,{padding:75,maxZoom:17.8,duration:0})
  }
}
onMounted(()=>{
  try {
    map=new maplibre.Map({container:element.value,center:[115.6107,36.1367],zoom:14,
      transformRequest:url=>{
        const target=new URL(url,location.origin)
        return target.origin===location.origin&&target.pathname.startsWith('/api/patrol/flights/')&&auth.accessToken
          ? {url,headers:{Authorization:'Bearer '+auth.accessToken}} : {url}
      },
      style:{version:8,sources:{imagery,field:{type:'geojson',data:empty()},
        route:{type:'geojson',data:empty()},waypoints:{type:'geojson',data:empty()}},layers:[
        {id:'background',type:'background',paint:{'background-color':'#233c31'}},
        {id:'imagery',type:'raster',source:'imagery'},
        {id:'field-fill',type:'fill',source:'field',paint:{'fill-color':'#35cf91','fill-opacity':0.22}},
        {id:'field-outline',type:'line',source:'field',paint:{'line-color':'#8af1b2','line-width':2}},
        {id:'route-line',type:'line',source:'route',paint:{'line-color':'#ffd77c','line-width':3}},
        {id:'route-points',type:'circle',source:'waypoints',paint:{'circle-radius':4,'circle-color':'#fff1b1','circle-stroke-width':1,'circle-stroke-color':'#334534'}},
      ]}})
    map.addControl(new maplibre.NavigationControl({showCompass:false}))
    map.on('load',()=>{ready=true;update(true)})
    map.on('click',event=>emit('waypoint',[event.lngLat.lng,event.lngLat.lat]))
    map.on('error',event=>{if(event.sourceId==='ndvi')error.value='NDVI 切片暂时无法读取'})
    resize=new ResizeObserver(()=>map.resize())
    resize.observe(element.value)
  } catch { error.value='地图无法初始化，请检查浏览器 WebGL 支持' }
})
watch(()=>props.geometry,()=>update(true))
watch(()=>[props.points,props.flight,props.ndvi],()=>update())
onBeforeUnmount(()=>{resize?.disconnect();map?.remove()})
</script>
<template>
  <div class="mission-map-shell">
    <div ref="element" class="mission-map" aria-label="卫星影像、航线与 NDVI 地图"></div>
    <p v-if="error" class="mission-map-error" role="alert">{{ error }}</p>
  </div>
</template>
