<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import AlertCenter from './AlertCenter.vue'
import SensorMonitoring from './SensorMonitoring.vue'
import TelemetryChart from '../components/TelemetryChart.vue'
import {replaceHashParams} from '../composables/hashRoute'
import { ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessage } from 'element-plus'
import { deploySimulatorKit } from '../api/iot'
import DeviceHealthTag from '../components/common/DeviceHealthTag.vue'
import SimulationBadge from '../components/common/SimulationBadge.vue'

import DeviceLocationMap from '../components/DeviceLocationMap.vue'
import { canEditIot, getDeviceDetail, getDeviceMap, actOnAlert, getAlerts, compareTelemetry, getIotOverview, getMetricDefinitions, iotFields, iotRole, iotSession, isIotAdmin } from '../api/iot'
import { soilMoistureStatus, agronomyBand, hasFieldCapacity } from '../api/agronomy'
import { formatTime, requestMessage } from '../api/patrol'

import { useStompClient } from '../composables/useStompClient'
import { formatMetricValue } from '../composables/telemetryDisplay'
const props=defineProps({route:String,fieldId:Number,fieldChoices:Array})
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
const summary=ref(null), spatial=ref(null)
const plainMetrics={soil_moisture_vwc_pct:'土壤墒情',soil_temp_c:'土壤温度',air_temp_c:'空气温度',air_humidity_pct:'空气湿度'}
const summaryError=ref(''), mapError=ref('')
const loading=ref(true), selected=ref(null), recentView=ref(null)
const freshness={fresh:'数据新鲜',stale:'数据已过期',never:'从未上报'}
const soilCode=coreMetrics[0]
let request=0,timer
const selectedRow=computed(()=>spatial.value?.devices?.find(row=>row.id===selected.value))
const soilMetric=computed(()=>summary.value?.metrics?.find(metric=>metric.code===soilCode))
const soil=computed(()=>{
  const metric=soilMetric.value
  if (metric?.reading?.value==null) return null
  const field=props.fieldChoices?.find(item=>item.id===metric.fieldId)
  return soilMoistureStatus(metric.reading.value,capacity.value,field?.currentGrowthStage)
})
const soilGauge=computed(()=>{
  const { min, max, percent }=soil.value
  const limit=Math.max(100,Math.ceil(percent/20)*20)
  return { '--fc-start':`${min/limit*100}%`, '--fc-end':`${max/limit*100}%`,
    '--fc-marker':`${Math.min(100, Math.max(0,percent/limit*100))}%` }
})
const emit=defineEmits(['copilot','alerts-changed'])
const query=computed(()=>new URLSearchParams(props.route?.split('?')[1]))
const param=k=>query.value.get(k)
const mode=computed(()=>{
  const view=param('view')
  if(view==='history')return 'history'
  if(param('alertId'))return 'home'
  if(view==='alerts')return param('status')&&param('status')!=='open'?'history':'home'
  return ['table','compare'].includes(view)||param('serial')||param('deviceId')?'compare':'home'
})
const center=ref(), advanced=ref(), live=ref(false)
const alerts=ref([]), count=ref(0), alertError=ref(''), busy=ref(false)
const tab=computed(()=>recentView.value??(count.value||param('view')==='alerts'||param('alertId')?'alerts':'map'))
const periods={'1h':[1,'1m','1小时'],'6h':[6,'5m','6小时'],'24h':[24,'15m','24小时'],'7d':[168,'1h','7天'],'30d':[720,'6h','30天']}
const preset=ref('24h'), choice=ref('')
watch([query,()=>props.fieldId],([next,id],[previous,oldId]=[])=>{
  if(previous?.has('alertId')&&!next.has('alertId')&&id===oldId&&next.get('metric')===previous.get('metric')&&next.get('preset')===previous.get('preset')) return
  choice.value=param('metric')||''
  preset.value=Object.hasOwn(periods,param('preset'))?param('preset'):'24h'
  recentView.value=null
},{immediate:true})
const metrics=computed(()=>(summary.value?.metrics??[]).filter(m=>m.reading?.value!=null))
const extras=computed(()=>metrics.value.filter(m=>!coreMetrics.includes(m.code)).map(m=>m.code))
const find=code=>metrics.value.find(m=>m.code===code)
const current=computed(()=>choice.value||[...coreMetrics,...extras.value].find(c=>find(c)?.reading?.value!=null)||soilCode)
const name=code=>plainMetrics[code]||find(code)?.label||metricNames.value.get(code)?.displayName||code
const profile=id=>props.fieldChoices?.find(f=>f.id===id)
const capacity=computed(()=>soilMetric.value?.fieldCapacityVwc??profile(soilMetric.value?.fieldId)?.fieldCapacityVwc)
const relative=computed(()=>hasFieldCapacity(capacity.value))
const unit=c=>c===soilCode?(relative.value?'% FC':'% VWC'):find(c)?.reading.unit||''
function value(c){
  const n=find(c)?.reading.value
  if(n==null) return '—'
  return c===soilCode&&relative.value?(n*100/capacity.value).toFixed(1):displayValue(n,c)
}
function hint(c){
  const m=find(c)
  return m?[m.deviceName,m.reading.source==='simulated'?'模拟':'实测',formatTime(m.reading.timestamp),freshness[m.freshness]].filter(Boolean).join(' · '):'暂无读数'
}
const band=computed(()=>current.value===soilCode&&relative.value?
  agronomyBand(profile(soilMetric.value.fieldId)?.currentGrowthStage,'relative_fc_pct',capacity.value):null)
