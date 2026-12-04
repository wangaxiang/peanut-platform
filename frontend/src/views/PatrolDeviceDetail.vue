<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElEmpty, ElMessage, ElMessageBox, ElSkeleton, ElTabPane, ElTabs, ElTag } from 'element-plus'
import PatrolDeviceMaintenance from '../components/PatrolDeviceMaintenance.vue'
import DeviceWizard from '../components/DeviceWizard.vue'
import DeviceHistory from '../components/DeviceHistory.vue'
import DeviceLocationMap from '../components/DeviceLocationMap.vue'
import DeviceLifecycleActions from '../components/DeviceLifecycleActions.vue'
import DeviceHealthTag from '../components/common/DeviceHealthTag.vue'
import DeviceNameplate from '../components/DeviceNameplate.vue'
import SimulatorDrawer from '../components/SimulatorDrawer.vue'
import DeviceConnectionDrawer from '../components/DeviceConnectionDrawer.vue'
import { completeInspection,deviceStatuses } from '../api/devices'
import { canEditIot, getAlerts, getDeviceDetail, getDeviceEvents, getDeviceRaw, iotRole, isIotAdmin, rotateDeviceCredential } from '../api/iot'
import { formatTime, requestMessage } from '../api/patrol'

const props = defineProps({ deviceId: { type: String, required: true } })
const emit=defineEmits(['changed','removed'])
const plate=ref(false), sandbox=ref(null), guide=ref(null)
const detail=ref(null)
const row=computed(()=>detail.value?.device)
const error = ref('')
const browserTab=new URLSearchParams(location.hash.split('?')[1]).get('tab')
const tabs={overview:'概览',live:'实时指标',history:'历史曲线',alerts:'告警',maintenance:'维护工单',raw:'原始遥测',events:'事件与审计',connection:'连接配置'}
const tab=ref(Object.hasOwn(tabs,browserTab)?browserTab:'overview')
const records=ref([]), total=ref(0), page=ref(1), panelError=ref(''), busy=ref(false), panelLoading=ref(false)
const editing=ref(false), credential=ref(null), inspectionBusy=ref(false)
const coordinates=computed(()=>row.value?.longitude!=null&&row.value?.latitude!=null
  ? `${row.value.longitude}, ${row.value.latitude}` : null)
async function copyCoordinates() {
  try {
    await navigator.clipboard.writeText(coordinates.value)
    ElMessage.success('坐标已复制')
  } catch { ElMessage.error('复制失败，请手动选择坐标') }
}
async function inspectNow() {
  if(inspectionBusy.value) return
  const confirmed=await ElMessageBox.confirm('确认已完成外观检查、清洁及连接状态复核？','完成例行定检',{
    type:'warning',confirmButtonText:'记录已完成',cancelButtonText:'取消',
  }).then(()=>true,()=>false)
  if(!confirmed) return
  inspectionBusy.value=true
  try {
    await completeInspection(row.value.id)
    changed()
    ElMessage.success('例行定检已记录')
  } catch(error) { ElMessage.error(requestMessage(error,'无法完成例行定检')) }
  finally { inspectionBusy.value=false }
}
const qualities={good:'正常',suspect:'可疑',bad:'异常'}
const alertStates={active:'待确认',acknowledged:'已确认',resolved:'已解决',closed:'已关闭'}
const writable=computed(()=>canEditIot.value&&row.value?.status!=='retired'&&(row.value?.accessMode!=='simulated'||isIotAdmin.value))
const positions=computed(()=>row.value?.longitude!=null&&row.value?.latitude!=null?[{
  id:row.value.id,name:row.value.deviceName,type:row.value.deviceType,longitude:row.value.longitude,latitude:row.value.latitude,
  online:row.value.online,locationSource:'device',
}]:[])
let request = 0
let timer,panelRequest=0

async function refresh() {
  const current = ++request
  try {
    const result = await getDeviceDetail(props.deviceId)
    if (current !== request) return
    detail.value = result
    error.value = ''
  } catch (cause) {
    if (current === request) error.value = requestMessage(cause, '设备详情加载失败')
  }
}

