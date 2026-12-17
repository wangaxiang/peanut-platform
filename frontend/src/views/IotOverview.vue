<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { CircleCheck, Connection, MagicStick } from '@element-plus/icons-vue'
import { ElEmpty, ElSkeleton, ElMessage } from 'element-plus'
import { deploySimulatorKit } from '../api/iot'
import DeviceHealthTag from '../components/common/DeviceHealthTag.vue'
import SimulationBadge from '../components/common/SimulationBadge.vue'
import BaseEChart from '../components/common/BaseEChart.vue'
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
const emit=defineEmits(['copilot'])
function refreshAgentContext(action) {
  if (['ALERT_RESOLVE','IRRIGATION_TASK','PATROL_MISSION'].includes(action?.actionType)) return refresh()
}
defineExpose({copilotPrompt,refreshAgentContext})

const sourceName = metric => ({simulated:'模拟',scenario:'演练',real:'实测'}[metric.reading.source] || '')
const metricHint = metric => [metric.deviceName,sourceName(metric),freshness[metric.freshness]].filter(Boolean).join(' · ')
const sourceLabel = computed(()=>{
  const rows=summary.value?.metrics ?? []
  const devices=new Set(rows.map(row=>row.deviceId ?? row.deviceName))
  const name=devices.size>1 ? '多台设备' : rows[0]?.deviceName?.split('·').at(-1).trim()
  return [name,[...new Set(rows.map(sourceName).filter(Boolean))].join(' / ')].filter(Boolean).join(' · ')
})
const summaryError=ref(''), mapError=ref(''), typeError=ref('')
const loading=ref(true), selected=ref(null), recentView=ref(null)
const freshness={fresh:'数据新鲜',stale:'数据已过期',never:'从未上报'}
const severity={info:'提示',warning:'警告',critical:'严重'}
const integers=new Intl.NumberFormat('zh-CN')
const percentages=new Intl.NumberFormat('zh-CN',{maximumFractionDigits:1})
const soilCode=coreMetrics[0]
let request=0,timer
const selectedRow=computed(()=>spatial.value?.devices?.find(row=>row.id===selected.value))
const soilMetric=computed(()=>summary.value?.metrics.find(metric=>metric.code===soilCode))
const otherMetrics=computed(()=>summary.value?.metrics.filter(metric=>metric.code!==soilCode) ?? [])
const soil=computed(()=>{
  const metric=soilMetric.value
  if (!metric) return null
  const field=props.fieldChoices?.find(item=>item.id===metric.fieldId)
  return soilMoistureStatus(metric.reading.value,metric.fieldCapacityVwc,field?.currentGrowthStage)
})
const soilGauge=computed(()=>{
  const { min, max, percent }=soil.value
  const limit=Math.max(100,Math.ceil(percent/20)*20)
  return { '--fc-start':`${min/limit*100}%`, '--fc-end':`${max/limit*100}%`,
    '--fc-marker':`${Math.min(100, Math.max(0,percent/limit*100))}%` }
})
const situation=computed(()=>{
  const snapshot=summary.value
  if (!snapshot) return {tone:'normal', title:summaryError.value ? '监测概况暂不可用' : '正在汇总监测态势…'}
  if (snapshot.activeAlerts) return {tone:'danger', title:`检测到 ${snapshot.activeAlerts} 条活动告警，建议优先处置`}
  if (snapshot.offline) return {tone:'warn', title:`有 ${snapshot.offline} 台设备离线，建议排查`}
  if (!snapshot.total) return {tone:'normal', title:'当前筛选范围暂无设备'}
  return {tone:'normal', title:props.fieldId ? '当前地块监测平稳 · 全部设备在线' : '当前基地监测平稳 · 全部设备在线'}
})
const activityTab=computed(()=>recentView.value ?? (summary.value?.alerts.length ? 'alerts' : 'events'))
const chartRows=computed(()=>summary.value?.types ?? [])
const typeChartOption=computed(()=>{
  const rows=chartRows.value
  const names=new Map(rows.map(row=>[row.type,row.name]))
  return colors=>({
    color:[colors.green,colors.amber],
    legend:{ bottom:0, itemWidth:12, itemHeight:8, textStyle:{color:colors.ink}, selectedMode:false },
    grid:{ left:108, right:22, top:6, bottom:36 },
    tooltip:{ trigger:'item', formatter:({dataIndex})=>{
      const row=rows[dataIndex]
      return `${row.name}\n在线 ${row.online} 台 · 离线 ${row.total-row.online} 台`
    }},
    xAxis:{ type:'value', minInterval:1, splitNumber:4, axisLabel:{color:colors.muted,hideOverlap:true},
      splitLine:{lineStyle:{color:colors.line}} },
    yAxis:{ type:'category', data:rows.map(row=>row.type), inverse:true, triggerEvent:true, axisTick:{show:false},
      axisLine:{show:false}, axisLabel:{color:colors.ink, width:100, overflow:'truncate', formatter:value=>names.get(value)} },
    series:[
      { name:'在线', type:'bar', stack:'devices', barMaxWidth:16, cursor:'pointer', data:rows.map(row=>row.online) },
      { name:'离线', type:'bar', stack:'devices', barMaxWidth:16, cursor:'pointer', data:rows.map(row=>row.total-row.online) },
    ],
  })
})
function openChartType(event) {
  const type=event.componentType==='yAxis' ? event.value : chartRows.value[event.dataIndex]?.type
  if (type) window.location.hash=link('devices',{deviceType:type})
}
const metricLink=metric=>'#/patrol/devices/'+metric.deviceId+'?tab=live'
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
const deploying=ref(false)
async function deployKit() {
  if(!isIotAdmin.value || deploying.value || !filters.fieldId) return
  deploying.value=true
  try {
    await deploySimulatorKit(filters.fieldId)
    await refresh()
    ElMessage.success('演示套件已部署')
  } catch(error) { ElMessage.error(requestMessage(error,'演示套件部署失败')) }
  finally { deploying.value=false }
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
watch(filters,()=>{recentView.value=null;refresh()})
watch(iotRole,()=>{loadTypes();loadMetrics();refresh()})
onMounted(()=>{iotSession().catch(()=>{});loadTypes();loadMetrics();refresh();connect(topicKey.value);timer=setInterval(()=>{if(!document.hidden&&!loading.value) refresh()},30000)})
onBeforeUnmount(()=>{request++;readingRequest++;clearInterval(timer);clearTimeout(noticeTimer);socket?.deactivate()})
</script>

<template>
  <main class="monitor-page iot-page ops-page iot-workbench dashboard-workbench">
    <header class="bp-page-bar">
      <div><h1>监测驾驶舱</h1><p>地块设备、环境读数与告警动态集中查看。</p></div>
      <div class="iot-actions">
        <button type="button" class="bp-page-action is-quiet" :disabled="!summary || loading" @click="emit('copilot',{fieldId:filters.fieldId,prompt:copilotPrompt(),sendNow:true})">问田间管家</button>
        <a v-if="canEditIot" class="bp-page-action is-primary" :href="link('devices',{add:'1'})"><Connection />接入实机</a>
        <a v-if="isIotAdmin" class="bp-page-action is-simulation" :href="link('devices',{kit:'1'})"><MagicStick />开启模拟</a>
      </div>
    </header>
    <section class="bp-decision-hero ops-hero" :data-tone="situation.tone" aria-labelledby="ops-situation" :aria-busy="loading">
      <div class="ops-hero-copy">
        <h2 id="ops-situation" aria-live="polite">{{ situation.title }}</h2>
        <p v-if="summary" class="ops-hero-summary">
          <span>在线率 {{ summary.onlineRate == null ? '—' : percentages.format(summary.onlineRate)+'%' }}</span>
          <span>今日采样 {{ integers.format(summary.todayPoints) }} 点</span>
          <span v-if="soil">{{ soilMetric.freshness==='fresh' ? soil.label : '墒情读数待复核' }}</span>
        </p>
        <p v-if="summaryError" class="monitor-error" role="alert">{{ summaryError }} <el-button text @click="refresh">重试</el-button></p>
      </div>
      <div class="ops-hero-tools">
        <nav v-if="summary" class="bp-hero-chips" aria-label="设备指标下钻">
          <a class="bp-hero-chip" :href="link('devices')">在线 <strong>{{ summary.online }}/{{ summary.total }}</strong></a>
          <a class="bp-hero-chip" :data-alert="summary.activeAlerts>0" :href="link('analytics',{view:'alerts',status:'open'})">活动告警 <strong>{{ summary.activeAlerts }}</strong></a>
          <a class="bp-hero-chip" :href="link('devices')" :title="`已过期 ${summary.stale} · 从未上报 ${summary.never}`">数据新鲜 <strong>{{ summary.fresh }}</strong></a>
          <a class="bp-hero-chip" :href="link('devices',{status:'maintenance'})">维护工单 <strong>{{ summary.maintenance }}</strong></a>
        </nav>
        <div class="ops-hero-filters" aria-label="总览筛选">
          <label>设备类型<el-select v-model="filters.deviceType" class="botanical-select" :persistent="false" :empty-values="[null, undefined]" aria-label="总览设备类型"><el-option value="" label="全部类型" /><el-option v-for="item in types" :key="item.code" :value="item.code" :label="item.name" /></el-select></label>
          <label>动态范围<el-select v-model="filters.hours" class="botanical-select" :persistent="false" aria-label="动态时间范围"><el-option :value="6" label="6 小时" /><el-option :value="24" label="24 小时" /><el-option :value="168" label="7 天" /><el-option :value="720" label="30 天" /></el-select></label>
        </div>
        <p v-if="typeError" class="monitor-error" role="alert">{{ typeError }} <el-button text @click="loadTypes">重试</el-button></p>
      </div>
    </section>
    <div class="ops-split">
      <section class="monitor-panel ops-section">
        <h2>地块设备分布</h2>
        <div v-if="mapError" class="monitor-error" role="alert">{{ mapError }} <el-button @click="refresh">重试</el-button></div>
        <ElSkeleton v-else-if="loading&&!spatial" :rows="5" />
        <template v-else-if="spatial">
          <div v-if="isIotAdmin && filters.fieldId && spatial.devices?.length===0" class="iot-kit-bar">
            当前筛选下暂无设备
            <el-button type="primary" :loading="deploying" :disabled="loading" @click="deployKit">一键部署演示套件</el-button>
          </div>
          <ElEmpty v-if="!spatial.devices?.length&&!spatial.fields.length" description="暂无匹配的设备和地块" />
          <div v-else class="dashboard-map">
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
          <footer class="ops-map-footer">
            <span class="dashboard-map-legend" title="带虚线的图标使用地块参考位置。"><span class="real-dot" aria-hidden="true"></span>真实设备 <span class="sim-dot" aria-hidden="true"></span>模拟设备</span>
            <small>{{ spatial.truncated ? `地图显示前 ${spatial.devices.length} 台` : `地图共 ${spatial.devices?.length ?? 0} 台设备` }}</small>
            <a :href="link('devices')">查看完整设备台账 →</a>
          </footer>
        </template>
      </section>
      <section class="monitor-panel ops-section">
        <div class="ops-env-heading"><h2>关键环境指标</h2><span v-if="sourceLabel" :title="sourceLabel">{{ sourceLabel }}</span></div>
        <ElSkeleton v-if="loading&&!summary" :rows="3" />
        <p v-else-if="!summary?.metrics.length" class="ops-muted environment-empty">{{ summary ? '当前筛选范围暂无环境指标上报。' : '环境指标暂不可用。' }}</p>
        <a v-if="soilMetric" class="ops-reading ops-soil" :title="metricHint(soilMetric)" :href="metricLink(soilMetric)" :data-tone="soil?.tone">
          <span class="ops-reading-name">土壤墒情<i class="ops-freshness" :data-freshness="soilMetric.freshness" role="img" :aria-label="metricHint(soilMetric)"></i></span>
          <span class="ops-reading-value">
            <strong v-if="soil">{{ soil.percent }}<small>% FC</small></strong>
            <strong v-else>{{ displayValue(soilMetric.reading.value,soilCode) }}<small>{{ soilMetric.reading.unit }} VWC</small></strong>
            <span v-if="soil" class="ops-soil-status">{{ soilMetric.freshness==='fresh' ? soil.label : '读数待复核' }}</span>
          </span>
          <template v-if="soil">
            <span class="ops-fc-gauge" :style="soilGauge" aria-hidden="true"></span>
            <small>适宜区间 {{ soil.min }}–{{ soil.max }}% FC</small>
          </template>
          <small v-else>暂无可用的田间持水量或生育期，无法判断适宜区间。</small>
        </a>
        <div v-if="otherMetrics.length" class="ops-metric-grid">
          <a v-for="metric in otherMetrics" :key="metric.code" class="ops-reading" :title="metricHint(metric)" :href="metricLink(metric)">
            <span class="ops-reading-name">{{ plainMetrics[metric.code]??metric.label }}<i class="ops-freshness" :data-freshness="metric.freshness" role="img" :aria-label="metricHint(metric)"></i></span>
            <strong class="ops-reading-value">{{ displayValue(metric.reading.value,metric.code) }}<small>{{ metric.reading.unit }}</small></strong>
          </a>
        </div>
      </section>
    </div>
    <div v-if="summary" class="ops-bottom">
      <p v-if="!summary.alerts.length && !summary.events.length" class="ops-recent-empty"><CircleCheck aria-hidden="true" />所选时段运行平稳，暂无告警或异常事件</p>
      <section v-else class="monitor-panel ops-section" aria-labelledby="ops-activity-title">
        <header class="ops-section-heading">
          <h2 id="ops-activity-title">近期动态</h2>
          <div class="workbench-tabs" role="group" aria-label="近期动态类型">
            <button type="button" :aria-pressed="activityTab==='alerts'" @click="recentView='alerts'">告警</button>
            <button type="button" :aria-pressed="activityTab==='events'" @click="recentView='events'">设备事件</button>
          </div>
        </header>
        <ul v-if="activityTab==='alerts' && summary.alerts.length" class="ops-activity-list">
          <li v-for="row in summary.alerts" :key="row.id">
            <a :href="link('analytics',{view:'alerts',alertId:row.id})">{{ row.title }}</a>
            <small>{{ severity[row.severity] }} · {{ formatTime(row.time) }}</small>
            <SimulationBadge v-if="row.source==='simulated'" />
          </li>
        </ul>
        <ul v-else-if="activityTab==='events' && summary.events.length" class="ops-activity-list">
          <li v-for="row in summary.events" :key="row.id">
            <a v-if="row.deviceId" :href="'#/patrol/devices/'+row.deviceId+'?tab=events'">{{ row.title }}</a>
            <span v-else>{{ row.title }}</span>
            <small>{{ formatTime(row.time) }}</small>
          </li>
        </ul>
        <p v-else class="ops-muted environment-empty">所选时段暂无{{ activityTab==='alerts' ? '告警' : '设备事件' }}。</p>
      </section>
      <section class="monitor-panel ops-section" aria-labelledby="ops-types-title">
        <h2 id="ops-types-title">设备类型分布</h2>
        <p v-if="!chartRows.length" class="ops-muted">当前筛选范围暂无设备。</p>
        <template v-else>
          <BaseEChart :option="typeChartOption" :style="{height:`${Math.max(160,chartRows.length*26+46)}px`}"
            :label="chartRows.map(row=>`${row.name} 在线 ${row.online} 台，离线 ${row.total-row.online} 台`).join('；')"
            @chart-click="openChartType" />
          <nav class="ops-type-keyboard" aria-label="按设备类型查看台账">
            <a v-for="row in chartRows" :key="row.type" :href="link('devices',{deviceType:row.type})">{{ row.name }}台账</a>
          </nav>
        </template>
      </section>
    </div>
  </main>
</template>

<style scoped>
.device-map-bubble {
  bottom: 14px;
  left: 14px;
  width: min(360px, calc(100% - 28px));
  max-height: calc(100% - 28px);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border: 1px solid var(--ops-line);
  border-radius: 16px;
  color: var(--ops-ink);
  background: var(--ops-paper);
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
  color: var(--ops-muted-color);
}
.bubble-online { color: var(--ops-green); font-weight: 600; }
.bubble-offline { color: var(--ops-amber); font-weight: 600; }
.device-map-bubble .bubble-readings {
  flex: 1 1 auto;
  min-height: 0;
  list-style: none;
  margin: 8px 0 6px;
  padding: 0 2px 0 0;
  overflow-y: auto;
}
.bubble-empty { margin: 8px 0; font-size: 13px; color: var(--ops-muted-color); }
.bubble-foot {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 10px;
  padding-top: 7px;
}
.bubble-toggle { min-height: 24px; padding: 0 4px; border: 0; background: transparent; color: var(--ops-muted-color); font: inherit; font-size: 13px; cursor: pointer; }
.bubble-toggle:hover { text-decoration: underline; }
@media (pointer: coarse) { .bubble-toggle, .bubble-detail-link { display: inline-flex; align-items: center; min-height: 44px; } }
.bubble-detail-link {
  margin-left: auto;
  color: var(--ops-green);
  font-size: 13px;
  font-weight: 600;
  text-decoration: none;
}
.bubble-detail-link:hover { text-decoration: underline; }
.bubble-readings li { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: baseline; gap: 8px; padding: 5px 0; }
.bubble-readings li + li { border-top: 1px solid var(--ops-line); }
.bubble-metric { display: flex; align-items: baseline; flex-wrap: wrap; gap: 4px; }
.bubble-readings strong { text-align: right; font-variant-numeric: tabular-nums; white-space: nowrap; }
.bubble-readings small { color: var(--ops-muted-color); font-weight: 400; }
.quality-dot { width: 6px; height: 6px; flex: 0 0 6px; border-radius: 50%; background: #718279; }
.quality-dot[data-quality="good"] { background: #468367; }
.quality-dot[data-quality="suspect"] { background: #b45309; }
.quality-dot[data-quality="bad"] { background: #b91c1c; }
</style>
