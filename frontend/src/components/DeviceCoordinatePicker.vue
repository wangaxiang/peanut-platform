<script setup>
import { computed, ref, watch } from 'vue'
import { getField } from '../api/fields'
import { inField } from '../composables/patrolRoute'
import DeviceLocationMap from './DeviceLocationMap.vue'

const props = defineProps({ fieldId: { type: Number, required: true }, autoCenter: Boolean })
const longitude = defineModel('longitude', { type: Number })
const latitude = defineModel('latitude', { type: Number })
const visible = ref(false)
const field = ref(null)
const error = ref('')
let request = 0

let autoPoint
watch(() => props.fieldId, async id => {
  const current = ++request
  field.value = null
  error.value = ''
  try {
    const value = await getField(id)
    if (current !== request) return
    field.value=value
    if (props.autoCenter && (longitude.value==null || latitude.value==null
      || (longitude.value===autoPoint?.lng && latitude.value===autoPoint?.lat))) useCenter()
  } catch {
    if (current === request) error.value = '无法加载地块地图，请重试或手动输入坐标'
  }
},{immediate:true})
const pin = computed(() => Number.isFinite(longitude.value) && Number.isFinite(latitude.value) ?
  [{ id: -1, name: '安装位置', longitude: longitude.value, latitude: latitude.value, locationSource: 'device' }] : [])
function useCenter() {
  const polygon=field.value?.geometry
  const ring=polygon?.coordinates[0]
  if(!ring?.length) return
  const bounds=ring.reduce(([west,south,east,north],[lon,lat])=>
    [Math.min(west,lon),Math.min(south,lat),Math.max(east,lon),Math.max(north,lat)], [Infinity,Infinity,-Infinity,-Infinity])
  const [west,south,east,north]=bounds
  const middle=[(west+east)/2,(south+north)/2]
  let candidate=middle
  if(!inField(middle,polygon)) {
    // Pick the midpoint of the widest interior span along the middle latitude.
    const y=middle[1]
    const xs=polygon.coordinates.flatMap(points=>points.slice(1).flatMap(([bx,by],i)=>{
      const [ax,ay]=points[i]
      return ((ay>y)!==(by>y))?[ax+(y-ay)*(bx-ax)/(by-ay)]:[]
    })).sort((a,b)=>a-b)
    const spans=xs.filter((_,i)=>i%2===0&&xs[i+1]!=null).map((left,i)=>[left,xs[2*i+1]])
    const widest=spans.sort((a,b)=>(b[1]-b[0])-(a[1]-a[0]))[0]
    candidate=widest?[(widest[0]+widest[1])/2,y]:ring[0]
  }
  pick({lng:candidate[0],lat:candidate[1]})
  autoPoint={lng:longitude.value,lat:latitude.value}
}
function pick(point) {
  autoPoint=undefined
  longitude.value = Number(point.lng.toFixed(6))
  latitude.value = Number(point.lat.toFixed(6))
}
</script>

<template>
  <div class="device-coordinate-picker">
    <el-button size="small" :aria-expanded="visible" @click="visible=!visible">{{ visible ? '收起位置地图' : '地图拾取安装位置' }}</el-button>
    <el-button size="small" :disabled="!field" @click="useCenter">取地块中心坐标</el-button>
    <span v-if="pin.length">{{ longitude }}, {{ latitude }}</span>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="visible&&field">
      <small>点击地图设置经纬度</small>
      <DeviceLocationMap :fields="[field]" :devices="pin" pickable @pick="pick" />
    </template>
  </div>
</template>
