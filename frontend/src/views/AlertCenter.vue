<script setup>
import { Bell } from '@element-plus/icons-vue'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElCheckbox, ElDrawer, ElEmpty, ElMessage, ElMessageBox, ElSkeleton, ElTag } from 'element-plus'
import { useStompClient } from '../composables/useStompClient'
import { getDevices } from '../api/devices'
import { createEvent } from '../api/fields'
import { askQuestion } from '../api/knowledge'
import AnswerContent from '../components/AnswerContent.vue'
import FarmEventForm from '../components/FarmEventForm.vue'
import { actOnAlert, alertStats, canEditIot, getAlert, getAlertRules, getAlerts, getDeviceTypes,
  getMetricDefinitions, iotFields, iotRole, isIotAdmin, toggleAlertRule } from '../api/iot'
import { requestMessage } from '../api/patrol'
import PatrolFieldSelect from '../components/PatrolFieldSelect.vue'
import TelemetryChart from '../components/TelemetryChart.vue'
import AlertRuleForm from '../components/AlertRuleForm.vue'

const props=defineProps({fieldId:Number, embedded:Boolean})
const kinds={metric_threshold:'指标阈值',offline:'设备离线',low_battery:'设备低电量',low_signal:'设备低信号',
  data_timeout:'上报超时',fault:'设备故障',sensor_stuck:'传感器卡死',data_anomaly:'遥测异常'}
const severities={info:'提示',warning:'警告',critical:'严重'}
const statuses={active:'待确认',acknowledged:'已确认',resolved:'已解决',closed:'已关闭'}
const operationLabels={triggered:'触发',recovered:'自动恢复',acknowledge:'确认',resolve:'解决',close:'关闭',note:'添加备注'}
const sourceLabels={simulated:'模拟数据',real:'真实设备'}
const date=new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',dateStyle:'short',timeStyle:'medium'})
const formatTime=value=>date.format(new Date(value))
const number=new Intl.NumberFormat('zh-CN',{maximumFractionDigits:6})
const filters=reactive({fieldId:props.fieldId,deviceId:null,deviceType:'',kind:'',status:'',severity:'',source:'',start:'',end:''})
const page=ref(1), total=ref(0), rows=ref([]), stats=ref(null), metrics=ref([]), devices=ref([]), types=ref([])
const listError=ref(''), directoryError=ref(''), loading=ref(false)
const detailOpen=ref(false), detailId=ref(null), detail=ref(null), detailLoading=ref(false), detailError=ref('')
const note=ref(''), actionBusy=ref(false)
const diagnosis=ref(null), diagnosisLoading=ref(false), diagnosisError=ref('')
let diagnosisRequest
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

function hashFilter() {
  if(!location.hash.startsWith('#/patrol/analytics')) return
  const params=new URLSearchParams(location.hash.split('?')[1])
  const asId=key=>/^\d{1,15}$/.test(params.get(key))?Number(params.get(key)):undefined
  filters.deviceId=asId('deviceId')
  filters.fieldId=asId('fieldId')??props.fieldId
  for(const key of ['source','status','deviceType']) filters[key]=params.get(key)??''
  if(asId('alertId')) show(asId('alertId'))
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
    resetDiagnosis()
    detailId.value=id;detail.value=null;note.value=''
    detailOpen.value=true;detailLoading.value=true;detailError.value=''
  }
  try {
    const result=await getAlert(id)
    if(request===detailRequest) {detail.value=result;detailError.value=''}
  } catch(error) {
    if(request===detailRequest) detailError.value=requestMessage(error,'无法读取告警详情')
  } finally { if(request===detailRequest) detailLoading.value=false }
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
defineExpose({openRules})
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
function resetDiagnosis() {
  diagnosisRequest?.abort()
  diagnosisRequest=undefined
  diagnosis.value=null
  diagnosisLoading.value=false
  diagnosisError.value=''
}
async function diagnose() {
  if (diagnosisLoading.value || !detail.value) return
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
  const question='请结合地块当前生育期诊断以下花生田告警，给出现场核实、处置建议和复查要点，并引用相关农技资料。请区分模拟与实测。\n'+context.join('；')
  const current=new AbortController()
  diagnosisRequest=current
  diagnosisLoading.value=true
  diagnosisError.value=''
  try {
    const result=await askQuestion({question,fieldId:row.fieldId??null},current.signal)
    if(diagnosisRequest===current) diagnosis.value=result
  } catch(error) {
    if(diagnosisRequest===current) diagnosisError.value=requestMessage(error,'诊断暂未完成，请重试')
  } finally {
    if(diagnosisRequest===current) { diagnosisRequest=undefined;diagnosisLoading.value=false }
  }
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
  if(id&&!devices.value.some(item=>item.id===filters.deviceId&&item.fieldId===id)) filters.deviceId=null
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
  listRequest++;detailRequest++;resetDiagnosis()
  removeEventListener('hashchange',hashFilter)
  clearInterval(browserTimer);clearTimeout(notificationTimer);clearTimeout(filterTimer);socket?.deactivate()
})
</script>