async function loadPanel() {
  const loaders={raw:getDeviceRaw,events:getDeviceEvents,alerts:(id,p)=>getAlerts({deviceId:id,page:p,size:25})}
  const load=loaders[tab.value]
  const current=++panelRequest
  records.value=[];total.value=0;panelError.value=''
  if(!load) return
  panelLoading.value=true
  try {
    const result=await load(props.deviceId,page.value-1)
    if(current===panelRequest) {records.value=result.content;total.value=result.totalElements}
  } catch(cause) {if(current===panelRequest) panelError.value=requestMessage(cause,'读取明细失败')}
  finally {if(current===panelRequest) panelLoading.value=false}
}

function changed() {
  refresh()
  emit('changed')
}
function removed() {
  emit('removed')
  if (location.hash.startsWith('#/patrol/devices/')) location.hash='#/patrol/devices'
}

async function rotate() {
  try{await ElMessageBox.confirm('新凭证会使旧凭证失效，请准备同步更新设备配置','轮换设备凭证',{type:'warning'})}catch{return}
  busy.value=true
  try{credential.value=await rotateDeviceCredential(row.value.id);await refresh()}
  catch(cause){ElMessage.error(requestMessage(cause,'轮换凭证失败'))}
  finally{busy.value=false}
}

onMounted(() => {
  refresh()
  loadPanel()
  timer = setInterval(() => { if (!document.hidden) refresh() }, 5000)
})
onBeforeUnmount(() => { clearInterval(timer); request++;panelRequest++ })
watch(iotRole,()=>{credential.value=null;refresh();loadPanel()})
watch(tab,()=>{credential.value=null;if(page.value!==1) page.value=1;else loadPanel()})
watch(page,loadPanel)
</script>

