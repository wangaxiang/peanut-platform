<script setup>
import { Bell } from '@element-plus/icons-vue'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElCheckbox, ElDrawer, ElEmpty, ElMessage, ElMessageBox, ElSkeleton, ElTag } from 'element-plus'
import { useStompClient } from '../composables/useStompClient'
import { replaceHashParams } from '../composables/hashRoute'
import { createMaintenance, getDevices } from '../api/devices'
import { createEvent } from '../api/fields'
import { alertPrescriptionLink } from '../api/prescriptions'
import { alertIrrigationLink } from '../api/irrigation'
import { useAuthStore } from '../stores/auth'
import FarmEventForm from '../components/FarmEventForm.vue'
import { actOnAlert, alertStats, canEditIot, getAlert, getAlertRules, getAlerts, getDeviceTypes,
  getMetricDefinitions, iotFields, iotRole, isIotAdmin, toggleAlertRule } from '../api/iot'
import { requestMessage } from '../api/patrol'
import TelemetryChart from '../components/TelemetryChart.vue'
import AlertRuleForm from '../components/AlertRuleForm.vue'

const props=defineProps({fieldId:Number, embedded:Boolean, drawersOnly:Boolean})
const emit=defineEmits(['copilot','alerts-changed'])
const auth=useAuthStore()
const remedyLink = row => !auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role) ? alertPrescriptionLink(row) : undefined
const irrigationLink = row => !auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role) ? alertIrrigationLink(row) : undefined
const kinds={metric_threshold:'指标阈值',offline:'设备离线',low_battery:'设备低电量',low_signal:'设备低信号',
  data_timeout:'上报超时',fault:'设备故障',sensor_stuck:'传感器卡死',data_anomaly:'遥测异常'}
const severities={info:'提示',warning:'警告',critical:'严重'}
const statuses={active:'待确认',acknowledged:'已确认',resolved:'已解决',closed:'已关闭'}
const operationLabels={triggered:'触发',recovered:'自动恢复',acknowledge:'确认',resolve:'解决',close:'关闭',note:'添加备注'}
const sourceLabels={simulated:'模拟数据',real:'真实设备'}
const date=new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',dateStyle:'short',timeStyle:'medium'})
const formatTime=value=>date.format(new Date(value))
const number=new Intl.NumberFormat('zh-CN',{maximumFractionDigits:6})
const defaultFilters=()=>({fieldId:props.fieldId,deviceId:null,deviceType:'',kind:'',status:'',severity:'',source:'all',start:'',end:''})
const filters=reactive(defaultFilters())
const includeSimulated=computed({
  get:()=>filters.source!=='real',
  set:value=>{
    filters.source=value?'all':'real'
    if (!value&&detail.value?.alert.source==='simulated') detailOpen.value=false
  },
})
const page=ref(1), total=ref(0), rows=ref([]), stats=ref(null), metrics=ref([]), devices=ref([]), types=ref([])
const listError=ref(''), directoryError=ref(''), loading=ref(false)
const detailOpen=ref(false), detailId=ref(null), detail=ref(null), detailLoading=ref(false), detailError=ref('')
const note=ref(''), actionBusy=ref(false)
const moreFilters=ref(false)
const maintenanceBusy=ref(false)
const maintenanceAlerts=ref(new Set())
const hardwareKinds=['offline','low_battery','low_signal','fault','data_timeout','sensor_stuck','data_anomaly']
const hardwareAlert=computed(()=>hardwareKinds.includes(detail.value?.alert.kind)
  || ['battery_pct','signal_strength_pct'].includes(detail.value?.alert.metric))
const agronomyAlert=computed(()=>detail.value?.alert.kind==='metric_threshold'&&!hardwareAlert.value)
const pestRelated=computed(()=>/humidity|leaf_wetness|insect|spore/.test(detail.value?.alert.metric??'')
  || /高湿|虫情|孢子|病害/.test(detail.value?.alert.title??''))
const canMaintain=computed(()=>canEditIot.value&&hardwareAlert.value&&detail.value?.alert.deviceId
  && (detail.value.alert.source!=='simulated'||isIotAdmin.value))
