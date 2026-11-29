<script setup>
import { h, onBeforeUnmount, onMounted, ref, render, watch } from 'vue'
import { Aim, Box, Cloudy, Monitor, Odometer } from '@element-plus/icons-vue'
import maplibre from 'maplibre-gl'
import { imagery } from '../api/basemap'

const props=defineProps({fields:{type:Array,required:true},devices:{type:Array,required:true},selectedId:Number})
const emit=defineEmits(['select'])
const canvas=ref()
const failure=ref(false)
let map,observer,ready=false,markers=[],signature
const icons={drone:Aim,dock:Box,weather_station:Cloudy}
const label=row=>row.name+' · '+(row.online?'在线':'离线')

function update() {
  if(!ready) return
  const fields=props.fields.map(field=>({type:'Feature',geometry:field.geometry,properties:{name:field.name}}))
  map.getSource('plots').setData({type:'FeatureCollection',features:fields})
  const visible=props.devices.filter(row=>row.longitude!=null&&row.latitude!=null)
  const bounds=new maplibre.LngLatBounds()
  for(const field of fields) for(const ring of field.geometry.coordinates) for(const point of ring) bounds.extend(point)
  removeMarkers()
  const counts=new Map()
  for(const row of visible) {
    const coordinates=[row.longitude,row.latitude]
    const key=coordinates.join(',')
    const index=counts.get(key)??0
    counts.set(key,index+1)
    bounds.extend(coordinates)
    const button=document.createElement('button')
    button.type='button'
    button.className='iot-map-marker'
    button.dataset.deviceId=row.id
    button.dataset.online=row.online
    button.dataset.source=row.locationSource
    button.title=row.name
    button.setAttribute('aria-label',label(row))
    button.addEventListener('click',()=>emit('select',row.id))
    const icon=icons[row.type]??(row.type.includes('sensor')?Odometer:Monitor)
    render(h(icon,{width:18,height:18,'aria-hidden':true}),button)
    const radius=index?Math.ceil(index/8)*31:0
    const angle=(index-1)*Math.PI/4
    const marker=new maplibre.Marker({element:button,offset:[Math.cos(angle)*radius,Math.sin(angle)*radius]})
      .setLngLat(coordinates).addTo(map)
    markers.push({marker,button,row})
  }
  select()
  const key=JSON.stringify([props.fields.map(row=>row.id),visible.map(row=>[row.id,row.longitude,row.latitude])])
  if(signature!==key && !bounds.isEmpty()) {
    signature=key
    map.fitBounds(bounds,{padding:48,maxZoom:16,duration:0})
  }
}
function select() {
  for(const {button,row} of markers) button.setAttribute('aria-pressed',String(row.id===props.selectedId))
}
function removeMarkers() {
  for(const {marker,button} of markers){render(null,button);marker.remove()}
  markers=[]
}
onMounted(()=>{
  try {
    map=new maplibre.Map({
      container:canvas.value,center:[115.61,36.14],zoom:10,attributionControl:{compact:true},
      style:{version:8,sources:{imagery,plots:{type:'geojson',data:{type:'FeatureCollection',features:[]}}},
        layers:[
          {id:'background',type:'background',paint:{'background-color':'#e2e9ec'}},
          {id:'imagery',type:'raster',source:'imagery'},
          {id:'plots-fill',type:'fill',source:'plots',paint:{'fill-color':'#2563eb','fill-opacity':.18}},
          {id:'plots-outline',type:'line',source:'plots',paint:{'line-color':'#60a5fa','line-width':3}},
        ]},
    })
    map.addControl(new maplibre.NavigationControl({showCompass:false}))
    map.on('load',()=>{ready=true;update()})
    observer=new ResizeObserver(()=>map.resize())
    observer.observe(canvas.value)
  } catch { failure.value=true }
})
watch([()=>props.fields,()=>props.devices],update)
watch(()=>props.selectedId,()=>{
  select()
  const target=markers.find(({row})=>row.id===props.selectedId)
  if(target&&!map.getBounds().contains(target.marker.getLngLat())) map.jumpTo({center:target.marker.getLngLat()})
})
onBeforeUnmount(()=>{observer?.disconnect();removeMarkers();map?.remove()})
</script>

<template>
  <p v-if="failure" class="monitor-error" role="alert">地图暂不可用，可从设备列表查看位置和详情。</p>
  <div v-show="!failure" ref="canvas" class="iot-location-canvas" role="region" aria-label="地块设备地图"></div>
</template>
