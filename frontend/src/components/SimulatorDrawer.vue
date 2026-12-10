<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import { Aim, CircleClose, Cloudy, Refresh, VideoPause, VideoPlay, Lightning, Odometer, Sunny, Warning, Watermelon } from '@element-plus/icons-vue'
import { ElDrawer, ElMessage } from 'element-plus'
import DeviceLifecycleActions from './DeviceLifecycleActions.vue'
import SimulationBadge from './common/SimulationBadge.vue'
import TelemetryChart from './TelemetryChart.vue'
import { controlSimulator, getAlerts, getMetricDefinitions, getSimulatorPreview, getSimulators, isIotAdmin, saveSimulatorProfile } from '../api/iot'
import { formatTime, requestMessage } from '../api/patrol'
import { useStompClient } from '../composables/useStompClient'
import { watch } from 'vue'

const props=defineProps({device:Object,inline:Boolean})
const emit=defineEmits(['close','changed','removed'])
const scenes=[
  ['normal','正常波动',Odometer],['soil_dry','持续缺水',Watermelon],['high_temperature','高温热害',Sunny],
  ['device_offline','设备离线',CircleClose],['low_battery','低电量',Lightning],
  ['sensor_stuck','传感器卡死',Aim],['spike','异常尖峰',Warning],
]
const entry=ref(), points=ref([]), alerts=ref([]), definitions=ref([]), code=ref('')
const busy=ref(false), error=ref(''), seed=ref(), interval=ref(), baseline=ref()
let session=0,timer,debounce,socket
const visibleScenes=computed(()=>scenes.filter(([key])=>entry.value?.allowedScenarios.includes(key)))
const drone=computed(()=>entry.value?.device.deviceType==='drone')
const active=computed(()=>entry.value?.device.status==='active')
const currentMetric=computed(()=>definitions.value.find(item=>item.code===code.value))
const values=computed(()=>points.value.filter(row=>row.values[code.value]!=null)
  .map(row=>({x:Date.parse(row.time),y:row.values[code.value]})).sort((a,b)=>a.x-b.x))
const bounds=computed(()=>values.value.length?[values.value[0].x-1000,values.value.at(-1).x+1000]:[0,1])
const series=computed(()=>currentMetric.value?[{ label:currentMetric.value.displayName, data:values.value,
  simulated:true, thresholds:[] }]:[])
const allowedMetrics=computed(()=>definitions.value.filter(item=>entry.value?.device.metricCodes.includes(item.code)&&item.enabled))
async function refresh() {
  const id=props.device?.id,current=session
  if(!id) return
  try {
    const [preview,active]=await Promise.all([getSimulatorPreview(id),getAlerts({deviceId:id,status:'open',size:5,source:'simulated'})])
    if(current!==session) return
    points.value=preview.points
    alerts.value=active.content
  } catch(cause) { if(current===session) error.value=requestMessage(cause,'读取模拟遥测失败') }
}
function stop() {
  session++
  clearInterval(timer)
  clearTimeout(debounce)
  socket?.deactivate()
}
function selectMetric() {
  baseline.value=entry.value?.profile.config?.metrics?.[code.value]?.baseline ?? undefined
}
async function initialize() {
  stop()
  entry.value=null;points.value=[];alerts.value=[];error.value=''
  if(!props.device) return
  const current=session,id=props.device.id
  try {
    const [rows,metrics]=await Promise.all([getSimulators(),getMetricDefinitions()])
    if(current!==session) return
    entry.value=rows.find(row=>row.device.id===id)
    definitions.value=metrics
    code.value=allowedMetrics.value[0]?.code
    seed.value=entry.value?.profile.randomSeed
    interval.value=entry.value?.profile.sampleIntervalSeconds
    selectMetric()
    await refresh()
    if(current!==session) return
    const topics=['/topic/iot/device/'+id+'/status']
    if(props.device.fieldId) topics.push('/topic/iot/field/'+props.device.fieldId+'/alerts')
    socket=useStompClient(topics,()=>{clearTimeout(debounce);debounce=setTimeout(refresh,300)})
    socket.activate()
    timer=setInterval(refresh,4500)
  } catch(cause) { if(current===session) error.value=requestMessage(cause,'读取模拟设备失败') }
}
async function run(action,scenario) {
  busy.value=true
  error.value=''
  let changed=false
  try {
    entry.value=await controlSimulator(props.device.id,action,scenario?{scenario}:{})
    changed=true
    if(action==='reset') entry.value=await controlSimulator(props.device.id,'start',{scenario:'normal'})
    await refresh()
  } catch(cause) { error.value=requestMessage(cause,'模拟操作失败') }
  finally {
    busy.value=false
    if(changed) emit('changed')
  }
}
async function settings() {
  busy.value=true
  const config=entry.value.profile.config
  const metrics={...config.metrics,[code.value]:{...config.metrics?.[code.value],baseline:baseline.value??null}}
  try {
    entry.value=await saveSimulatorProfile(props.device.id,{...config,metrics,randomSeed:seed.value,sampleIntervalSeconds:interval.value})
    ElMessage.success('高级参数已保存')
  } catch(cause) { error.value=requestMessage(cause,'保存高级参数失败') }
  finally { busy.value=false }
}
watch(()=>props.device?.id,initialize,{immediate:true})
onBeforeUnmount(stop)
</script>