<template>
  <main class="monitor-page ops-page">
    <header class="monitor-header device-detail-header">
      <div class="device-header-top">
        <div>
          <div class="device-title-row">
            <h1>{{ row?.deviceName || '设备详情' }}</h1>
            <DeviceHealthTag v-if="row" :device="row" />
            <span v-if="row?.accessMode==='simulated'" class="iot-sim-badge">模拟数据</span>
          </div>
          <p v-if="row">{{ row.deviceTypeName }} · {{ row.deviceSn }}</p>
        </div>
      </div>
      <div v-if="row" class="iot-actions device-header-bar">
        <el-button v-if="writable&&row.status==='active'&&row.accessMode==='simulated'" type="primary" @click="sandbox=row">模拟沙盒</el-button>
        <el-button v-if="isIotAdmin&&row.status==='active'&&row.protocol==='mqtt'" type="primary" @click="guide=row">实机 MQTT 向导</el-button>
        <el-button @click="plate=true">生成田间设备铭牌</el-button>
        <DeviceLifecycleActions :device="row" drawer compact @edit="editing=true" @changed="changed" @removed="removed" />
      </div>
    </header>
    <p v-if="error" class="monitor-error" role="alert">{{ error }} <el-button @click="refresh">重试</el-button></p>
    <DeviceNameplate v-if="row" v-model="plate" :device="row" />
    <SimulatorDrawer :device="sandbox" @close="sandbox=null" @changed="changed" @removed="removed" />
    <DeviceConnectionDrawer :device="guide" @close="guide=null" />
    <ElSkeleton v-if="!row&&!error" :rows="5" />
    <ElTabs v-if="row" v-model="tab" class="ops-tabs">
      <ElTabPane v-for="(label,key) in tabs" :key="key" :name="key" :label="label"></ElTabPane>
    </ElTabs>
    <template v-if="row&&tab==='overview'">
      <div class="device-overview-cards">
      <section class="monitor-panel device-detail">
        <h2>运行状态与连接实况</h2>
        <dl class="device-facts">
          <div><dt>在线状态</dt><dd><span class="flight-tag" :class="{ done: row.online }">{{ row.online ? (row.accessMode==='simulated'?'模拟上报中':'在线') : '离线' }}</span></dd></div>
          <div><dt>业务状态</dt><dd>{{ deviceStatuses[row.status] }}</dd></div>
          <div><dt>最后上报</dt><dd>{{ formatTime(row.lastSeenAt) }}</dd></div>
          <div><dt>电量</dt><dd>{{ row.batteryPct == null ? '—' : row.batteryPct + '%' }}</dd></div>
          <div><dt>信号</dt><dd>{{ row.signalStrengthPct == null ? '—' : row.signalStrengthPct + '%' }}</dd></div>
          <div><dt>最近遥测</dt><dd>{{ formatTime(row.lastTelemetryAt) }}</dd></div>
          <div><dt>采样间隔</dt><dd>{{ row.sampleIntervalSeconds===null?'未配置':row.sampleIntervalSeconds+' 秒' }}</dd></div>
          <div><dt>接入协议</dt><dd>{{ row.protocol }}</dd></div>
          <div><dt>故障</dt><dd :class="{ 'device-fault': row.faultCode || row.faultMessage }">{{ [row.faultCode, row.faultMessage].filter(Boolean).join(' · ') || '暂无故障' }}</dd></div>
        </dl>
        <div class="device-detail-extras">
          <el-button v-if="row.metricCodes.length" link @click="tab='history'">查看历史曲线</el-button>
          <el-button v-if="row.accessMode==='simulated'" link @click="sandbox=row">打开模拟沙盒</el-button>
        </div>
      </section>
      <section class="monitor-panel device-detail">
        <h2>空间坐标与硬件档案</h2>
        <dl class="device-facts">
          <div><dt>所属地块</dt><dd>
            <a v-if="row.fieldId" :href="`#/fields?fieldId=${row.fieldId}&devices=1`">{{ row.fieldName }}</a>
            <span v-else>共享设备</span>
          </dd></div>
          <div v-if="row.deviceType === 'drone'"><dt>关联机库</dt><dd>
            <a v-if="row.parentDeviceId" :href="`#/patrol/devices/${row.parentDeviceId}`">{{ row.parentDeviceName }}</a>
            <span v-else>—</span><span v-if="row.parentDeviceId"> · {{ row.parentOnline ? '在线' : '离线' }}</span>
          </dd></div>
          <div><dt>品牌／型号</dt><dd>{{ [row.brand, row.model].filter(Boolean).join(' / ') || '—' }}</dd></div>
          <div><dt>经纬度</dt><dd>{{ coordinates ?? '未登记' }} <el-button v-if="coordinates" link type="primary" @click="copyCoordinates">复制坐标</el-button></dd></div>
          <div v-if="row.deviceType === 'drone'"><dt>高度</dt><dd>{{ row.altitudeM == null ? '—' : row.altitudeM + ' m' }}</dd></div>
          <div v-if="row.deviceType==='drone'"><dt>当前阶段</dt><dd>{{ row.currentPhase || '—' }}</dd></div>
          <div><dt>固件</dt><dd>{{ row.firmwareVersion || '—' }}</dd></div>
          <div><dt>安装位置</dt><dd>{{ row.installLocation ?? '—' }}</dd></div>

          <div><dt>分组</dt><dd>{{ detail.groups.length?detail.groups.map(group=>group.name).join('、'):'未分组' }}</dd></div>

          <div><dt>安装时间</dt><dd>{{ formatTime(row.installedAt) }}</dd></div>
          <div><dt>设备标签</dt><dd>{{ row.tags.length ? row.tags.join('、') : '未标记' }}</dd></div>
          <div v-if="row.remark"><dt>备注</dt><dd>{{ row.remark }}</dd></div>
        </dl>
        <div class="device-detail-extras">
          <details><summary>设备能力</summary><ul><li v-for="metric in detail.capabilities" :key="metric.code">{{ metric.displayName }} · {{ metric.canonicalUnit }}</li></ul></details>
        </div>
      </section>
      <section class="monitor-panel device-detail device-maintenance-card">
        <div class="device-card-head">
          <h2>周期维保健康度</h2>
          <div class="device-detail-extras">
            <el-button v-if="writable" type="primary" :loading="inspectionBusy" @click="inspectNow">一键完成例行定检</el-button>
            <el-button plain @click="tab='maintenance'">查看维护工单</el-button>
          </div>
        </div>
        <dl class="device-facts device-maintenance-facts">
          <div><dt>定检周期</dt><dd>{{ row.maintenanceIntervalDays>0 ? row.maintenanceIntervalDays+' 天' : '周期提醒已关闭' }}</dd></div>
          <div><dt>上次维护</dt><dd>{{ row.lastMaintenanceAt ? formatTime(row.lastMaintenanceAt) : '尚无维护记录' }}</dd></div>
          <div><dt>下次维护</dt><dd>{{ row.nextMaintenanceAt ? formatTime(row.nextMaintenanceAt) : '尚未安排' }}
            <DeviceHealthTag :device="row" maintenance-only show-scheduled /></dd></div>
          <div><dt>未结工单</dt><dd>{{ detail.maintenance.active }} <span v-if="detail.maintenance.overdue">（逾期 {{ detail.maintenance.overdue }}）</span></dd></div>
        </dl>
      </section>
      </div>
      <section v-if="detail.field||positions.length" class="monitor-panel ops-section">
        <h2>地块和位置</h2>
        <DeviceLocationMap :fields="detail.field?[detail.field]:[]" :devices="positions" />
        <p v-if="!positions.length" class="ops-muted">设备暂无坐标，地图显示所属地块。</p>
      </section>
    </template>
    <section v-if="row&&tab==='live'" class="monitor-panel ops-section">
      <h2>实时指标</h2>
      <ElEmpty v-if="!detail.capabilities.length" description="暂无监测指标" />
      <dl v-else class="device-facts" aria-label="最近指标">
        <div v-for="metric in detail.capabilities" :key="metric.code">
          <dt>{{ metric.displayName }}</dt>
          <dd v-if="row.latestMetrics[metric.code]">
            {{ row.latestMetrics[metric.code].value }} {{ row.latestMetrics[metric.code].unit }}
            <p class="ops-muted">{{ qualities[row.latestMetrics[metric.code].quality] }} · {{ formatTime(row.latestMetrics[metric.code].timestamp) }}</p>
          </dd>
          <dd v-else>暂无数据</dd>
        </div>
      </dl>
    </section>
    <DeviceHistory v-if="row&&tab==='history'" :device-id="row.id" :device-name="row.deviceName" :metrics="detail.capabilities" />
    <PatrolDeviceMaintenance v-if="row&&tab==='maintenance'" :key="iotRole" :device-id="row.id" :readonly="!writable" @saved="changed" />
    <section v-if="row&&['alerts','raw','events'].includes(tab)" class="monitor-panel ops-section">
      <h2>{{ tabs[tab] }}</h2>
      <p v-if="tab==='raw'" class="ops-muted">V9 起保留报文标识、时间、来源和指标。此前的采样可从历史曲线查看。</p>
      <p v-if="panelError" class="monitor-error" role="alert">{{ panelError }} <el-button @click="loadPanel">重试</el-button></p>
      <ElSkeleton v-else-if="panelLoading" :rows="6" />
      <ElEmpty v-else-if="!records.length" :description="'暂无'+tabs[tab]" />
      <TransitionGroup v-else name="ops-motion" tag="ul" class="ops-list">
        <li v-for="record in records" :key="record.id??record.event?.id??record.messageId">
          <template v-if="tab==='alerts'">
            <a :href="'#/patrol/alerts?deviceId='+row.id+'&alertId='+record.id">{{ record.title }}</a>
            <span>{{ alertStates[record.status] }} · {{ formatTime(record.triggeredAt) }}</span>
            <ElTag v-if="record.source==='simulated'" type="warning">模拟数据</ElTag>
          </template>
          <template v-else-if="tab==='raw'">
            <details><summary>{{ record.messageId }} · {{ formatTime(record.timestamp) }}</summary>
              <p>{{ record.source==='simulated'?'模拟数据':'真实设备' }}<template v-if="record.sequence!=null"> · 序号 {{ record.sequence }}</template></p>
              <pre>{{ JSON.stringify(record.reading,null,2) }}</pre>
            </details>
          </template>
          <template v-else>
            <strong>{{ record.event.title }}</strong><span>{{ record.event.actor ?? '系统' }} · {{ formatTime(record.event.time) }}</span>
            <details v-if="Object.keys(record.context).length"><summary>事件内容</summary><pre>{{ JSON.stringify(record.context,null,2) }}</pre></details>
          </template>
        </li>
      </TransitionGroup>
      <el-pagination v-if="total>25" v-model:current-page="page" :page-size="25" :pager-count="5" :total="total" layout="prev,pager,next" />
    </section>
    <section v-if="row&&tab==='connection'" class="monitor-panel ops-section">
      <h2>连接配置</h2>
      <p>协议 {{ row.protocol }} · 序列号 {{ row.deviceSn }}</p>
      <template v-if="row.accessMode==='real'">
        <p>设备凭证{{ detail.credentialsConfigured?'已登记':'未登记' }}</p>
        <p>遥测主题 <code>iot/{{ row.deviceSn }}/telemetry</code></p>
        <p>状态主题 <code>iot/{{ row.deviceSn }}/status</code></p>
        <el-button v-if="isIotAdmin&&row.status!=='retired'" :disabled="busy" @click="rotate">轮换凭证</el-button>
        <div v-if="credential" class="ops-secret">
          <p>请现在保存凭证，并同步更新设备配置。</p><code>{{ credential.secret }}</code>
          <el-button @click="credential=null">隐藏凭证</el-button>
        </div>
      </template>
      <el-button v-else-if="row.accessMode==='simulated'" link type="primary" @click="sandbox=row">打开模拟沙盒</el-button>
      <details><summary>最近状态报告</summary><pre>{{ JSON.stringify(row.lastStatus,null,2) }}</pre></details>
    </section>
    <DeviceWizard v-if="row" v-model="editing" :device="row" @saved="refresh" />
  </main>
