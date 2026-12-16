<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Bell, Box, CircleCheck, Connection, MagicStick, Tools } from '@element-plus/icons-vue'
import { ElEmpty, ElSkeleton } from 'element-plus'
import StatCard from '../components/common/StatCard.vue'
import DeviceHealthTag from '../components/common/DeviceHealthTag.vue'
import DeviceStatusTag from '../components/common/DeviceStatusTag.vue'
import SimulationBadge from '../components/common/SimulationBadge.vue'
import DeviceLocationMap from '../components/DeviceLocationMap.vue'
import { canEditIot, getDeviceDetail, getDeviceMap, getDeviceTypes, getIotOverview, getMetricDefinitions, iotFields, iotRole, iotSession, isIotAdmin } from '../api/iot'
import { soilMoistureStatus } from '../api/agronomy'
import { formatTime, requestMessage } from '../api/patrol'

import { useStompClient } from '../composables/useStompClient'
import { formatMetricValue } from '../composables/telemetryDisplay'
const props=defineProps({fieldId:Number,fieldChoices:Array})
const readings=ref(null), definitions=ref([]), readingError=ref(''), readingLoading=ref(false)
const expandedReadings=ref(false)
const coreMetrics=['soil_moisture_vwc_pct','soil_temp_c','air_temp_c','air_humidity_pct']
const allReadings=computed(()=>{
  const entries=Object.entries(readings.value ?? {})
  return [...entries.filter(([code])=>coreMetrics.includes(code)), ...entries.filter(([code])=>!coreMetrics.includes(code))]
})
const visibleReadings=computed(()=>expandedReadings.value ? allReadings.value : allReadings.value.slice(0,4))
let readingRequest=0
const qualities={good:'正常',suspect:'可疑',bad:'异常'}
const metricNames=computed(()=>new Map(definitions.value.map(metric=>[metric.code,metric])))
function displayValue(value, code) {
  return formatMetricValue(value,metricNames.value.get(code)?.precisionDigits)
}
let socket, statusSubscription, noticeTimer
const filters=reactive({fieldId:props.fieldId,deviceType:'',hours:24})
const summary=ref(null), spatial=ref(null), types=ref([])
const plainMetrics={soil_moisture_vwc_pct:'土壤墒情',soil_temp_c:'地温',air_temp_c:'空气温度',air_humidity_pct:'空气湿度'}
function copilotPrompt() {
  if (!summary.value || loading.value) return ''
  const metrics=summary.value?.metrics??[]
  const detail=metrics.slice(0,5).map(metric=>[plainMetrics[metric.code]??metric.label,
    displayValue(metric.reading.value,metric.code),metric.reading.unit,metric.reading.source==='simulated'?'模拟':'实测',
    freshness[metric.freshness]].join(' ')).join('；')
  const alerts=summary.value?.alerts.slice(0,3).map(row=>row.title+(row.source==='simulated'?'（模拟）':'')).join('；')
  return '请分析当前监测驾驶舱，指出需要现场核实的指标与告警，区分真实与模拟来源。\n'
    +'环境指标：'+(detail||'暂无')+'。\n最近告警：'+(alerts||'暂无')+'。'
}
defineExpose({copilotPrompt})
const summaryError=ref(''), mapError=ref(''), typeError=ref('')
const loading=ref(true), selected=ref(null), mapPage=ref(1)
const freshness={fresh:'数据新鲜',stale:'数据已过期',never:'从未上报'}
const severity={info:'提示',warning:'警告',critical:'严重'}
let request=0,timer
const positions=computed(()=>spatial.value?.devices?.slice((mapPage.value-1)*8,mapPage.value*8)??[])
const selectedRow=computed(()=>spatial.value?.devices?.find(row=>row.id===selected.value))
const cards=computed(()=>summary.value?[
  {title:'在用设备',icon:Box,value:summary.value.online+' / '+summary.value.total,url:link('devices'),
    detail:'在线率 '+(summary.value.onlineRate===null?'—':summary.value.onlineRate.toLocaleString('zh-CN',{maximumFractionDigits:1})+'%')+' · 今日采样 '+summary.value.todayPoints.toLocaleString('zh-CN')},
  {title:'活动告警',icon:Bell,tone:summary.value.activeAlerts>0?'ops-critical':'ops-neutral',value:summary.value.activeAlerts,url:link('analytics',{view:'alerts',status:'open'}),
    detail:'离线 '+summary.value.offline+' 台'},
  {title:'数据健康度',icon:CircleCheck,value:summary.value.fresh,url:link('devices'),
    detail:'已过期 '+summary.value.stale+' · 从未上报 '+summary.value.never},
  {title:'维护工单',icon:Tools,value:summary.value.maintenance,url:link('devices',{status:'maintenance'}),
    detail:'点击进入设备台账'},
]:[])
function moisture(metric) {
  const field=props.fieldChoices?.find(item=>item.id===metric.fieldId)
  return metric.code === 'soil_moisture_vwc_pct' && field
    && soilMoistureStatus(metric.reading.value,metric.fieldCapacityVwc,field.currentGrowthStage)
}
function parameters() {
  return {...Object.fromEntries(Object.entries(filters).filter(([,value])=>value!=null && value!=='')),
    source:'all'}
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
}
async function choose(id) {
  const current=++readingRequest
  selected.value=id
  expandedReadings.value=false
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
watch(iotRole,()=>{loadTypes();loadMetrics();refresh()})
onMounted(()=>{iotSession().catch(()=>{});loadTypes();loadMetrics();refresh();connect(topicKey.value);timer=setInterval(()=>{if(!document.hidden&&!loading.value) refresh()},30000)})
onBeforeUnmount(()=>{request++;readingRequest++;clearInterval(timer);clearTimeout(noticeTimer);socket?.deactivate()})
</script>

<template>
  <main class="monitor-page iot-page ops-page iot-workbench dashboard-workbench">
    <header class="bp-page-bar">
      <div><h1>监测驾驶舱</h1><p>地块设备、环境读数与告警动态集中查看。</p></div>
      <div class="iot-actions">
        <a v-if="canEditIot" class="bp-page-action is-primary" :href="link('devices',{add:'1'})"><Connection />接入实机</a>
        <a v-if="isIotAdmin" class="bp-page-action is-simulation" :href="link('devices',{kit:'1'})"><MagicStick />开启模拟</a>
      </div>
    </header>
    <section class="monitor-panel ops-filters bp-filterbar" aria-label="总览筛选">
      <label>设备类型<el-select class="botanical-select" :persistent="false" v-model="filters.deviceType" aria-label="总览设备类型" placeholder="全部类型"><el-option value="" label="全部类型" /><el-option v-for="item in types" :key="item.code" :value="item.code" :label="item.name" /></el-select></label>
      <label>动态范围<el-select class="botanical-select" :persistent="false" v-model="filters.hours" aria-label="动态时间范围"><el-option :value="6" label="6 小时" /><el-option :value="24" label="24 小时" /><el-option :value="168" label="7 天" /><el-option :value="720" label="30 天" /></el-select></label>
    </section>
    <p v-if="typeError" class="monitor-error" role="alert">{{ typeError }} <el-button @click="loadTypes">重试</el-button></p>
    <p v-if="summaryError" class="monitor-error" role="alert">{{ summaryError }} <el-button @click="refresh">重试</el-button></p>
    <ElSkeleton v-if="loading&&!summary" :rows="4" />
    <nav v-if="summary" class="ops-cards" aria-label="设备指标下钻">
        <a v-for="card in cards" :key="card.title" :href="card.url" class="monitor-panel ops-card" :class="card.tone">
          <span class="ops-kpi-icon"><component :is="card.icon" aria-hidden="true" /></span>
          <StatCard :label="card.title" :value="card.value"><small v-if="card.detail" class="ops-card-detail">{{ card.detail }}</small></StatCard>
        </a>
    </nav>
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
              <div class="workbench-section-head bubble-head">
                <strong>{{ selectedRow.name }}</strong>
                <el-button link @click="closeBubble">关闭</el-button>
              </div>
              <div class="bubble-meta">
                <span>{{ selectedRow.typeName }}</span>
                <span>·</span>
                <span :class="selectedRow.online ? 'bubble-online' : 'bubble-offline'">{{ selectedRow.online ? '在线' : '离线' }}</span>
                <span v-if="selectedRow.lastSeenAt">· {{ formatTime(selectedRow.lastSeenAt) }}</span>
                <SimulationBadge v-if="selectedRow.source==='simulated'" />
                <DeviceHealthTag :device="selectedRow" maintenance-only />
              </div>
              <ul v-if="visibleReadings.length" id="device-bubble-readings" class="bubble-readings">
                <li v-for="[code,reading] in visibleReadings" :key="code">
                  <span class="bubble-metric">
                    <i class="quality-dot" :data-quality="reading.quality" aria-hidden="true" />
                    <span>{{ metricNames.get(code)?.displayName ?? '未登记指标' }}</span>
                    <small :title="qualities[reading.quality] ?? '质量未记录'">{{ qualities[reading.quality] ?? '未记录' }}</small>
                  </span>
                  <strong>{{ displayValue(reading.value,code) }} <small>{{ reading.unit }}</small></strong>
                </li>
              </ul>
              <p v-else-if="readingLoading" class="bubble-empty">正在读取设备读数…</p>
              <p v-else-if="readingError" class="bubble-empty">{{ readingError }} <el-button link @click="choose(selected);loadMetrics()">重试</el-button></p>
              <p v-else class="bubble-empty">暂无设备读数</p>
              <div class="bubble-foot">
                <button v-if="allReadings.length>4" type="button" class="bubble-toggle" aria-controls="device-bubble-readings"
                  :aria-expanded="expandedReadings" @click="expandedReadings=!expandedReadings">{{ expandedReadings?'收起':'展开全部 '+allReadings.length+' 项' }}</button>
                <a class="bubble-detail-link" :href="'#/patrol/devices/' + selectedRow.id">查看设备详情 →</a>
              </div>
            </div>
          </div>
          <p class="dashboard-map-legend"><span class="real-dot"></span>真实设备 <span class="sim-dot"></span>模拟设备</p>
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
        <p v-if="summary&&!summary.metrics.length" class="ops-muted environment-empty">当前筛选范围暂无环境指标上报。</p>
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
      <p v-if="!summary.alerts.length && !summary.events.length" class="ops-recent-empty"><CircleCheck aria-hidden="true" />所选时段暂无告警或设备事件</p>
      <section v-if="summary.alerts.length" class="monitor-panel ops-section">
        <h2>最近告警</h2>
        <ul class="ops-list"><li v-for="row in summary.alerts" :key="row.id">
          <a :href="link('analytics',{view:'alerts',alertId:row.id})">{{ row.title }}</a>
          <span>{{ severity[row.severity] }} · {{ formatTime(row.time) }}</span>
          <SimulationBadge v-if="row.source==='simulated'" /></li></ul>
      </section>
      <section v-if="summary.events.length" class="monitor-panel ops-section">
        <h2>最近设备事件</h2>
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
  </main>
</template>

<style scoped>
.dashboard-workbench { display:grid; gap:var(--workbench-gap); }
.dashboard-workbench .monitor-panel { border-color:var(--workbench-line); border-radius:16px; box-shadow:none; }
.dashboard-workbench .ops-filters { padding:0; border:0; background:transparent; overflow:visible; }
.dashboard-workbench .ops-cards,.dashboard-workbench .ops-split,.dashboard-workbench .ops-triple { gap:var(--workbench-gap); margin:0; }
.dashboard-workbench .ops-card { gap:12px; min-height:104px; padding:14px; }
.dashboard-workbench .ops-section { padding:clamp(14px,1.3vw,20px); margin:0; }
.dashboard-workbench .ops-section h2 { margin:0 0 12px; }
.dashboard-workbench .ops-list > li { border-color:var(--workbench-line); }
.dashboard-workbench .ops-list > li:last-child { border-bottom:0; }
.dashboard-workbench .ops-row-button { background:var(--workbench-wash); border-radius:9px; }
.dashboard-workbench .ops-row-button[aria-pressed=true] { background:#eaf4ed; }
.dashboard-workbench .ops-metrics {
  display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,150px),1fr)); gap:10px; margin:0;
}
.dashboard-workbench .ops-metrics > li {
  grid-template-rows:auto auto auto 1fr; align-content:start; gap:5px; padding:12px;
  border:0; border-radius:14px; background:var(--workbench-wash);
}
.ops-metrics strong { color:#155e42; font-size:clamp(1.18rem,2vw,1.62rem); line-height:1.2; }
.ops-metrics > li > a { grid-row:auto; align-self:end; }
.dashboard-workbench .ops-recent-empty,.dashboard-workbench .environment-empty {
  margin:0; padding:10px 12px; border:0; border-radius:14px; background:var(--workbench-wash);
}
.dashboard-workbench .ops-recent-empty svg { color:#678373; }
.dashboard-workbench .dashboard-map :deep(.iot-location-canvas) { min-height:clamp(290px,40dvh,390px); border-radius:14px; border:0; }
.device-map-bubble {
  bottom: 14px;
  left: 14px;
  width: min(360px, calc(100% - 28px));
  max-height: calc(100% - 28px);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border: 1px solid #d9e8de;
  border-radius: 16px;
  background: #fff;
  box-shadow: 0 8px 24px rgba(15, 42, 30, .12);
}
.bubble-head { flex: 0 0 auto; }
.bubble-meta {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 4px;
  font-size: 12px;
  color: #4c6458;
}
.bubble-online { color: #156144; font-weight: 600; }
.bubble-offline { color: #b45309; font-weight: 600; }
.device-map-bubble .bubble-readings {
  flex: 1 1 auto;
  min-height: 0;
  list-style: none;
  margin: 8px 0 6px;
  padding: 0 2px 0 0;
  overflow-y: auto;
}
.bubble-empty { margin: 8px 0; font-size: 13px; color: #52655d; }
.bubble-foot {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 10px;
  padding-top: 7px;
}
.bubble-toggle { min-height: 24px; padding: 0 4px; border: 0; background: transparent; color: #4b6458; font: inherit; font-size: 13px; cursor: pointer; }
.bubble-toggle:hover { text-decoration: underline; }
@media (pointer: coarse) { .bubble-toggle, .bubble-detail-link { display: inline-flex; align-items: center; min-height: 44px; } }
.bubble-detail-link {
  margin-left: auto;
  color: #156144;
  font-size: 13px;
  font-weight: 600;
  text-decoration: none;
}
.bubble-detail-link:hover { text-decoration: underline; }
.bubble-readings li { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: baseline; gap: 8px; padding: 5px 0; }
.bubble-readings li + li { border-top: 1px solid #e5ece8; }
.bubble-metric { display: flex; align-items: baseline; flex-wrap: wrap; gap: 4px; }
.bubble-readings strong { text-align: right; font-variant-numeric: tabular-nums; white-space: nowrap; }
.bubble-readings small { color: #4c6458; font-weight: 400; }
.quality-dot { width: 6px; height: 6px; flex: 0 0 6px; border-radius: 50%; background: #718279; }
.quality-dot[data-quality="good"] { background: #468367; }
.quality-dot[data-quality="suspect"] { background: #b45309; }
.quality-dot[data-quality="bad"] { background: #b91c1c; }
</style>