<template>
  <component :is="inline?'section':ElDrawer" v-bind="inline?{}:{modelValue:!!device,title:'模拟演示沙盒',size:'min(100vw,640px)'}"
    @update:model-value="open=>{if(!open)emit('close')}">
    <section v-if="device" class="connection-guide">
      <div class="connection-hero simulator-hero"><Cloudy /><div><h2>{{ device.deviceName }}</h2><p>{{ device.deviceSn }}</p></div><SimulationBadge /></div>
      <DeviceLifecycleActions v-if="entry" :device="entry.device" drawer hide-edit
        @changed="initialize();emit('changed')" @removed="emit('removed');emit('close')" />
      <p v-if="error" class="monitor-error" role="alert">{{ error }}</p>
      <div v-if="entry" class="simulator-control">
        <div class="workbench-section-head"><h3>预设场景</h3><span>{{ entry.profile.status==='running'?'运行中':'已暂停或停止' }}</span></div>
        <div class="type-card-grid scene-card-grid">
          <button v-for="[key,label,icon] in visibleScenes" :key="key" type="button" :disabled="busy||!isIotAdmin||!active"
            :aria-pressed="entry.profile.scenario===key&&entry.profile.status==='running'" @click="run('start',key)">
            <component :is="icon" />{{ drone&&key==='normal'?'正常待命':label }}
          </button>
        </div>
        <div v-if="isIotAdmin&&active" class="simulator-actions">
          <el-button round :icon="VideoPause" :disabled="busy||entry.profile.status!=='running'" @click="run('pause')">暂停采样</el-button>
          <el-button round :icon="VideoPlay" :disabled="busy||entry.profile.status==='running'"
            @click="run(entry.profile.status==='paused'?'resume':'start','normal')">继续采样</el-button>
          <el-button round :icon="Refresh" :disabled="busy" @click="run('reset')">重置</el-button>
        </div>
      </div>
      <section class="monitor-panel simulator-result">
        <div class="workbench-section-head"><h3>最新遥测</h3>
          <el-select v-model="code" aria-label="曲线指标" @change="selectMetric">
            <el-option v-for="metric in allowedMetrics" :key="metric.code" :label="metric.displayName" :value="metric.code" />
          </el-select>
        </div>
        <TelemetryChart v-if="values.length" :unit="currentMetric?.canonicalUnit??''" :series="series" :bounds="bounds" />
        <p v-else class="monitor-muted">等待该指标首次采样。</p>
      </section>
      <section class="monitor-panel simulator-result">
        <h3>告警反馈</h3>
        <ul v-if="alerts.length" class="ops-list">
          <li v-for="alert in alerts" :key="alert.id"><a :href="'#/patrol/analytics?view=alerts&source=simulated&alertId='+alert.id">{{ alert.title }}</a><span>{{ formatTime(alert.triggeredAt) }}</span></li>
        </ul>
        <p v-else class="monitor-muted">当前暂无未处置告警。规则达到阈值和持续时间后会显示在这里。</p>
      </section>
      <details v-if="entry&&isIotAdmin&&active" class="iot-disclosure">
        <summary>高级参数</summary>
        <div class="form-pair simulator-params">
          <label>采样间隔（秒）<el-input-number v-model="interval" :min="5" :max="86400" /></label>
          <label>随机种子<el-input-number v-model="seed" :precision="0" /></label>
          <label>当前指标基线<el-input-number v-model="baseline" :precision="2" /></label>
        </div>
        <el-button :loading="busy" @click="settings">保存高级参数</el-button>
      </details>
    </section>
  </component>
</template>