</template>

<style scoped>
.device-detail-header { flex-direction:column; align-items:stretch; gap:12px; margin-bottom:16px; }
.device-title-row { display:flex; flex-wrap:wrap; align-items:center; gap:8px; margin-bottom:4px; }
.device-title-row h1 { margin:0; font-size:clamp(1.3rem, 2.4vw, 1.65rem); }
.device-header-bar { display:flex; flex-wrap:wrap; align-items:center; gap:8px; padding-top:10px; border-top:1px solid #e5ece8; }
.device-overview-cards { display:grid; gap:14px; grid-template-columns:repeat(2,minmax(0,1fr)); align-items:stretch; }
.device-overview-cards h2 { font-size:1rem; margin:0 0 10px; }
.device-overview-cards .device-facts { grid-template-columns:repeat(2,minmax(0,1fr)); }
.device-overview-cards .device-facts :is(dt,dd) { overflow-wrap:anywhere; }
.device-maintenance-card { grid-column:1 / -1; }
.device-card-head { display:flex; flex-wrap:wrap; align-items:center; justify-content:space-between; gap:10px; margin-bottom:10px; }
.device-card-head h2 { margin:0; }
.device-maintenance-facts { grid-template-columns:repeat(4,minmax(0,1fr)) !important; }
.device-overview-cards .device-detail-extras { display:flex; flex-wrap:wrap; align-items:center; gap:8px; }
.device-overview-cards .device-detail-extras .el-button { margin:0; }
@media(max-width:760px) {
  .device-overview-cards { grid-template-columns:1fr; }
  .device-maintenance-facts { grid-template-columns:repeat(2,minmax(0,1fr)) !important; }
}
</style>