const eventOpen=ref(false), eventDefaults=ref(null), savingEvent=ref(false), eventError=ref('')
const resolveAfterSave=ref(false)
const canResolve=computed(()=>activeActions.value.includes('resolve'))
const rulesOpen=ref(false), ruleRows=ref([]), rulesLoading=ref(false), rulesError=ref(''), editing=ref(false), draft=ref(null)
let listRequest=0, detailRequest=0, browserTimer, notificationTimer, filterTimer, socket

const metricNames=computed(()=>Object.fromEntries(metrics.value.map(item=>[item.code,item])))
const availableDevices=computed(()=>devices.value.filter(item=>!filters.fieldId||item.fieldId===filters.fieldId))
const activeActions=computed(()=>{
  if(!detail.value||!canEditIot.value) return []
  return {active:['acknowledge','resolve','note'],acknowledged:['resolve','note'],resolved:['close','note'],closed:['note']}[detail.value.alert.status]
})
const chartSeries=computed(()=>{
  const current=detail.value
  if(!current?.chart?.points.length) return []
  const row=current.alert
  const rule=row.details.rule
  return [{
    label:(metricNames.value[row.metric]?.displayName??row.metric)+' · '+sourceLabels[row.source],
    simulated:row.source==='simulated',
    data:current.chart.points.map(point=>({x:Date.parse(point.time),y:point.value})),
    thresholds:row.threshold===null?[]:[
      {name:'触发阈值',value:row.threshold},
      ...(rule?.recovery==null?[]:[{name:'恢复阈值',value:rule.recovery}]),
    ],
  }]
})

let linkedAlert
function hashFilter() {
  if(!['#/patrol/analytics','#/patrol/overview'].includes(location.hash.split('?')[0])) return
  const params=new URLSearchParams(location.hash.split('?')[1])
  const asId=key=>/^\d{1,15}$/.test(params.get(key))?Number(params.get(key)):undefined
  filters.fieldId=asId('fieldId')??props.fieldId
  filters.deviceId=asId('deviceId')
  for(const key of ['status','deviceType','kind','severity']) filters[key]=params.get(key)??''
  for(const key of ['start','end']) {
    const value=params.get(key)
    if(value && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(value) && Number.isFinite(Date.parse(value))) filters[key]=value
  }
  const source=params.get('source')
  filters.source=source==='real'||source==='simulated'?source:'all'
  const id=asId('alertId')
  if(id && id!==linkedAlert) show(id)
  else if(!id && linkedAlert) detailOpen.value=false
  linkedAlert=id
}
function closeDetail() {
  detailRequest++
  const params=new URLSearchParams(location.hash.split('?')[1])
  if(['#/patrol/analytics','#/patrol/overview'].includes(location.hash.split('?')[0])
      && (params.get('view')==='alerts'||params.has('alertId'))) {
    replaceHashParams({alertId:null})
  }
}
function resetFilters() {
  moreFilters.value=false
  Object.assign(filters,defaultFilters())
  page.value=1
  replaceHashParams({fieldId:null,deviceId:null,deviceType:null,kind:null,severity:null,start:null,end:null,source:null,status:null,alertId:null,tab:null})
}

