<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElEmpty, ElSkeleton } from 'element-plus'
import { compareTelemetry, iotRole } from '../api/iot'
import { requestMessage } from '../api/patrol'
import TelemetryChart from './TelemetryChart.vue'

const props=defineProps({deviceId:Number,metrics:Array,deviceName:String})
const chosen=ref(''), hours=ref(24), readings=ref([]), bounds=ref(null), error=ref(''), loading=ref(false)
const metric=computed(()=>props.metrics.find(item=>item.code===chosen.value))
let request=0,step
const series=computed(()=>{
  const groups=new Map()
  for(const row of readings.value) {
    if(!groups.has(row.source)) groups.set(row.source,[])
    const points=groups.get(row.source)
    const x=Date.parse(row.time)
    const previous=points.at(-1)
    if(previous&&x-previous.x>step) points.push({x:previous.x+step,y:null})
    points.push({x,y:row.value})
  }
  return [...groups].map(([source,data])=>({
    label:props.deviceName+' · '+metric.value.displayName+' · '+(source==='simulated'?'模拟数据':'真实设备'),
    simulated:source==='simulated',data,thresholds:[],
  }))
})
async function load() {
  const id=++request
  if(!chosen.value) {readings.value=[];return}
  loading.value=true;error.value=''
  const to=Date.now()+1000,from=to-hours.value*3600000
  const intervals={1:['1m',60000],6:['5m',300000],24:['15m',900000],168:['1h',3600000],720:['6h',21600000]}
  const [interval,milliseconds]=intervals[hours.value]
  try {
    const result=await compareTelemetry({deviceIds:props.deviceId,metrics:chosen.value,
      start:new Date(from).toISOString(),end:new Date(to).toISOString(),interval})
    if(id!==request) return
    step=milliseconds
    bounds.value=[from,to]
    readings.value=result.rows
  } catch(cause) {if(id===request) error.value=requestMessage(cause,'读取设备历史失败')}
  finally {if(id===request) loading.value=false}
}
watch(()=>props.metrics,metrics=>{
  if(!metrics.some(item=>item.code===chosen.value)) chosen.value=metrics[0]?.code??''
},{immediate:true})
watch([chosen,hours,iotRole],load,{immediate:true})
onBeforeUnmount(()=>{request++})
</script>

<template>
  <section class="monitor-panel ops-section">
    <h2>历史曲线</h2>
    <div v-if="metrics.length" class="ops-filters">
      <label>指标<select v-model="chosen" aria-label="历史指标"><option v-for="item in metrics" :key="item.code" :value="item.code">{{ item.displayName }}</option></select></label>
      <label>时间范围<select v-model.number="hours" aria-label="设备历史范围">
        <option :value="1">1 小时</option><option :value="6">6 小时</option><option :value="24">24 小时</option>
        <option :value="168">7 天</option><option :value="720">30 天</option>
      </select></label>
    </div>
    <p v-if="error" class="monitor-error" role="alert">{{ error }} <el-button @click="load">重试</el-button></p>
    <ElSkeleton v-else-if="loading" :rows="6" />
    <TelemetryChart v-else-if="series.length&&metric" :key="metric.code" :unit="metric.canonicalUnit" :series="series" :bounds="bounds" />
    <ElEmpty v-else :description="metrics.length?'所选时段暂无遥测数据':'该设备未配置可监测指标'" />
  </section>
</template>
