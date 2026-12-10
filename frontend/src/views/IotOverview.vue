<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Bell, Box, CircleCheck, CircleClose, Connection, MagicStick, Tools } from '@element-plus/icons-vue'
import { ElCheckbox, ElDrawer, ElEmpty, ElSkeleton } from 'element-plus'
import StatCard from '../components/common/StatCard.vue'
import DeviceHealthTag from '../components/common/DeviceHealthTag.vue'
import DeviceStatusTag from '../components/common/DeviceStatusTag.vue'
import SimulationBadge from '../components/common/SimulationBadge.vue'
import DeviceLocationMap from '../components/DeviceLocationMap.vue'
import PatrolFieldSelect from '../components/PatrolFieldSelect.vue'
import FieldMapLink from '../components/FieldMapLink.vue'
import { canEditIot, getDeviceDetail, getDeviceMap, getDeviceTypes, getIotOverview, getMetricDefinitions, iotFields, iotRole, iotSession, isIotAdmin } from '../api/iot'
import { soilMoistureStatus } from '../api/agronomy'
import { deviceStatuses } from '../api/devices'
import { formatTime, requestMessage } from '../api/patrol'

import { useStompClient } from '../composables/useStompClient'
import { formatMetricValue } from '../composables/telemetryDisplay'
const props=defineProps({fieldId:Number,fieldChoices:Array})
const emit=defineEmits(['copilot'])
const readings=ref(null), definitions=ref([]), readingError=ref(''), readingLoading=ref(false)
let readingRequest=0
const qualities={good:'正常',suspect:'可疑',bad:'异常'}
const metricNames=computed(()=>new Map(definitions.value.map(metric=>[metric.code,metric])))
function displayValue(value, code) {
  return formatMetricValue(value,metricNames.value.get(code)?.precisionDigits)
}
let socket, statusSubscription, noticeTimer
const filters=reactive({fieldId:props.fieldId,deviceType:'',hours:24})
const includeSimulated=ref(false)
const summary=ref(null), spatial=ref(null), types=ref([])
const plainMetrics={soil_moisture_vwc_pct:'土壤墒情',soil_temp_c:'地温',air_temp_c:'空气温度',air_humidity_pct:'空气湿度'}
function analyzeOverview() {
  const metrics=summary.value?.metrics??[]
  const detail=metrics.slice(0,5).map(metric=>[plainMetrics[metric.code]??metric.label,
    displayValue(metric.reading.value,metric.code),metric.reading.unit,metric.reading.source==='simulated'?'模拟':'实测',
    freshness[metric.freshness]].join(' ')).join('；')
  const alerts=summary.value?.alerts.slice(0,3).map(row=>row.title+(row.source==='simulated'?'（模拟）':'')).join('；')
  emit('copilot',{fieldId:filters.fieldId,prompt:'请分析当前监测驾驶舱，指出需要现场核实的指标与告警，区分真实与模拟来源。\n'
    +'环境指标：'+(detail||'暂无')+'。\n最近告警：'+(alerts||'暂无')+'。'})
}
const summaryError=ref(''), mapError=ref(''), typeError=ref('')
const loading=ref(true), selected=ref(null), drawer=ref(false), mapPage=ref(1)
const freshness={fresh:'数据新鲜',stale:'数据已过期',never:'从未上报'}
const severity={info:'提示',warning:'警告',critical:'严重'}
let request=0,timer
const positions=computed(()=>spatial.value?.devices?.slice((mapPage.value-1)*8,mapPage.value*8)??[])
const selectedRow=computed(()=>spatial.value?.devices?.find(row=>row.id===selected.value))
const cards=computed(()=>summary.value?[
  {title:'设备总数',icon:Box,tone:'blue',value:summary.value.total,url:link('devices')},
  {title:'在线设备',icon:CircleCheck,tone:'green',value:summary.value.online,url:link('devices',{online:true})},
  {title:'离线设备',icon:CircleClose,tone:'amber',value:summary.value.offline,url:link('devices',{online:false})},
  {title:'活动告警',icon:Bell,tone:'rose',value:summary.value.activeAlerts,url:link('analytics',{view:'alerts',status:'open'})},
  {title:'维护中',icon:Tools,tone:'violet',value:summary.value.maintenance,url:link('devices',{status:'maintenance'})},
]:[])
function moisture(metric) {
  const field=props.fieldChoices?.find(item=>item.id===metric.fieldId)
  return metric.code === 'soil_moisture_vwc_pct' && field
    && soilMoistureStatus(metric.reading.value,metric.fieldCapacityVwc,field.currentGrowthStage)
}
function parameters() {
  return {...Object.fromEntries(Object.entries(filters).filter(([,value])=>value!=null && value!=='')),
    source:includeSimulated.value?'all':'real'}
}
function link(path,params={}) {
  const {hours,...selection}=parameters()
  if(path==='devices'&&selection.source==='all') delete selection.source
  const query=new URLSearchParams({...selection,...params})
  return '#/patrol/'+path+(query.size?'?'+query:'')
}
async function refresh() {
  const id=++request
  const args=parameters()
  loading.value=true
  const [head,map]=await Promise.allSettled([getIotOverview(args),getDeviceMap(args)])
  if(id!==request) return
  if(head.status==='fulfilled') {summary.value=head.value;summaryError.value=''}
  else {summary.value=null;summaryError.value=requestMessage(head.reason,'读取监测总览失败')}
  if(map.status==='fulfilled') {spatial.value=map.value;mapError.value=''}
  else {spatial.value=null;mapError.value=requestMessage(map.reason,'读取设备地图失败')}
  if(!selectedRow.value) drawer.value=false
  loading.value=false
}
async function loadTypes() {
  try {types.value=await getDeviceTypes();typeError.value=''}
  catch(error) {typeError.value=requestMessage(error,'读取设备类型失败')}
}
async function loadMetrics() {
  try { definitions.value=await getMetricDefinitions() }
  catch { /* Custom labels remain unavailable until the next session or retry. */ }
}
function closeBubble() {
  readingRequest++
  selected.value=null
  drawer.value=false
}
async function choose(id) {
  const current=++readingRequest
  selected.value=id
  readings.value=null
  readingError.value=''
  readingLoading.value=true
  const index=spatial.value?.devices?.findIndex(row=>row.id===id)??-1
  if(index>=0) mapPage.value=1+Math.floor(index/8)
  try {
    const result=await getDeviceDetail(id)
    if(current===readingRequest && !readings.value) readings.value=result.device.latestMetrics
  } catch(error) {
    if(current===readingRequest && !readings.value) readingError.value=requestMessage(error,'读取设备读数失败')
  } finally {
    if(current===readingRequest) readingLoading.value=false
  }
}
const topicKey=computed(()=>{
  if(!iotRole.value) return ''
  const id=filters.fieldId
  const fields=iotFields.value
  if(id && (fields===null || fields.includes(id))) return ['/topic/iot/field/'+id+'/telemetry','/topic/iot/field/'+id+'/alerts'].join(',')
  return fields===null?'/topic/iot/alerts':fields.map(field=>'/topic/iot/field/'+field+'/alerts').join(',')
})
function receive(frame) {
  const notice=JSON.parse(frame.body)
  if(notice.deviceId===selected.value&&notice.metrics) {
    readings.value=notice.metrics
    readingError.value=''
  }
  if(!noticeTimer) noticeTimer=setTimeout(()=>{noticeTimer=undefined;refresh()},1100)
}
function subscribeSelected() {
  if (!socket?.connected) return
  statusSubscription?.unsubscribe()
  statusSubscription=undefined
  const row=selectedRow.value
  if(!filters.fieldId && row && (iotFields.value===null || iotFields.value.includes(row.fieldId))) {
    statusSubscription=socket.subscribe('/topic/iot/device/'+selected.value+'/status',receive)
  }
}
function connect(key) {
  const previous=socket
  socket=undefined
  statusSubscription=undefined
  previous?.deactivate()
  if(!key) return
  const client=useStompClient(key.split(','),receive,state=>{
    if(client!==socket) return
    if(state==='live') subscribeSelected()
    else statusSubscription=undefined
  })
  socket=client
  socket.activate()
}
watch(()=>props.fieldId,id=>{filters.fieldId=id})
watch(topicKey,connect)
watch(selected,subscribeSelected)
watch(filters,()=>{mapPage.value=1;refresh()})
watch(includeSimulated,()=>{
  closeBubble()
  summary.value=null;spatial.value=null;mapPage.value=1
  refresh()
})
watch(iotRole,()=>{loadTypes();loadMetrics();refresh()})
onMounted(()=>{iotSession().catch(()=>{});loadTypes();loadMetrics();refresh();connect(topicKey.value);timer=setInterval(()=>{if(!document.hidden&&!loading.value) refresh()},30000)})
onBeforeUnmount(()=>{request++;readingRequest++;clearInterval(timer);clearTimeout(noticeTimer);socket?.deactivate()})
</script>

