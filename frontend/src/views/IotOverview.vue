<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Bell, Box, CircleCheck, CircleClose, Tools } from '@element-plus/icons-vue'
import { ElDrawer, ElEmpty, ElSkeleton } from 'element-plus'
import StatCard from '../components/common/StatCard.vue'
import DeviceStatusTag from '../components/common/DeviceStatusTag.vue'
import SimulationBadge from '../components/common/SimulationBadge.vue'
import DeviceLocationMap from '../components/DeviceLocationMap.vue'
import IotAccessPanel from '../components/IotAccessPanel.vue'
import PatrolFieldSelect from '../components/PatrolFieldSelect.vue'
import { canEditIot, getDeviceMap, getDeviceTypes, getIotOverview, iotRole } from '../api/iot'
import { deviceStatuses } from '../api/devices'
import { formatTime, requestMessage } from '../api/patrol'

const filters=reactive({fieldId:undefined,deviceType:'',source:'',hours:24})
const summary=ref(null), spatial=ref(null), types=ref([])
const summaryError=ref(''), mapError=ref(''), typeError=ref('')
const loading=ref(true), selected=ref(null), drawer=ref(false), mapPage=ref(1)
const freshness={fresh:'数据新鲜',stale:'数据已过期',never:'从未上报'}
const severity={info:'提示',warning:'警告',critical:'严重'}
let request=0,timer
const positions=computed(()=>spatial.value?.devices.slice((mapPage.value-1)*8,mapPage.value*8)??[])
const selectedRow=computed(()=>spatial.value?.devices.find(row=>row.id===selected.value))
const cards=computed(()=>summary.value?[
  {title:'设备总数',icon:Box,tone:'blue',value:summary.value.total,url:link('devices')},
  {title:'在线设备',icon:CircleCheck,tone:'green',value:summary.value.online,url:link('devices',{online:true})},
  {title:'离线设备',icon:CircleClose,tone:'amber',value:summary.value.offline,url:link('devices',{online:false})},
  {title:'活动告警',icon:Bell,tone:'rose',value:summary.value.activeAlerts,url:link('alerts',{status:'open'})},
  {title:'维护中',icon:Tools,tone:'violet',value:summary.value.maintenance,url:link('devices',{status:'maintenance'})},
]:[])
function parameters() {
  return Object.fromEntries(Object.entries(filters).filter(([,value])=>value!=null && value!==''))
}
function link(path,params={}) {
  const {hours,...selection}=parameters()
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
function choose(id) {
  selected.value=id
  drawer.value=true
  const index=spatial.value.devices.findIndex(row=>row.id===id)
  if(index>=0) mapPage.value=1+Math.floor(index/8)
}
watch(filters,()=>{mapPage.value=1;refresh()})
watch(iotRole,()=>{loadTypes();refresh()})
onMounted(()=>{loadTypes();refresh();timer=setInterval(()=>{if(!document.hidden&&!loading.value) refresh()},30000)})
onBeforeUnmount(()=>{request++;clearInterval(timer)})
</script>

<template>
  <main class="monitor-page iot-page ops-page">
    <header class="iot-heading ops-hero">
      <div><h1>农业物联网监测中心</h1><p>查看田间设备、环境数据和运维动态。</p></div>
      <div class="iot-actions"><a v-if="canEditIot" :href="link('devices',{add:'1'})">添加设备</a><IotAccessPanel /></div>
    </header>
    <section class="monitor-panel ops-filters" aria-label="总览筛选">
      <label>地块<PatrolFieldSelect v-model="filters.fieldId" label="总览地块" popper-class="ops-options" /></label>
      <label>设备类型<el-select class="botanical-select" :persistent="false" v-model="filters.deviceType" aria-label="总览设备类型" placeholder="全部类型"><el-option value="" label="全部类型" /><el-option v-for="item in types" :key="item.code" :value="item.code" :label="item.name" /></el-select></label>
      <label>来源<el-select class="botanical-select" :persistent="false" v-model="filters.source" aria-label="总览数据来源" placeholder="全部来源"><el-option value="" label="全部来源" /><el-option value="real" label="真实设备" /><el-option value="simulated" label="模拟数据" /></el-select></label>
      <label>动态范围<el-select class="botanical-select" :persistent="false" v-model="filters.hours" aria-label="动态时间范围"><el-option :value="6" label="6 小时" /><el-option :value="24" label="24 小时" /><el-option :value="168" label="7 天" /><el-option :value="720" label="30 天" /></el-select></label>
    </section>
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
        <ElEmpty v-else-if="spatial&&!spatial.devices.length&&!spatial.fields.length" description="暂无匹配的设备和地块" />
        <template v-else-if="spatial">
          <DeviceLocationMap :fields="spatial.fields" :devices="spatial.devices" :selected-id="selected" @select="choose" />
          <a class="field-map-link" :href="filters.fieldId ? `#/fields?fieldId=${filters.fieldId}&devices=1` : '#/fields?devices=1'">在农田地图查看设备图层</a>
          <p class="ops-muted">带虚线的图标使用地块参考位置。</p>
          <p v-if="spatial.truncated" class="ops-muted">地图显示前 500 台设备。可缩小筛选范围，或<a :href="link('devices')">打开完整台账</a>。</p>
          <ul class="ops-list" aria-label="地图设备列表">
            <li v-for="row in positions" :key="row.id">
              <button type="button" class="ops-row-button" :aria-pressed="selected===row.id" @click="choose(row.id)">
                <strong>{{ row.name }}</strong><span>{{ row.fieldName ?? '未绑定地块' }}</span><DeviceStatusTag :online="row.online" />
              </button>
            </li>
          </ul>
          <el-pagination v-if="spatial.devices.length>8" v-model:current-page="mapPage" :page-size="8" :pager-count="5" :total="spatial.devices.length" layout="prev,pager,next" />
        </template>
      </section>
      <section class="monitor-panel ops-section">
        <h2>关键环境指标</h2>
        <p v-if="summary&&!summary.metrics.length" class="ops-muted">当前筛选范围暂无环境指标上报。</p>
        <ul v-if="summary" class="ops-list ops-metrics">
          <li v-for="metric in summary.metrics" :key="metric.code">
            <a :href="'#/patrol/devices/'+metric.deviceId+'?tab=live'">{{ metric.label }}</a>
            <strong>{{ metric.reading.value }} {{ metric.reading.unit }}</strong>
            <span>{{ metric.deviceName }} · {{ freshness[metric.freshness] }}</span>
            <SimulationBadge v-if="metric.reading.source==='simulated'" />
          </li>
        </ul>
      </section>
    </div>
    <div v-if="summary" class="ops-triple">
      <section class="monitor-panel ops-section">
        <h2>最近告警</h2><p v-if="!summary.alerts.length" class="ops-muted">所选时段暂无告警。</p>
        <ul class="ops-list"><li v-for="row in summary.alerts" :key="row.id">
          <a :href="link('alerts',{alertId:row.id})">{{ row.title }}</a>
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
        <SimulationBadge v-if="selectedRow.source==='simulated'" />
        <p><a :href="'#/patrol/devices/'+selectedRow.id">打开设备详情</a></p>
      </template>
    </ElDrawer>
  </main>
</template>
