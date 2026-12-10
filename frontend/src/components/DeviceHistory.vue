<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElCheckbox, ElEmpty, ElSkeleton } from 'element-plus'
import { compareTelemetry, iotRole } from '../api/iot'
import { getField } from '../api/fields'
import { agronomyBand, hasFieldCapacity } from '../api/agronomy'
import { requestMessage } from '../api/patrol'
import { telemetryGap } from '../composables/telemetryDisplay'
import TelemetryChart from './TelemetryChart.vue'

const props=defineProps({deviceId:Number,metrics:Array,deviceName:String,fieldId:Number,sampleIntervalSeconds:Number})
const chosen=ref(''), hours=ref(24), readings=ref([]), bounds=ref(null), error=ref(''), loading=ref(false)
const field=ref(null), showFc=ref(true)
const metric=computed(()=>props.metrics?.find(item=>item.code===chosen.value))
const moisture=computed(()=>chosen.value==='soil_moisture_vwc_pct')
const relative=computed(()=>moisture.value&&showFc.value&&hasFieldCapacity(field.value?.fieldCapacityVwc))
const band=computed(()=>field.value&&(moisture.value||chosen.value==='soil_temp_c')
  ? agronomyBand(field.value.currentGrowthStage,relative.value?'relative_fc_pct':chosen.value,field.value.fieldCapacityVwc) : null)
watch(()=>props.fieldId,async(id,_,cleanup)=>{
  field.value=null
  if(!id) return
  let active=true
  cleanup(()=>{active=false})
  try {
    const profile=await getField(id)
    if(active) field.value=profile
  } catch { /* The raw units remain available. */ }
},{immediate:true})
let request=0,step
const series=computed(()=>{
  if(!metric.value) return []
  const groups=new Map()
  for(const row of readings.value) {
    if(!groups.has(row.source)) groups.set(row.source,[])
    const points=groups.get(row.source)
    const x=Date.parse(row.time)
    const previous=points.at(-1)
    if(previous&&x-previous.x>telemetryGap(step,props.sampleIntervalSeconds)) points.push({x:previous.x+step,y:null})
    points.push({x,y:relative.value&&Number.isFinite(row.value)?row.value*100/field.value.fieldCapacityVwc:row.value})
  }
  return [...groups].map(([source,data])=>({
    label:props.deviceName+' · '+metric.value.displayName+' · '+(source==='simulated'?'模拟数据':'真实设备'),
    simulated:source==='simulated',data,
    thresholds:moisture.value&&band.value?[{name:'当前生育期缺水参考',value:band.value.min,agronomy:true}]:[],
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
  if(!metrics?.some(item=>item.code===chosen.value)) chosen.value=metrics?.[0]?.code??''
},{immediate:true})
watch([chosen,hours,iotRole],load,{immediate:true})
onBeforeUnmount(()=>{request++})
</script>

<template>
  <section class="monitor-panel ops-section">
    <h2>历史曲线</h2>
    <div v-if="metrics.length" class="ops-filters">
      <label>指标<el-select v-model="chosen" aria-label="历史指标">
        <el-option v-for="item in metrics" :key="item.code" :value="item.code" :label="item.displayName" />
      </el-select></label>
      <label>时间范围<el-select v-model="hours" aria-label="设备历史范围">
        <el-option v-for="[value,label] in [[1,'1 小时'],[6,'6 小时'],[24,'24 小时'],[168,'7 天'],[720,'30 天']]"
          :key="value" :value="value" :label="label" />
      </el-select></label>
      <ElCheckbox v-if="moisture" v-model="showFc">换算 %FC</ElCheckbox>
    </div>
    <p v-if="error" class="monitor-error" role="alert">{{ error }} <el-button @click="load">重试</el-button></p>
    <ElSkeleton v-else-if="loading" :rows="6" />
    <TelemetryChart v-else-if="series.length&&metric" :key="metric.code" :unit="relative?'%FC':metric.canonicalUnit"
      :series="series" :bounds="bounds" :band="band" />
    <ElEmpty v-else :description="metrics.length?'所选时段暂无遥测数据':'该设备未配置可监测指标'" />
  </section>
</template>