function ruleSummary(rule) {
  const scope=rule.scope==='device'
    ? (devices.value.find(row=>row.id===rule.deviceId)?.deviceName??`设备 #${rule.deviceId}`)
    : rule.scope==='device_type'
      ? (types.value.find(row=>row.code===rule.deviceType)?.name??rule.deviceType) : '全部设备'
  const metric=metricNames.value[rule.metric]
  const comparison={lt:'<',lte:'≤',gt:'>',gte:'≥',eq:'='}[rule.comparison]
  const threshold=rule.threshold==null?'':rule.kind==='data_timeout'
    ? `超时 ${rule.threshold} 秒` : `${comparison} ${rule.threshold} ${metric?.canonicalUnit??''}`.trim()
  return [sourceLabels[rule.sourceScope??'real'],scope,metric?.displayName??rule.metric??kinds[rule.kind],
    threshold,`持续 ${rule.durationSeconds} 秒`].filter(Boolean).join(' · ')
}
watch(()=>props.fieldId,id=>{filters.fieldId=id})
function query() {
  const output={page:page.value-1,size:20}
  for(const key of ['fieldId','deviceId','deviceType','kind','status','severity','source']) {
    if(filters[key]) output[key]=filters[key]
  }
  for(const key of ['start','end']) if(filters[key]) output[key]=new Date(filters[key]+'+08:00').toISOString()
  return output
}
async function load(silent=false) {
  if(props.drawersOnly) return
  const request=++listRequest
  if(!silent) loading.value=true
  try {
    const params=query()
    const [result,counts]=await Promise.all([getAlerts(params),alertStats(params)])
    if(request!==listRequest) return
    rows.value=result.content;total.value=result.totalElements;stats.value=counts;listError.value=''
  } catch(error) {
    if(request===listRequest) listError.value=requestMessage(error,'无法读取告警')
  } finally { if(request===listRequest) loading.value=false }
}
async function directory() {
  try {
    const [registry,definitions,options]=await Promise.all([getDevices({size:200}),getMetricDefinitions(),getDeviceTypes()])
    devices.value=registry.content;metrics.value=definitions;types.value=options;directoryError.value=''
  } catch(error) { directoryError.value=requestMessage(error,'无法读取设备和指标') }
}
async function show(id,silent=false) {
  const request=++detailRequest
  if(!silent) {
    detailId.value=id;detail.value=null;note.value=''
    detailOpen.value=true;detailLoading.value=true;detailError.value=''
  }
  try {
    const result=await getAlert(id)
    if(request!==detailRequest) return
    if(!props.drawersOnly&&result.alert.source==='simulated'&&!includeSimulated.value) {
      detailError.value='这条告警来自演示沙盒，请开启「包含模拟演示数据」后查看'
      return
    }
    detail.value=result
    detailError.value=''
  } catch(error) {
    if(request===detailRequest) detailError.value=requestMessage(error,'无法读取告警详情')
  } finally { if(request===detailRequest) detailLoading.value=false }
}
watch(()=>[filters.deviceId,filters.kind,filters.deviceType,filters.start,filters.end], values=>{
  if(values.some(Boolean)) moreFilters.value=true
})
function quickAction(row) {
  if(!canEditIot.value) return
  return {active:'acknowledge',acknowledged:'resolve'}[row.status]
}
async function handleRow(row) {
  const action=quickAction(row)
  if(!action || actionBusy.value) return
  actionBusy.value=true
  try {
    await actOnAlert(row.id,action,'')
    emit('alerts-changed')
    await load(true)
    ElMessage.success(action==='resolve'?'告警已解决':'告警已确认')
  } catch(error) { ElMessage.error(requestMessage(error,'告警处置失败')) }
  finally { actionBusy.value=false }
}
async function act(action) {
  if(action==='note'&&!note.value.trim()) return
  if(action==='close') {
    try { await ElMessageBox.confirm('关闭后仍可以查询历史和添加备注','关闭告警',{confirmButtonText:'确认关闭',cancelButtonText:'取消',type:'warning'}) }
    catch { return }
  }
  actionBusy.value=true
  try {
    const id=detailId.value
    await actOnAlert(id,action,note.value)
    emit('alerts-changed')
    note.value=''
    await Promise.all([show(id,true),load(true)])
    ElMessage.success(action==='note'?'备注已添加':'告警已更新')
  } catch(error) { ElMessage.error(requestMessage(error,'告警处置失败')) }
  finally { actionBusy.value=false }
}
async function loadRules() {
  rulesLoading.value=true;rulesError.value=''
  try { ruleRows.value=await getAlertRules() }
  catch(error){rulesError.value=requestMessage(error,'无法读取规则')}
  finally{rulesLoading.value=false}
}
function openRules() { rulesOpen.value=true;editing.value=false;loadRules() }
function refreshAgentContext(action) {
  if (action?.actionType!=='ALERT_RESOLVE') return
  return Promise.all([load(true),detailOpen.value && detailId.value && show(detailId.value,true)])
}
defineExpose({show,openRules,refreshAgentContext})
function editRule(rule=null) { draft.value=rule;editing.value=true }
async function toggle(rule) {
  if(rule.enabled) {
    try { await ElMessageBox.confirm('暂停该规则继续判定，已有告警可继续处置','停用规则',{confirmButtonText:'确认停用',cancelButtonText:'取消',type:'warning'}) }
    catch { return }
  }
  rulesLoading.value=true
  try { await toggleAlertRule(rule.id,!rule.enabled); await loadRules(); ElMessage.success('规则状态已更新') }
  catch(error){rulesError.value=requestMessage(error,'规则状态更新失败')}
  finally{rulesLoading.value=false}
}
function duration(row) {
  const end=row.resolvedAt?Date.parse(row.resolvedAt):Date.now()
  const minutes=Math.max(0,Math.floor((end-Date.parse(row.triggeredAt))/60000))
  return minutes<1?'不足 1 分钟':minutes<60?minutes+' 分钟':Math.floor(minutes/60)+' 小时 '+minutes%60+' 分钟'
}
function diagnosisPrompt() {
  const row=detail.value.alert
  const metric=metricNames.value[row.metric]
  const reading=value=>Number.isFinite(value)
    ? [number.format(value),metric?.canonicalUnit??detail.value.chart?.unit].filter(Boolean).join(' ') : '未记录'
  const context=[
    '告警：'+row.title,
    '来源：'+sourceLabels[row.source],
    '指标：'+(metric?.displayName??row.metric??'不适用'),
    '观测值：'+reading(row.observed),
    '阈值：'+reading(row.threshold),
    '持续时长：'+duration(row),
  ]
  return (hardwareAlert.value?'请给出设备现场排查、维护与恢复上报的步骤。':'请结合地块生育期给出现场排查、处置和复查建议。确认缺水请直接起草水肥补灌任务卡，养分或病虫异常请起草对应变量施肥或植保处方，如需巡查请起草无人机巡田任务卡供我确认。依据不足时先询问。')
    +'请区分模拟与实测。\n'+context.join('；')
}
async function startMaintenance() {
  if(!canMaintain.value||maintenanceBusy.value) return
  const row=detail.value.alert
  if(maintenanceAlerts.value.has(row.id)) return
  maintenanceBusy.value=true
  try {
    await createMaintenance(row.deviceId,{maintenanceType:row.kind==='low_battery'?'battery':row.kind==='fault'?'repair':'inspection',
      status:'planned',priority:row.severity==='critical'?'urgent':'normal',
      description:`来源：${sourceLabels[row.source]}告警 #${row.id} ${row.title}\n${row.message??''}`.slice(0,4000)})
    maintenanceAlerts.value.add(row.id)
    ElMessage.success('维护工单已创建')
  } catch(error) { ElMessage.error(requestMessage(error,'创建维护工单失败')) }
  finally { maintenanceBusy.value=false }
}
function openFarmEvent() {
  const row=detail.value?.alert
  if (!row?.fieldId||!canEditIot.value||savingEvent.value) return
  const description=[row.title,row.message].filter(Boolean).join(' ')
  const lowMoisture=row.kind==='metric_threshold'&&row.metric==='soil_moisture_vwc_pct'
    && Number.isFinite(row.observed)&&Number.isFinite(row.threshold)&&row.observed<row.threshold
  const irrigation=lowMoisture||/缺水|干旱|墒情偏低|墒情不足/.test(description)
  const spraying=!irrigation&&/病虫害|病害|虫害|叶斑病|白绢病|蚜虫/.test(description)
  const suggestion=irrigation?'核对田间墒情并填写实际灌溉情况。':spraying?'核查病虫害并填写实际用药情况。'
    : /高温|热害/.test(description)?'巡检记录：复核田间高温影响与地温探头。'
    : /低温|寒害|霜冻/.test(description)?'巡检记录：复核低温影响与地温探头。'
    : '巡检记录：复核现场及设备状态，填写实际处置情况。'
  eventDefaults.value={
    eventType:irrigation?'irrigate':spraying?'spray':'inspect',
    remark:`来源：${sourceLabels[row.source]}告警 #${row.id}「${row.title}」。${suggestion}`,
  }
  eventError.value=''
  resolveAfterSave.value=false
  eventOpen.value=true
}
async function saveFarmEvent(values) {
  const row=detail.value?.alert
  if(!row?.fieldId||!canEditIot.value||savingEvent.value) return
  const resolve=resolveAfterSave.value&&canResolve.value
  savingEvent.value=true
  eventError.value=''
  try {
    await createEvent(row.fieldId,values)
  } catch(error) {
    eventError.value=requestMessage(error,'农事记录保存失败')
    savingEvent.value=false
    return
  }
  try {
    if(resolve) {
      await actOnAlert(row.id,'resolve','已记录地块农事，请查看对应地块台账。')
      emit('alerts-changed')
      if(detailId.value===row.id&&detailOpen.value) await show(row.id,true)
      await load(true)
    }
    ElMessage.success(resolve?'农事已保存，告警已解决':'农事已保存')
  } catch(error) {
    ElMessage.warning('农事已保存。'+requestMessage(error,'告警未能同步解决，请在告警详情处理。'))
  } finally {
    eventOpen.value=false
    savingEvent.value=false
  }
}
function connect() {
  if(props.drawersOnly) return
  socket?.deactivate()
  if(!iotRole.value) return
  const topics=iotFields.value===null?['/topic/iot/alerts']:iotFields.value.map(field=>'/topic/iot/field/'+field+'/alerts')
  if(!topics.length) return
  const client=useStompClient(topics, frame=>{
    if(socket!==client) return
    const event=JSON.parse(frame.body)
    if(detailOpen.value&&event.alertId===detailId.value&&!actionBusy.value) show(event.alertId,true)
    clearTimeout(notificationTimer); notificationTimer=setTimeout(()=>load(true),250)
  })
  socket=client;client.activate()
}
watch(()=>filters.fieldId,id=>{
  const device=devices.value.find(item=>item.id===filters.deviceId)
  if(id&&device&&device.fieldId!==id) filters.deviceId=null
})
watch(()=>filters.source,()=>{
  listRequest++
  rows.value=[]
  stats.value=null
})
watch(filters,()=>{
  clearTimeout(filterTimer)
  filterTimer=setTimeout(()=>{if(page.value!==1) page.value=1;else load()},180)
})
watch(page,()=>load())
watch([iotRole,iotFields],()=>{connect();load();directory()})
onMounted(()=>{
  hashFilter();load();directory();connect()
  addEventListener('hashchange',hashFilter)
  browserTimer=setInterval(()=>{if(!document.hidden) load(true)},20000)
})
onBeforeUnmount(()=>{
  listRequest++;detailRequest++
  removeEventListener('hashchange',hashFilter)
  clearInterval(browserTimer);clearTimeout(notificationTimer);clearTimeout(filterTimer);socket?.deactivate()
})
</script>