const points=ref([]), bounds=ref([]), chartError=ref(''), fetching=ref(false)
const series=computed(()=>[{
  label:name(current.value)+' · '+unit(current.value),simulated:find(current.value)?.reading.source==='simulated',
  data:points.value,thresholds:band.value?[{name:'缺水参考',value:band.value.min,agronomy:true}]:[]
}])
let chartRequest=0
async function curve(){
  const token=++chartRequest
  const code=current.value, m=find(code)
  chartError.value=''
  fetching.value=false
  if(!m||mode.value!=='home'){points.value=[];return}
  fetching.value=true
  const [hours,interval]=periods[preset.value]
  const end=Date.now(),start=end-hours*3600000
  try{
    const data=await compareTelemetry({deviceIds:String(m.deviceId),metrics:code,interval,
      source:m.reading.source,start:new Date(start).toISOString(),end:new Date(end).toISOString()})
    if(token!==chartRequest)return
    bounds.value=[start,end]
    points.value=data.rows.map(row=>({x:Date.parse(row.time),y:code===soilCode&&relative.value&&row.value!=null?row.value*100/capacity.value:row.value}))
  }catch(e){if(token===chartRequest)chartError.value=requestMessage(e,'曲线暂时无法读取')}
  finally{if(token===chartRequest)fetching.value=false}
}
watch([current,preset,mode],()=>{points.value=[];curve()})
function copilotPrompt(){
  if(mode.value==='compare')return advanced.value?.copilotPrompt()
  const c=current.value, last=points.value.filter(p=>Number.isFinite(p.y)).slice(-6)
  const diff=last.at(-1)?.y-last[0]?.y
  const trend=last.length<2?'样本不足':diff>0?'上升':diff<0?'下降':'平稳'
  return '请给出田间排查建议，区分模拟和实测。'+name(c)+' '+value(c)+unit(c)+'（'+hint(c)+'），近'+periods[preset.value][2]+'末段趋势'+trend+
    '。活动告警'+(alertError.value?'暂不可查':count.value+'条 '+alerts.value.slice(0,6).map(a=>a.title+(a.source==='simulated'?'（演示）':'')).join('、'))
}
function refreshAgentContext(action){
  center.value?.refreshAgentContext(action)
  return refresh()
}
defineExpose({copilotPrompt,refreshAgentContext})
async function act(row,action){
  if(busy.value)return
  busy.value=true
  try{
    await actOnAlert(row.id,action,'')
    ElMessage.success(action==='resolve'?'告警已解决':'告警已确认')
    await changed()
  }catch(e){ElMessage.error(requestMessage(e,'处置失败'))}
  finally{busy.value=false}
}
function changed(){emit('alerts-changed');return refresh()}
function navigate(view){
  replaceHashParams({view,alertId:null,serial:null,deviceId:view==='table'?find(current.value)?.deviceId:view?param('deviceId'):null,
    metric:current.value,preset:preset.value,status:null})
}
const situation=computed(()=>{
  const s=summary.value
  if(alertError.value||summaryError.value)return alertError.value||summaryError.value
  if(!s)return '正在查看田间实况…'
  const area=profile(props.fieldId)?.name||'当前基地'
  if(count.value)return area+'有 '+count.value+' 条活动告警待处理'
  if(!s.total)return area+'暂无接入设备'
  if(s.online<s.total)return area+'有 '+(s.total-s.online)+' 台设备未在线'
  return area+'运行平稳 · 全部 '+s.total+' 台设备在线'
})
function devices(params){location.hash=link('devices',params)}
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
  const [head,map,list]=await Promise.allSettled([getIotOverview(args),getDeviceMap(args),getAlerts({fieldId:args.fieldId,source:"all",status:"open",size:100,page:0})])
  if(id!==request) return
  if(head.status==='fulfilled') {summary.value=head.value;summaryError.value=''}
  else {summary.value=null;summaryError.value=requestMessage(head.reason,'读取监测总览失败')}
  if(map.status==='fulfilled') {spatial.value=map.value;mapError.value=''}
  else {spatial.value=null;mapError.value=requestMessage(map.reason,'读取设备地图失败')}
  if(list.status==='fulfilled'){
    alerts.value=list.value.content
    count.value=list.value.totalElements
    alertError.value=''
  }else alertError.value=requestMessage(list.reason,'告警读取失败')
  loading.value=false
  curve()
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
  if(notice.alertId)emit('alerts-changed')
  if(notice.deviceId===selected.value&&notice.metrics) {
    readings.value={...readings.value,...notice.metrics}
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
  live.value=false
  const previous=socket
  socket=undefined
  statusSubscription=undefined
  previous?.deactivate()
  if(!key) return
  const client=useStompClient(key.split(','),receive,state=>{
    if(client!==socket) return
    live.value=state==='live'
    if(state==='live') subscribeSelected()
    else statusSubscription=undefined
  })
  socket=client
  socket.activate()
}
watch(()=>props.fieldId,id=>{filters.fieldId=id})
watch(topicKey,connect)
watch(selected,subscribeSelected)
watch(filters,()=>{closeBubble();summary.value=null;alerts.value=[];count.value=0;points.value=[];refresh()})
watch(iotRole,()=>{loadMetrics();refresh()})
onMounted(()=>{iotSession().catch(()=>{});loadMetrics();refresh();connect(topicKey.value);timer=setInterval(()=>{if(!document.hidden&&!loading.value) refresh()},30000)})
onBeforeUnmount(()=>{request++;chartRequest++;readingRequest++;clearInterval(timer);clearTimeout(noticeTimer);socket?.deactivate()})
</script>
<template>
  <section class="iot-workbench analytics-workbench station">
    <button v-if="mode!=='home'" class="back" @click="navigate(null)">← 返回监测与告警</button>
    <SensorMonitoring v-if="mode==='compare'" :key="route" ref="advanced" embedded v-bind="props" @copilot="emit('copilot',$event)" />
    <AlertCenter v-else ref="center" :key="mode" embedded :field-id="fieldId" :drawers-only="mode==='home'"
      @alerts-changed="changed" @copilot="emit('copilot',$event)" />
    <template v-if="mode==='home'">
      <header class="bp-page-bar">
        <div><h1>监测与告警</h1><p>环境实况、趋势曲线与田间告警一屏闭环</p></div>
        <div class="tools">
          <button class="ask is-hero-btn" @click="emit('copilot',{fieldId,prompt:copilotPrompt(),sendNow:true})">问田间管家</button>
          <button @click="center.openRules()">告警规则</button>
          <ElDropdown trigger="click" placement="bottom-end">
            <button>更多工具 ▾</button>
            <template #dropdown><ElDropdownMenu>
              <ElDropdownItem @click="navigate('compare')">多地块高级对比</ElDropdownItem>
              <ElDropdownItem @click="navigate('history')">全部历史告警</ElDropdownItem>
              <ElDropdownItem divided :disabled="!canEditIot" @click="devices({add:1})">接入真实设备</ElDropdownItem>
              <ElDropdownItem :disabled="!isIotAdmin||deploying" @click="fieldId?deployKit():devices({kit:1})">一键开启模拟套件</ElDropdownItem>
            </ElDropdownMenu></template>
          </ElDropdown>
        </div>
      </header>
      <div class="outlook" :class="{warning:count||alertError||summaryError||summary?.offline}">
        <strong><i class="pulse"/>{{ situation }}</strong>
        <nav>
          <a :href="link('devices')">在线 {{ summary?.online??'—' }}/{{ summary?.total??'—' }}</a>
          <button @click="recentView='alerts'">活动告警 {{ alertError?'—':count }}</button>
          <a :href="link('devices',{status:'maintenance'})">维护工单 {{ summary?.maintenance??'—' }}</a>
        </nav>
      </div>
      <div class="layout">
        <section class="stage">
          <div class="tiles">
            <button v-for="c in coreMetrics" :key="c" :title="hint(c)" :aria-pressed="current===c" @click="choice=c">
              <span>{{ name(c) }}<small v-if="c===soilCode&&soil" :class="soil.tone">{{ {dry:'偏干',normal:'适宜',wet:'偏湿'}[soil.tone] }}</small></span>
              <strong>{{ value(c) }} <em v-if="value(c)!=='—'">{{ unit(c) }}</em></strong>
              <i v-if="c===soilCode&&soil" class="gauge" :style="soilGauge"/>
            </button>
          </div>
          <div v-if="extras.length" class="extras">
            <button v-for="c in extras" :key="c" :title="hint(c)" :aria-pressed="current===c" @click="choice=c">{{ name(c) }} {{ value(c) }} {{ unit(c) }}</button>
          </div>
          <div class="toolbar">
            <h2><i class="pulse" :class="{idle:!live}" :title="live?'实时推送中':'定时更新中'"/>{{ name(current) }} · 近 {{ periods[preset][2] }}变化</h2>
            <nav><div class="switch">
              <button v-for="(item,k) in periods" :key="k" :aria-pressed="preset===k" @click="preset=k">{{ item[2] }}</button>
            </div><button @click="navigate('table')">数据表 / 导出</button></nav>
          </div>
          <div v-if="chartError" class="empty">{{ chartError }} <button @click="curve">重试</button></div>
          <TelemetryChart v-else-if="points.length" compact :series="series" :bounds="bounds" :unit="unit(current).replace(' ','')" :band="band"/>
          <div v-else class="empty">
            {{ loading||fetching?'正在读取曲线…':'该时段暂无读数' }}
            <button v-if="summary?.total===0&&isIotAdmin" class="ask" :disabled="deploying" @click="fieldId?deployKit():devices({kit:1})">一键部署演示套件</button>
          </div>
        </section>
        <aside class="side">
          <nav class="switch">
            <button :aria-pressed="tab==='alerts'" @click="recentView='alerts'">实时告警 <b v-if="count">{{ count }}</b></button>
            <button :aria-pressed="tab==='map'" @click="recentView='map'">设备分布</button>
          </nav>
          <template v-if="tab==='alerts'">
            <div v-if="alertError" class="empty">{{ alertError }} <button @click="refresh">重试</button></div>
            <TransitionGroup v-else-if="alerts.length" tag="div" class="feed" name="notice">
              <article v-for="row in alerts" :key="row.id" :class="row.severity">
                <div>
                  <strong>{{ row.title }}</strong> <small v-if="row.source==='simulated'">演示</small>
                  <p><template v-if="row.observed!=null">实测 {{ displayValue(row.observed,row.metric) }}{{ metricNames.get(row.metric)?.canonicalUnit }} · </template>{{ formatTime(row.triggeredAt) }}</p>
                </div>
                <nav>
                  <button v-if="canEditIot&&row.status==='active'" :disabled="busy" @click="act(row,'acknowledge')">确认</button>
                  <button v-if="canEditIot" class="ask" :disabled="busy" @click="act(row,'resolve')">解决</button>
                  <button @click="center.show(row.id)">详情</button>
                </nav>
              </article>
            </TransitionGroup>
            <div v-else class="empty">{{ loading?'正在核对告警…':'✓ 田间平稳，暂无活动告警' }}</div>
            <button class="more" @click="navigate('history')">查看全部历史告警 →</button>
          </template>
          <template v-else>
            <div v-if="mapError" class="empty">{{ mapError }} <button @click="refresh">重试</button></div>
            <template v-else-if="spatial">
