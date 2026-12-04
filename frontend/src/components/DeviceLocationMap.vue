<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import maplibre from 'maplibre-gl'
import { imagery, labels, labelLayer } from '../api/basemap'
import { addDeviceMarkers, removeDeviceMarkers } from './deviceMapMarkers'

import MapNavigationButtons from './MapNavigationButtons.vue'
import { addMetricScale, mapMotion, useMapPosition } from '../composables/mapNavigation'

const props=defineProps({fields:{type:Array,required:true},devices:{type:Array,required:true},selectedId:Number,pickable:Boolean,pickedLocation:Object})
const emit=defineEmits(['select','pick'])
const canvas=ref()
const failure=ref(false)
let map,observer,ready=false,markers=[],signature,homeBounds,pickedMarker
const { locatePosition, positionMessage, positionPending } = useMapPosition(() => map)
function resetView() {
  if (!ready) return
  if (homeBounds && !homeBounds.isEmpty()) map.fitBounds(homeBounds,{padding:48,maxZoom:16,duration:mapMotion()})
  else map.flyTo({center:[115.61,36.14],zoom:10,duration:mapMotion()})
}

function update() {
  if(!ready) return
  const fields=props.fields.map(field=>({type:'Feature',geometry:field.geometry,properties:{name:field.name}}))
  map.getSource('plots').setData({type:'FeatureCollection',features:fields})
  const visible=props.devices.filter(row=>row.longitude!=null&&row.latitude!=null)
  const bounds=new maplibre.LngLatBounds()
  for(const field of fields) for(const ring of field.geometry.coordinates) for(const point of ring) bounds.extend(point)
  removeDeviceMarkers(markers)
  for(const row of visible) bounds.extend([row.longitude,row.latitude])
  homeBounds=bounds
  markers=addDeviceMarkers(map,visible,row=>emit('select',row.id))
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
function showPickedLocation() {
  pickedMarker?.remove()
  if (ready && props.pickedLocation) {
    pickedMarker = new maplibre.Marker({ color: '#156144' })
      .setLngLat([props.pickedLocation.lng, props.pickedLocation.lat]).addTo(map)
  }
}
onMounted(()=>{
  try {
    map=new maplibre.Map({
      container:canvas.value,center:[115.61,36.14],zoom:10,attributionControl:{compact:true},
      style:{version:8,sources:{imagery,labels,plots:{type:'geojson',data:{type:'FeatureCollection',features:[]}}},
        layers:[
          {id:'background',type:'background',paint:{'background-color':'#425747'}},
          {id:'imagery',type:'raster',source:'imagery',paint:{'raster-saturation':-0.16,'raster-brightness-max':0.9}},
          {id:'plots-fill',type:'fill',source:'plots',paint:{'fill-color':'#59bc83','fill-opacity':.18}},
          labelLayer,
          {id:'plots-outline',type:'line',source:'plots',paint:{'line-color':'#9bffad','line-width':3}},
        ]},
    })
    map.addControl(new maplibre.NavigationControl({showCompass:false}))
    addMetricScale(map)
    map.on('load',()=>{ready=true;update();showPickedLocation()})
    map.on('click',({lngLat})=>{if(props.pickable) emit('pick',lngLat)})
    observer=new ResizeObserver(()=>map.resize())
    observer.observe(canvas.value)
  } catch { failure.value=true }
})
watch([()=>props.fields,()=>props.devices],update)
watch(()=>props.pickedLocation, showPickedLocation)
watch(()=>props.selectedId,()=>{
  select()
  const target=markers.find(({row})=>row.id===props.selectedId)
  if(target&&!map.getBounds().contains(target.marker.getLngLat())) map.jumpTo({center:target.marker.getLngLat()})
})
onBeforeUnmount(()=>{observer?.disconnect();pickedMarker?.remove();removeDeviceMarkers(markers);map?.remove()})
</script>

<template>
  <p v-if="failure" class="monitor-error" role="alert">地图暂不可用，可从设备列表查看位置和详情。</p>
  <div v-show="!failure" class="device-location-shell">
    <div ref="canvas" class="iot-location-canvas" role="region" aria-label="地块设备地图"></div>
    <MapNavigationButtons :message="positionMessage" :pending="positionPending" @reset="resetView" @locate="locatePosition" />
  </div>
</template>