<template>
  <main :class="drawersOnly ? 'alert-host' : 'monitor-page iot-page alert-page'">
    <template v-if="!drawersOnly">
    <header v-if="!embedded" class="bp-page-bar">
      <div><h1>阈值告警中心</h1><p>查看设备异常、处置记录与告警规则。</p></div>
      <div class="iot-actions"><el-button class="bp-page-action is-primary" @click="openRules">规则管理</el-button></div>
    </header>
    <section class="bp-decision-hero alert-situation" :data-tone="stats?.critical?'danger':stats?.open?'warn':'normal'">
      <h2>{{ listError?'告警态势暂不可用':!stats?'正在读取告警态势…':stats.critical?'有 '+stats.critical+' 条严重告警，建议优先处置':stats.open?'有 '+stats.open+' 条活动告警，请及时核查':'当前无活动告警，基地运行平稳' }}</h2>
      <div class="bp-hero-chips">
        <button v-for="[key,label] in [['','活动告警'],['critical','严重告警']]" :key="label" class="bp-hero-chip"
          :aria-pressed="filters.status==='open'&&filters.severity===key" @click="filters.status='open'; filters.severity=key">
          {{ label }} <strong>{{ stats?.[key||'open'] ?? '—' }}</strong>
        </button>
      </div>
    </section>
    <section class="monitor-panel alert-board" aria-label="告警记录">
      <div class="alert-heading">
        <h2>告警记录</h2>
      </div>
      <div class="alert-fast-filters bp-filterbar">
        <label>状态<el-select class="botanical-select" :persistent="false" v-model="filters.status" aria-label="状态" placeholder="全部状态"><el-option value="" label="全部状态" /><el-option value="open" label="活动告警" /><el-option v-for="(name,key) in statuses" :key="key" :value="key" :label="name" /></el-select></label>
        <label>严重级别<el-select class="botanical-select" :persistent="false" v-model="filters.severity" aria-label="严重级别" placeholder="全部级别"><el-option value="" label="全部级别" /><el-option v-for="(name,key) in severities" :key="key" :value="key" :label="name" /></el-select></label>
        <ElCheckbox v-model="includeSimulated">包含模拟演示数据</ElCheckbox>
        <el-button @click="resetFilters">重置筛选</el-button>
        <el-button :aria-expanded="moreFilters" @click="moreFilters=!moreFilters">{{ moreFilters?'收起筛选':'更多筛选' }}</el-button>
      </div>
      <div v-if="moreFilters" class="alert-form-grid alert-filters bp-filterbar">
        <label>设备<el-select class="botanical-select" :persistent="false" v-model="filters.deviceId" aria-label="筛选设备" placeholder="全部设备"><el-option :value="null" label="全部设备" /><el-option v-for="device in availableDevices" :key="device.id" :value="device.id" :label="device.deviceName" /></el-select></label>
        <label>告警类型<el-select class="botanical-select" :persistent="false" v-model="filters.kind" aria-label="告警类型" placeholder="全部类型"><el-option value="" label="全部类型" /><el-option v-for="(name,key) in kinds" :key="key" :value="key" :label="name" /></el-select></label>
        <label>设备类型<el-select class="botanical-select" :persistent="false" v-model="filters.deviceType" aria-label="筛选设备类型" placeholder="全部类型">
          <el-option value="" label="全部设备类型" /><el-option v-for="type in types" :key="type.code" :value="type.code" :label="type.name" />
        </el-select></label>
        <label>开始时间（北京时间）<el-date-picker v-model="filters.start" type="datetime" value-format="YYYY-MM-DDTHH:mm" placeholder="选择开始时间" aria-label="开始时间（北京时间）" /></label>
        <label>结束时间（北京时间）<el-date-picker v-model="filters.end" type="datetime" value-format="YYYY-MM-DDTHH:mm" placeholder="选择结束时间" aria-label="结束时间（北京时间）" /></label>
      </div>
      <div v-if="directoryError||listError" class="monitor-error" role="alert">{{ directoryError||listError }}
        <el-button @click="directoryError?directory():load()">重试</el-button>
      </div>
      <ElSkeleton v-if="loading&&!rows.length" :rows="5" />
      <div v-else-if="!rows.length&&!listError" class="workbench-empty">
        <Bell aria-hidden="true" /><strong>暂无匹配的告警</strong><p>可放宽筛选条件，或查看其他设备的历史告警。</p>
      </div>
      <div v-else-if="rows.length" class="workbench-scroll alert-records">
        <div class="alert-row alert-list-head" aria-hidden="true">
          <span>状态</span><span>告警</span><span>设备与地块</span><span>指标</span><span>触发与处置</span><span>操作</span>
        </div>
        <TransitionGroup name="alert-motion" tag="ul" class="alert-list">
        <li v-for="row in rows" :key="row.id" class="alert-row">
          <div class="alert-tags">
            <ElTag :type="row.severity==='critical'?'danger':row.severity==='warning'?'warning':'info'">{{ severities[row.severity] }}</ElTag>
            <ElTag :type="row.status==='active'?'warning':'info'">{{ statuses[row.status] }}</ElTag>
          </div>
          <div><strong>{{ row.title }}</strong><p>{{ kinds[row.kind] }} · {{ sourceLabels[row.source] }}</p></div>
          <div><strong>{{ row.deviceName }}</strong><p>{{ row.fieldLabel ?? '未绑定地块' }}</p></div>
          <div>
            <p v-if="row.metric">{{ metricNames[row.metric]?.displayName ?? row.metric }}</p>
            <p v-if="row.observed!==null">{{ number.format(row.observed) }} {{ metricNames[row.metric]?.canonicalUnit }}</p>
            <p v-if="row.threshold!==null">阈值 {{ number.format(row.threshold) }}</p>
          </div>
          <div><time :datetime="row.triggeredAt">{{ formatTime(row.triggeredAt) }}</time><p>{{ duration(row) }} · {{ row.handler ?? '待处理' }}</p></div>
          <div class="alert-record-actions">
            <div class="alert-inline">
              <el-button size="small" @click="show(row.id)" :aria-label="'查看 '+row.title">详情</el-button>
              <el-button v-if="quickAction(row)" link type="primary" :disabled="actionBusy" @click="handleRow(row)">{{ operationLabels[quickAction(row)] }}</el-button>
            </div>
            <a v-if="irrigationLink(row)" :href="irrigationLink(row)">去水肥控制补灌</a>
            <a v-if="remedyLink(row)" :href="remedyLink(row)">去生成补救处方</a>
          </div>
        </li>
        </TransitionGroup>
      </div>
      <el-pagination v-if="total>20" v-model:current-page="page" :page-size="20" :pager-count="5" :total="total" layout="prev, pager, next" />
    </section>
    </template>
    <ElDrawer v-model="detailOpen" title="告警详情" size="min(100vw, 700px)" class="alert-drawer" @close="closeDetail">
      <ElSkeleton v-if="detailLoading" :rows="6" />
      <div v-if="detailError" class="monitor-error" role="alert">{{ detailError }} <el-button @click="show(detailId)">重试</el-button></div>
      <div v-if="detail" class="alert-detail">
        <header><h2>{{ detail.alert.title }}</h2>
          <p><a :href="`#/patrol/devices/${detail.alert.deviceId}?tab=alerts`">{{ detail.alert.deviceName }}</a>
            · {{ detail.alert.deviceSn }} · {{ sourceLabels[detail.alert.source] }}</p>
        </header>
        <dl class="alert-summary">
          <div><dt>地块</dt><dd>
            <a v-if="detail.alert.fieldId" :href="`#/fields?fieldId=${detail.alert.fieldId}&devices=1`">{{ detail.alert.fieldLabel }}</a>
            <span v-else>未绑定地块</span>
          </dd></div>
          <div><dt>状态</dt><dd>{{ statuses[detail.alert.status] }}</dd></div>
          <div><dt>触发时间</dt><dd>{{ formatTime(detail.alert.triggeredAt) }}</dd></div>
          <div><dt>触发时设备</dt><dd>{{ detail.alert.details.deviceOnline?'在线':'离线' }}</dd></div>
          <div v-if="detail.alert.details.faultCode"><dt>故障代码</dt><dd>{{ detail.alert.details.faultCode }}</dd></div>
          <div v-if="detail.alert.details.rule"><dt>判定规则</dt><dd>{{ kinds[detail.alert.kind] }} · 持续 {{ detail.alert.details.rule.durationSeconds }} 秒</dd></div>
        </dl>
        <p v-if="detail.alert.details.faultMessage">{{ detail.alert.details.faultMessage }}</p>
        <section class="alert-response" aria-label="农艺诊断与记录">
          <div class="alert-actions">
            <el-button type="primary" @click="emit('copilot',{fieldId:detail.alert.fieldId,prompt:diagnosisPrompt()})">AI 智能研判并起草处置</el-button>
            <a v-if="irrigationLink(detail.alert)" :href="irrigationLink(detail.alert)">去水肥控制补灌</a>
            <a v-if="remedyLink(detail.alert)" :href="remedyLink(detail.alert)">去生成补救处方</a>
            <template v-if="agronomyAlert&&detail.alert.fieldId">
              <el-button v-if="canEditIot" @click="openFarmEvent">记入地块农事</el-button>
              <a v-if="canEditIot" :href="'#/patrol/missions?fieldId='+detail.alert.fieldId+'&draft=1'">发起无人机巡田</a>
              <a v-if="pestRelated" :href="'#/pest?fieldId='+detail.alert.fieldId">前往病虫害防控</a>
            </template>
            <el-button v-if="canMaintain&&!maintenanceAlerts.has(detail.alert.id)" :loading="maintenanceBusy"
              @click="startMaintenance">创建维护工单</el-button>
            <a v-if="maintenanceAlerts.has(detail.alert.id)" :href="'#/patrol/devices?deviceId='+detail.alert.deviceId+'&tab=maintenance'">查看维护工单</a>
          </div>
        </section>
        <section v-if="detail.chart">
          <h3>触发曲线</h3>
          <TelemetryChart v-if="chartSeries.length" :unit="detail.chart.unit" :series="chartSeries"
            :bounds="[Date.parse(detail.chart.from),Date.parse(detail.chart.through)]" />
          <p v-else>触发时段暂无可绘制的数据</p>
        </section>
        <section>
          <h3>处置历史</h3>
          <ol class="alert-history">
            <li v-for="(item,index) in detail.operations" :key="index">
              <strong>{{ operationLabels[item.action] }} · {{ item.actor }}</strong>
              <time :datetime="item.time">{{ formatTime(item.time) }}</time><p v-if="item.note">{{ item.note }}</p>
            </li>
          </ol>
        </section>
        <section v-if="activeActions.length" aria-label="处置告警">
          <label class="alert-note">处置备注<el-input type="textarea" v-model="note" :rows="3" maxlength="1000" placeholder="记录现场情况或处理结果" /></label>
          <div class="alert-actions"><el-button v-for="action in activeActions" :key="action" :type="action==='acknowledge'?'primary':'default'"
            :disabled="actionBusy||(action==='note'&&!note.trim())" @click="act(action)">{{ operationLabels[action] }}</el-button></div>
        </section>
      </div>
    </ElDrawer>
    <FarmEventForm v-model="eventOpen" :defaults="eventDefaults" :saving="savingEvent" :error="eventError"
      @submit="saveFarmEvent">
      <ElCheckbox v-if="canResolve" v-model="resolveAfterSave">保存后将此告警标记为已解决</ElCheckbox>
    </FarmEventForm>
    <ElDrawer v-model="rulesOpen" title="告警规则" size="min(100vw, 720px)" class="alert-drawer">
      <div v-if="rulesError" class="monitor-error" role="alert">{{ rulesError }} <el-button @click="loadRules">重试</el-button></div>
      <AlertRuleForm v-if="editing" :rule="draft" :devices="devices" :types="types" :metrics="metrics" :kinds="kinds"
        :severities="severities" @cancel="editing=false" @saved="editing=false; loadRules()" />
      <template v-else>
        <div class="alert-heading"><h2>规则列表</h2><el-button v-if="isIotAdmin" type="primary" @click="editRule()">新增规则</el-button></div>
        <ElSkeleton v-if="rulesLoading&&!ruleRows.length" :rows="4" />
        <ElEmpty v-else-if="!ruleRows.length&&!rulesError" description="暂无告警规则" />
        <TransitionGroup v-else name="alert-motion" tag="ul" class="alert-list">
          <li v-for="rule in ruleRows" :key="rule.id" class="alert-rule-row">
            <div><strong>{{ rule.name }}</strong><p>{{ ruleSummary(rule) }}</p>
              <small>{{ severities[rule.severity] }} · {{ rule.enabled?'已启用':'已停用' }}</small></div>
            <div class="alert-actions" v-if="isIotAdmin">
              <el-button @click="editRule(rule)">编辑</el-button>
              <el-button :disabled="rulesLoading" @click="toggle(rule)">{{ rule.enabled?'停用':'启用' }}</el-button>
            </div>
          </li>
        </TransitionGroup>
      </template>
    </ElDrawer>
  </main>
</template>

<style scoped>
.alert-response { display: grid; gap: 12px; }
.alert-response .alert-actions { flex-wrap: wrap; }
</style>