<el-empty v-if="!spatial.devices?.length&&!spatial.fields.length" description="暂无匹配的设备和地块" />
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

            </template>
            <footer><span class="dashboard-map-legend"><span class="real-dot"/>真实 <span class="sim-dot"/>模拟</span><a :href="link('devices')">前往设备管理 →</a></footer>
          </template>
        </aside>
      </div>
    </template>
  </section>
</template>
<style scoped>
.station{color:#143326;gap:14px}
.station :deep(.alert-host){display:contents}
.tools,.outlook,nav,.toolbar,footer,.tiles span,.extras,article{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.outlook,.toolbar,footer,.tiles span,article{justify-content:space-between}
button,.outlook a,.side footer a,.back{font:inherit;font-size:13px;cursor:pointer;color:#28533f;background:white;border:1px solid #e2ece6;border-radius:10px;padding:9px 12px;text-decoration:none;transition:background .18s,box-shadow .18s}
button:hover,.outlook a:hover{background:#eef7f2;box-shadow:0 2px 9px #14332612}
button:disabled{opacity:.55;cursor:wait}
.ask,.outlook,.normal{color:#155e42;background:#e6f4ec;border-color:transparent}
.tools .is-hero-btn{background:#155e42;color:#fff;font-weight:650;border-color:#155e42}
.tools .is-hero-btn:hover{background:#114e36;color:#fff;box-shadow:0 4px 12px #155e4228}
.back{justify-self:start}
.outlook{padding:10px 16px;border-radius:14px;font-size:14px}
.outlook a,.outlook button,.extras button{padding:6px 11px;border-radius:999px;background:#ffffffbd;border-color:transparent}
.outlook.warning,.dry{background:#fff3df;color:#8a4b08}
.pulse{display:inline-block;width:8px;height:8px;background:currentColor;margin:0 10px 1px 2px;border-radius:50%;animation:beat 2.5s ease infinite}
@keyframes beat{50%{box-shadow:0 0 0 5px color-mix(in srgb,currentColor 12%,transparent)}}
.idle{color:#a0b4a9;animation:none}
.layout{display:grid;grid-template-columns:minmax(0,65fr) minmax(0,35fr);gap:16px}
.stage,.side{background:white;border:1px solid #e2ece6;border-radius:18px;padding:18px;min-width:0}
.tiles{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px}
.tiles button{position:relative;text-align:left;padding:14px 11px 23px;border-radius:14px;border-color:transparent;background:#f6faf7;color:#143326}
.tiles span{gap:2px;height:22px;white-space:nowrap}
.tiles strong{display:block;font-size:clamp(23px,2vw,30px);margin-top:7px;letter-spacing:-.6px;white-space:nowrap}
em{font-size:12px;font-style:normal;letter-spacing:0;color:#587265}
small,.side b{font-size:11px;padding:3px 6px;border-radius:99px;background:#f1f5f2;color:#657a6f}
small.normal{background:#e6f4ec;color:#155e42}
small.dry{background:#fff3df;color:#8a4b08}
.wet{background:#e6f1fc;color:#1e5c94}
.gauge{position:absolute;bottom:11px;left:12px;right:12px;height:4px;border-radius:6px;background:linear-gradient(to right,#efbb78 var(--fc-start),#59ac80 var(--fc-start) var(--fc-end),#8cbfe6 var(--fc-end))}
.gauge:after{content:'';position:absolute;left:var(--fc-marker);top:50%;transform:translate(-50%,-50%);width:8px;height:8px;border-radius:50%;background:#155e42;border:2px solid white;box-shadow:0 1px 4px #14332644}
.extras{margin-top:10px;gap:5px}
.extras button{background:#f6faf7;font-size:11.5px;padding:4px 9px}
.tiles button[aria-pressed=true],.extras button[aria-pressed=true]{background:#eef7f2;border-color:#155e42;box-shadow:inset 0 0 0 .5px #155e42,0 4px 12px #155e4212}
.toolbar{margin:18px 0 10px}
h2{font-size:16px;margin:0}
.switch{background:#eef4f0;padding:3px;border-radius:11px;gap:2px;flex-wrap:nowrap}
.switch button{background:transparent;border:0;flex:1;white-space:nowrap;padding:7px 10px;color:#4a6657;border-radius:8px;box-shadow:none}
.switch button:hover{background:#ffffff88;box-shadow:none}
.switch button:focus:not(:focus-visible){outline:none}
.switch button[aria-pressed=true]{background:#155e42;color:#fff;font-weight:650;box-shadow:0 2px 6px #155e4224}
.side .switch button[aria-pressed=true] b{background:#fff;color:#b4342b}
.toolbar button,article button{font-size:12px;padding:7px}
.stage :deep(.telemetry-chart){padding:0;border:0;box-shadow:none}
.stage :deep(.telemetry-chart-actions){display:flex;flex-wrap:wrap;gap:4px}
.stage :deep(.el-button){margin:0}
.side{display:flex;flex-direction:column;gap:14px}
.side b{background:#fdeceb;color:#b4342b}
.feed{overflow:auto;flex:1 1 0;min-height:260px}
article{position:relative;padding:14px 2px 14px 12px;border-bottom:1px solid #e2ece6;font-size:14px}
article:before{content:'';position:absolute;inset:16px auto 16px 0;width:3px;background:#a7b6af;border-radius:4px}
article.critical:before{background:#d45648}
article.warning:before{background:#eea744}
article p{margin:6px 0 0;color:#60786b;font-size:12px}
article nav{margin-left:auto;gap:4px}
.empty{display:grid;place-content:center;justify-items:center;gap:14px;min-height:250px;color:#40735a;font-size:14px}
.more,footer{margin-top:auto}
.side .dashboard-map{flex:1}
.side :deep(.iot-location-canvas){height:100%;min-height:320px;border:0;border-radius:12px}
.side :deep(.device-location-shell){position:absolute;inset:0}
.side .device-map-bubble{background:#fffffff0;backdrop-filter:blur(12px);max-height:90%;overflow:auto}
.notice-enter-active,.notice-leave-active{transition:.22s}
.notice-enter-from,.notice-leave-to{opacity:0;transform:translateY(6px)}
@media(max-width:1240px){.tiles{grid-template-columns:repeat(2,minmax(0,1fr))}}
@media(max-width:980px){.layout{grid-template-columns:100%}.feed{flex:auto;max-height:420px}.side .dashboard-map{min-height:340px}}
@media(max-width:760px){
.stage,.side,.outlook{padding:12px}
.tools,.outlook nav{gap:4px}
.tools button,.outlook a,.outlook button,.toolbar button{font-size:12px;padding:7px 6px}
.tiles button{padding-inline:7px}
.tiles span{font-size:12px}
.tiles strong{font-size:23px}
.tiles{gap:6px}
.toolbar nav{gap:5px}
}
@media(prefers-reduced-motion:reduce){.pulse{animation:none}}
</style>