<template>
  <main class="monitor-page iot-page ops-page iot-workbench dashboard-workbench">
    <header class="workbench-hero ops-hero">
      <div><h1>监测驾驶舱</h1><p>地块设备、环境读数与告警动态集中查看。</p></div>
      <div class="iot-actions">
        <a v-if="canEditIot" :href="link('devices',{add:'1'})"><Connection />接入实机</a>
        <a v-if="isIotAdmin" class="kit-button" :href="link('devices',{kit:'1'})"><MagicStick />开启模拟</a>
      </div>
    </header>
    <section class="monitor-panel ops-filters" aria-label="总览筛选">
      <label>地块<PatrolFieldSelect v-model="filters.fieldId" label="总览地块" popper-class="ops-options" /></label>
      <label>设备类型<el-select class="botanical-select" :persistent="false" v-model="filters.deviceType" aria-label="总览设备类型" placeholder="全部类型"><el-option value="" label="全部类型" /><el-option v-for="item in types" :key="item.code" :value="item.code" :label="item.name" /></el-select></label>
      <ElCheckbox v-model="includeSimulated">包含模拟演示数据</ElCheckbox>
      <label>动态范围<el-select class="botanical-select" :persistent="false" v-model="filters.hours" aria-label="动态时间范围"><el-option :value="6" label="6 小时" /><el-option :value="24" label="24 小时" /><el-option :value="168" label="7 天" /><el-option :value="720" label="30 天" /></el-select></label>
      <div class="iot-actions"><FieldMapLink :field-id="filters.fieldId" /><el-button :icon="MagicStick" :disabled="!summary" @click="analyzeOverview">Copilot 分析总览</el-button></div>
    </section>
    <p v-if="includeSimulated" class="iot-sim-badge" role="status">当前总览包含模拟演示数据</p>
    <p v-if="typeError" class="monitor-error" role="alert">{{ typeError }} <el-button @click="loadTypes">重试</el-button></p>
    <p v-if="summaryError" class="monitor-error" role="alert">{{ summaryError }} <el-button @click="refresh">重试</el-button></p>
    <ElSkeleton v-if="loading&&!summary" :rows="4" />
    <template v-if="summary">
      <nav class="ops-cards" aria-label="设备指标下钻">
        <a v-for="card in cards" :key="card.title" :href="card.url" class="monitor-panel ops-card" :class="[card.tone, {'ops-critical':card.title==='活动告警'&&card.value}]">
          <span class="ops-kpi-icon"><component :is="card.icon" aria-hidden="true" /></span>
          <StatCard :label="card.title" :value="card.value" />
        </a>
      </nav>
      <dl class="monitor-panel ops-secondary">
        <div><dt>在线率</dt><dd>{{ summary.onlineRate===null?'—':summary.onlineRate.toFixed(1)+'%' }}</dd></div>
        <div><dt>今日采样点</dt><dd>{{ summary.todayPoints }}</dd></div>
        <div><dt>数据新鲜</dt><dd>{{ summary.fresh }}</dd></div>
        <div><dt>数据已过期</dt><dd>{{ summary.stale }}</dd></div>
        <div><dt>从未上报</dt><dd>{{ summary.never }}</dd></div>
      </dl>
    </template>
    <div class="ops-split">
      <section class="monitor-panel ops-section">
        <h2>地块设备分布</h2>
        <div v-if="mapError" class="monitor-error" role="alert">{{ mapError }} <el-button @click="refresh">重试</el-button></div>
        <ElSkeleton v-else-if="loading&&!spatial" :rows="5" />
        <ElEmpty v-else-if="spatial&&!spatial.devices?.length&&!spatial.fields.length" description="暂无匹配的设备和地块" />
        <template v-else-if="spatial">
          <div class="dashboard-map">
            <DeviceLocationMap :fields="spatial.fields" :devices="spatial.devices??[]" :selected-id="selected" @select="choose" />
            <div v-if="selectedRow" class="device-map-bubble" aria-live="polite">
              <div class="workbench-section-head"><strong>{{ selectedRow.name }}</strong><el-button link @click="closeBubble">关闭</el-button></div>
              <SimulationBadge v-if="selectedRow.source==='simulated'" />
              <ul v-if="readings&&Object.keys(readings).length" class="bubble-readings">
                <li v-for="(reading,code) in readings" :key="code">
                  <span class="bubble-metric">
                    <i class="quality-dot" :data-quality="reading.quality" aria-hidden="true" />
                    <span>{{ metricNames.get(code)?.displayName ?? '未登记指标' }}</span>
                    <small :title="qualities[reading.quality] ?? '质量未记录'">{{ qualities[reading.quality] ?? '未记录' }}</small>
                  </span>
                  <strong>{{ displayValue(reading.value,code) }} <small>{{ reading.unit }}</small></strong>
                </li>
              </ul>
              <p v-else-if="readingLoading">正在读取设备读数…</p>
              <p v-else-if="readingError">{{ readingError }} <el-button link @click="choose(selected);loadMetrics()">重试</el-button></p>
              <p v-else>暂无设备读数</p>
              <el-button link type="primary" @click="drawer=true">打开设备摘要</el-button>
            </div>
          </div>
          <p class="dashboard-map-legend"><span class="real-dot"></span>真实设备 <span class="sim-dot"></span>模拟设备</p>
          <a class="field-map-link" :href="filters.fieldId ? `#/fields?fieldId=${filters.fieldId}&devices=1` : '#/fields?devices=1'">在农田地图查看设备图层</a>
          <p class="ops-muted">带虚线的图标使用地块参考位置。</p>
          <p v-if="spatial.truncated" class="ops-muted">地图显示前 500 台设备。可缩小筛选范围，或<a :href="link('devices')">打开完整台账</a>。</p>
          <ul class="ops-list" aria-label="地图设备列表">
            <li v-for="row in positions" :key="row.id">
              <button type="button" class="ops-row-button" :aria-pressed="selected===row.id" @click="choose(row.id)">
                <strong>{{ row.name }}</strong><span>{{ row.fieldName ?? '未绑定地块' }}</span><span><DeviceStatusTag :online="row.online" /><DeviceHealthTag :device="row" maintenance-only /></span>
              </button>
            </li>
          </ul>
          <el-pagination v-if="spatial.devices?.length>8" v-model:current-page="mapPage" :page-size="8" :pager-count="5" :total="spatial.devices.length" layout="prev,pager,next" />
        </template>
      </section>
      <section class="monitor-panel ops-section">
        <h2>关键环境指标</h2>
        <p v-if="summary&&!summary.metrics.length" class="ops-muted">当前筛选范围暂无环境指标上报。</p>
        <ul v-if="summary" class="ops-list ops-metrics">
          <li v-for="metric in summary.metrics" :key="metric.code">
            <span class="environment-metric-label">{{ plainMetrics[metric.code]??metric.label }}</span>
            <strong>{{ displayValue(metric.reading.value,metric.code) }} {{ metric.reading.unit }}</strong>
            <span>{{ metric.deviceName }} · {{ freshness[metric.freshness] }}</span>
            <span v-if="moisture(metric)" class="soil-status" :data-tone="moisture(metric).tone">约 {{ moisture(metric).percent }}% FC · {{ moisture(metric).label }}</span>
            <SimulationBadge v-if="metric.reading.source==='simulated'" />
            <a :href="'#/patrol/devices/'+metric.deviceId+'?tab=live'">查看设备指标</a>
          </li>
        </ul>
      </section>
    </div>
    <div v-if="summary" class="ops-triple">
      <section class="monitor-panel ops-section">
        <h2>最近告警</h2><p v-if="!summary.alerts.length" class="ops-muted">所选时段暂无告警。</p>
        <ul class="ops-list"><li v-for="row in summary.alerts" :key="row.id">
          <a :href="link('analytics',{view:'alerts',alertId:row.id})">{{ row.title }}</a>
          <span>{{ severity[row.severity] }} · {{ formatTime(row.time) }}</span>
          <SimulationBadge v-if="row.source==='simulated'" /></li></ul>
      </section>
      <section class="monitor-panel ops-section">
        <h2>最近设备事件</h2><p v-if="!summary.events.length" class="ops-muted">所选时段暂无事件。</p>
        <ul class="ops-list"><li v-for="row in summary.events" :key="row.id">
          <a :href="'#/patrol/devices/'+row.deviceId+'?tab=events'">{{ row.title }}</a><span>{{ formatTime(row.time) }}</span></li></ul>
      </section>
      <section class="monitor-panel ops-section">
        <h2>设备类型分布</h2><p v-if="!summary.types.length" class="ops-muted">暂无设备。</p>
        <ul class="ops-list"><li v-for="row in summary.types" :key="row.type">
          <a :href="link('devices',{deviceType:row.type})">{{ row.name }}</a><span>在线 {{ row.online }} / {{ row.total }}</span>
          <progress :value="row.total" :max="summary.total" :aria-label="row.name+' 数量'"></progress></li></ul>
      </section>
    </div>
    <ElDrawer v-model="drawer" title="地图设备摘要" size="min(100vw, 480px)" class="ops-drawer">
      <template v-if="selectedRow">
        <h2>{{ selectedRow.name }}</h2>
        <p>{{ selectedRow.typeName }} · {{ selectedRow.serial }}</p>
        <p>{{ selectedRow.fieldName ?? '未绑定地块' }} · {{ selectedRow.locationSource==='device'?'设备坐标':selectedRow.locationSource==='field'?'地块参考位置':'暂无位置' }}</p>
        <p>{{ deviceStatuses[selectedRow.status] }} · {{ selectedRow.online?'在线':'离线' }} · {{ freshness[selectedRow.freshness] }}</p>
        <p>最后上报 {{ formatTime(selectedRow.lastSeenAt) }}</p>
        <DeviceHealthTag :device="selectedRow" maintenance-only />
        <SimulationBadge v-if="selectedRow.source==='simulated'" />
        <p><a :href="'#/patrol/devices/'+selectedRow.id">打开设备详情</a></p>
      </template>
    </ElDrawer>
  </main>
</template>

<style scoped>
.device-map-bubble { width: min(360px, calc(100% - 32px)); border: 1px solid #d9e8de; }
.device-map-bubble .bubble-readings { list-style: none; padding: 0; max-height: min(220px, 38vh); overflow: auto; }
.bubble-readings li { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: baseline; gap: 8px; padding: 5px 0; }
.bubble-readings li + li { border-top: 1px solid #e5ece8; }
.bubble-metric { display: flex; align-items: baseline; flex-wrap: wrap; gap: 4px; }
.bubble-readings strong { text-align: right; font-variant-numeric: tabular-nums; white-space: nowrap; }
.bubble-readings small { color: #4c6458; font-weight: 400; }
.quality-dot { width: 8px; height: 8px; flex: 0 0 8px; border-radius: 50%; background: #718279; }
.quality-dot[data-quality="good"] { background: #15803d; }
.quality-dot[data-quality="suspect"] { background: #b45309; }
.quality-dot[data-quality="bad"] { background: #b91c1c; }
</style>