<template>
  <main class="monitor-page iot-page alert-page">
    <header v-if="!embedded" class="workbench-hero">
      <div><h1>阈值告警中心</h1><p>查看设备异常、处置记录与告警规则。</p></div>
      <div class="iot-actions"><el-button @click="openRules">规则管理</el-button></div>
    </header>
    <dl class="alert-stats">
      <div class="monitor-panel"><dt>活动告警</dt><dd>{{ stats?.open ?? '—' }}</dd></div>
      <div class="monitor-panel"><dt>严重告警</dt><dd class="alert-critical">{{ stats?.critical ?? '—' }}</dd></div>
    </dl>
    <section class="monitor-panel alert-board" aria-label="告警记录">
      <div class="alert-heading">
        <h2>告警记录</h2>
      </div>
      <div class="alert-form-grid alert-filters" aria-label="筛选告警">
        <label>地块<PatrolFieldSelect v-model="filters.fieldId" label="筛选地块" popper-class="alert-options" /></label>
        <label>设备<el-select class="botanical-select" :persistent="false" v-model="filters.deviceId" aria-label="筛选设备" placeholder="全部设备"><el-option :value="null" label="全部设备" /><el-option v-for="device in availableDevices" :key="device.id" :value="device.id" :label="device.deviceName" /></el-select></label>
        <label>告警类型<el-select class="botanical-select" :persistent="false" v-model="filters.kind" aria-label="告警类型" placeholder="全部类型"><el-option value="" label="全部类型" /><el-option v-for="(name,key) in kinds" :key="key" :value="key" :label="name" /></el-select></label>
        <label>严重级别<el-select class="botanical-select" :persistent="false" v-model="filters.severity" aria-label="严重级别" placeholder="全部级别"><el-option value="" label="全部级别" /><el-option v-for="(name,key) in severities" :key="key" :value="key" :label="name" /></el-select></label>
        <label>状态<el-select class="botanical-select" :persistent="false" v-model="filters.status" aria-label="状态" placeholder="全部状态"><el-option value="" label="全部状态" /><el-option value="open" label="活动告警" /><el-option v-for="(name,key) in statuses" :key="key" :value="key" :label="name" /></el-select></label>
        <label>数据来源<el-select class="botanical-select" :persistent="false" v-model="filters.source" aria-label="数据来源" placeholder="全部来源"><el-option value="" label="全部来源" /><el-option v-for="(name,key) in sourceLabels" :key="key" :value="key" :label="name" /></el-select></label>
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
          <el-button :aria-label="'查看 '+row.title" @click="show(row.id)">详情</el-button>
        </li>
        </TransitionGroup>
      </div>
      <el-pagination v-if="total>20" v-model:current-page="page" :page-size="20" :pager-count="5" :total="total" layout="prev, pager, next" />
    </section>
    <ElDrawer v-model="detailOpen" title="告警详情" size="min(100vw, 700px)" class="alert-drawer" @close="resetDiagnosis" @closed="detailRequest++">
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
            <el-button type="primary" plain :loading="diagnosisLoading" @click="diagnose">
              {{ diagnosis ? '重新诊断' : 'AI 诊断与处置建议' }}
            </el-button>
            <el-button v-if="detail.alert.fieldId" :disabled="!canEditIot" @click="openFarmEvent">记入地块农事</el-button>
          </div>
          <p v-if="diagnosisError" class="monitor-error" role="alert">{{ diagnosisError }}</p>
          <div v-if="diagnosis" class="monitor-panel alert-diagnosis" aria-live="polite">
            <h3>农艺处置建议</h3>
            <AnswerContent :answer="diagnosis.answer" :sources="diagnosis.sources" />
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
            <div><strong>{{ rule.name }}</strong><p>{{ kinds[rule.kind] }} · {{ severities[rule.severity] }} · {{ rule.enabled?'已启用':'已停用' }}</p></div>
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
.alert-diagnosis { padding: 14px; background: #f4f7f5; }
.alert-diagnosis h3 { margin: 0 0 8px; }
</style>
