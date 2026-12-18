<script setup>
import { decodeBlobError } from '../api/blobError'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElCheckbox, ElDrawer, ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessage, ElMessageBox } from 'element-plus'
import PatrolFieldSelect from '../components/PatrolFieldSelect.vue'
import { useAuthStore } from '../stores/auth'
import { Box, Connection } from '@element-plus/icons-vue'
import DeviceConnectionDrawer from '../components/DeviceConnectionDrawer.vue'
import SimulatorDrawer from '../components/SimulatorDrawer.vue'
import PatrolDeviceDetail from './PatrolDeviceDetail.vue'
import DeviceLifecycleActions from '../components/DeviceLifecycleActions.vue'
import DeviceHealthTag from '../components/common/DeviceHealthTag.vue'
import DeviceWizard from '../components/DeviceWizard.vue'
import DeviceGroupDialog from '../components/DeviceGroupDialog.vue'
import DeviceCsvDialog from '../components/DeviceCsvDialog.vue'
import DeviceCatalogDialog from '../components/DeviceCatalogDialog.vue'
import { deviceStatuses, getDevices, getDeviceStats } from '../api/devices'
import { applyDeviceBatch, canEditIot, clearSimulatorKit, deploySimulatorKit, exportDevicesCsv, getDeviceTypes, getGroups, iotRole, iotSession, isIotAdmin } from '../api/iot'
import { requestMessage } from '../api/patrol'
import { tableTime } from '../composables/tableTime'
import { replaceHashParams } from '../composables/hashRoute'

const props=defineProps({fieldId:Number,route:String})
const auth=useAuthStore()
const emit=defineEmits(['request-iot-access'])
const guide=ref(null), simulator=ref(null), detail=ref(null)
const kitOpen=ref(false), kitField=ref(), kitError=ref(''), batchOpen=ref(false)
const modes=[['','全部在用'],['real','真实设备'],['simulated','模拟演示'],['maintenance','维护中'],['retired','已退役']]
const archived=ref(false), clearingKit=ref(false)
const selectedAreSimulated=computed(()=>chosen.value.length>0&&chosen.value.every(id=>devices.value.some(row=>row.id===id&&row.accessMode==='simulated')))
const mode=computed(()=>archived.value?'retired':filters.status==='maintenance'?'maintenance':filters.source)
function selectMode(value) {
  archived.value=value==='retired'
  filters.source=['real','simulated'].includes(value)?value:''
  filters.status=archived.value||value==='maintenance'?value:'in_use'
  filters.online=''
  filters.groupId=undefined
}
function installationPoint({fieldName,installLocation}) {
  const point=installLocation?.trim()
  if (!point || !fieldName || !point.startsWith(fieldName)) return point
  const suffix=point.slice(fieldName.length)
  return /^[\s·•，,：:—–/-]|^$/.test(suffix) ? suffix.replace(/^[\s·•，,：:—–/-]+/,'') : point
}
const filters=reactive({ keyword:'',deviceType:'',fieldId:props.fieldId,online:'',status:'in_use',source:'',groupId:undefined,sort:'createdAt,desc' })
const devices=ref([])
const types=ref([])
const groups=ref([])
const stats=ref(null)
const count=ref(0)
const page=ref(1)
const loading=ref(true)
const error=ref('')
const wizard=ref(false)
const edit=ref(null)
const groupOpen=ref(false)
const csvOpen=ref(false)
const catalogOpen=ref(false)
const chosen=ref([])
const selectableIds=computed(()=>devices.value.filter(permitted).map(row=>row.id))
const selectedOnPage=computed(()=>selectableIds.value.filter(id=>chosen.value.includes(id)).length)
const allPageSelected=computed(()=>selectedOnPage.value>0&&selectedOnPage.value===selectableIds.value.length)
const groupTarget=ref()
const batchTags=ref('')
const busy=ref(false)
const advanced=ref(false)
let request=0,timer,debounce
function parameters() {
  return Object.fromEntries(Object.entries(filters).filter(([,value])=>value!=='' && value!=null))
}
const devicePanel = ref(null)
function refreshAgentContext(action) {
  if (action?.actionType !== 'ALERT_RESOLVE') return
  devicePanel.value?.refreshAgentContext()
  return refresh()
}
defineExpose({ refreshAgentContext })
async function refresh() {
  const current=++request
  loading.value=true
  try {
    const [list,totals]=await Promise.all([getDevices({...parameters(),page:page.value-1,size:20}),getDeviceStats({fieldId:filters.fieldId})])
    if(current!==request) return
    devices.value=list.content
    count.value=list.totalElements
    stats.value=totals
    error.value=''
  }catch(e){if(current===request) error.value=requestMessage(e,'读取设备台账失败')}
  finally{if(current===request) loading.value=false}
}
async function options() {
  try { [types.value,groups.value]=await Promise.all([getDeviceTypes(),getGroups()]) }
  catch(e){error.value=requestMessage(e,'读取设备类型或分组失败')}
}
function open(row=null){ edit.value=row;wizard.value=true }
function permitted(row){ return canEditIot.value&&(row.accessMode!=='simulated'||isIotAdmin.value) }
function selectPage(checked) {
  chosen.value=checked?[...selectableIds.value]:[]
}
const batchActions={enable:'批量启用',disable:'批量停用',retire:'批量退役',purge_simulated:'批量删除模拟设备'}
async function lifecycleBatch(action) {
  if (busy.value || !chosen.value.length) return
  const ids=[...chosen.value]
  if (['retire','purge_simulated'].includes(action)) {
    const message=action==='purge_simulated'?'所选模拟设备、告警及相关模拟巡田资料将永久删除。':'设备将移入退役归档。'
    if (!await ElMessageBox.confirm('已选 '+ids.length+' 台。'+message,batchActions[action],
      {type:'warning',confirmButtonText:'确认'+batchActions[action],cancelButtonText:'取消'}).then(()=>true,()=>false)) return
  }
  busy.value=true
  try {
    const updated=await applyDeviceBatch({deviceIds:ids,action})
    chosen.value=[]
    await refresh()
    ElMessage.success('已处理 '+updated+' 台设备')
  } catch(error) { ElMessage.error(requestMessage(error,'批量操作失败')) }
  finally { busy.value=false }
}
function removed(id) {
  chosen.value=chosen.value.filter(selection=>selection!==id)
  if (detail.value===id) closeDevice()
  if (devices.value.length===1&&page.value>1) page.value--
  else refresh()
}
async function exportCsv() {
  busy.value=true
  try{
    const {data}=await exportDevicesCsv(parameters())
    const url=URL.createObjectURL(data)
    const anchor=document.createElement('a')
    anchor.href=url;anchor.download='patrol-devices.csv';anchor.click()
    setTimeout(()=>URL.revokeObjectURL(url),1000)
  }catch(e){ElMessage.error(await decodeBlobError(e,'导出失败'))}
  finally{busy.value=false}
}
async function batch(group) {
  if(busy.value||!chosen.value.length) return
  const options=group?{groupId:groupTarget.value}:{tags:batchTags.value.split(',').map(tag=>tag.trim()).filter(Boolean)}
  if(!group) {
    try { await ElMessageBox.confirm('这将替换所选设备的现有标签','批量更新标签',{type:'warning'}) }
    catch { return }
  }
  busy.value=true
  try{
    await applyDeviceBatch({deviceIds:chosen.value,...options})
    chosen.value=[];await refresh();ElMessage.success(group?'已加入设备分组':'设备标签已更新')
  }catch(e){ElMessage.error(requestMessage(e,'批量操作失败'))}
  finally{busy.value=false}
}
watch(filters,()=>{
  clearTimeout(debounce)
  debounce=setTimeout(()=>{chosen.value=[];if(page.value===1) refresh();else page.value=1},200)
})
watch(page,()=>{chosen.value=[];refresh()})
function openDevice(row) { detail.value=row.id }
function closeDevice() {
  detail.value=null
  replaceHashParams({deviceId:null,tab:null})
}
function registerDone(row) {
  refresh()
  if(!edit.value&&isIotAdmin.value&&row.accessMode==='real'&&row.protocol==='mqtt'&&row.status==='active') guide.value=row
}
function openKit(clear=false) {
  clearingKit.value=clear===true
  kitField.value=filters.fieldId
  kitError.value=''
  kitOpen.value=true
}
async function deployKit() {
  if(!kitField.value||busy.value) return
  if (clearingKit.value && !await ElMessageBox.confirm('指定地块的全部模拟设备、告警及相关模拟巡田资料将永久删除。',
    '确认清理模拟套件',{type:'warning',confirmButtonText:'确认清理',cancelButtonText:'取消'}).then(()=>true,()=>false)) return
  busy.value=true
  kitError.value=''
  try {
    if (clearingKit.value) {
      const count=await clearSimulatorKit(kitField.value)
      chosen.value=[]
      kitOpen.value=false
      await refresh()
      ElMessage.success('已清理 '+count+' 台模拟设备')
      return
    }
    const entries=await deploySimulatorKit(kitField.value)
    filters.fieldId=kitField.value
    selectMode('simulated')
    filters.keyword=''
    page.value=1
    kitOpen.value=false
    await refresh()
    simulator.value=entries[0].device
    ElMessage.success('地块演示套件已启动')
  } catch(cause) { kitError.value=requestMessage(cause,clearingKit.value?'清理模拟套件失败':'部署地块演示套件失败') }
  finally { busy.value=false }
}
function manage(key) {
  if(key==='deploy'||key==='clear') openKit(key==='clear')
  if(key==='catalog') catalogOpen.value=true
  if(key==='groups') groupOpen.value=true
  if(key==='import') csvOpen.value=true
  if(key==='export') exportCsv()
  if(key==='batch'&&chosen.value.length) batchOpen.value=true
  if(key==='access') emit('request-iot-access')
}
watch(()=>props.fieldId,id=>{filters.fieldId=id})
const routeParams=computed(()=>new URLSearchParams(props.route?.split('?')[1]))
const detailTab=computed(()=>routeParams.value.get('tab'))
const linkedDevice=computed(()=>{
  const id=routeParams.value.get('deviceId')
  return /^\d{1,15}$/.test(id)?Number(id):null
})
watch(linkedDevice,(id,previous)=>{
  if(id || detail.value===previous) detail.value=id
},{immediate:true})
const listQuery=computed(()=>{
  const params=routeParams.value
  return JSON.stringify(['deviceType','source','keyword','status','online'].map(key=>params.get(key)))
})
watch(listQuery,()=>{
  const params=routeParams.value
  for(const key of ['deviceType','source','keyword']) filters[key]=params.get(key)??''
  filters.status=params.get('status')||'in_use'
  archived.value=filters.status==='retired'
  const online=params.get('online')
  filters.online=online==='true'||online==='false'?online==='true':''
  if(archived.value||filters.status==='maintenance')filters.source=''
  advanced.value=['active','inactive'].includes(filters.status)||filters.online!==''
},{immediate:true})
watch([iotRole,()=>routeParams.value.get('add'),()=>routeParams.value.get('kit')],([role,add,kit])=>{
  if(!role) return
  if(add==='1'&&canEditIot.value) open()
  if(kit==='1'&&isIotAdmin.value) openKit()
},{immediate:true})
watch(iotRole,()=>{options();refresh()})
onMounted(()=>{
  iotSession().catch(()=>{});options();refresh()
  timer=setInterval(()=>{if(!document.hidden&&!loading.value&&!wizard.value) refresh()},10000)
})
onBeforeUnmount(()=>{clearInterval(timer);clearTimeout(debounce);request++})
</script>

<template>
  <main class="monitor-page iot-page iot-workbench device-workbench">
    <header class="bp-page-bar">
      <div><h1>设备管理</h1><p>统一管理田间传感器、无人机与模拟演示设备</p></div>
      <div class="iot-actions">
        <el-button v-if="canEditIot" class="bp-page-action is-primary" :icon="Connection" @click="open()">接入真实设备</el-button>
        <ElDropdown v-if="canEditIot||!auth.enabled" trigger="click" placement="bottom-end" @command="manage">
          <el-button class="bp-page-action">工具与沙盒 ▾</el-button>
          <template #dropdown><ElDropdownMenu>
            <ElDropdownItem v-if="isIotAdmin" command="deploy">一键部署模拟套件</ElDropdownItem>
            <ElDropdownItem v-if="isIotAdmin" command="clear">一键清理模拟套件</ElDropdownItem>
            <ElDropdownItem v-if="isIotAdmin" command="catalog" divided>类型与指标字典</ElDropdownItem>
            <ElDropdownItem v-if="isIotAdmin" command="groups">分组管理</ElDropdownItem>
            <ElDropdownItem v-if="canEditIot" :divided="isIotAdmin" command="import">CSV 导入</ElDropdownItem>
            <ElDropdownItem v-if="canEditIot" command="export">导出 CSV</ElDropdownItem>
            <ElDropdownItem v-if="canEditIot" command="batch" :disabled="!chosen.length">批量标签与分组</ElDropdownItem>
            <ElDropdownItem v-if="!auth.enabled" command="access" divided>切换设备访问权限</ElDropdownItem>
          </ElDropdownMenu></template>
        </ElDropdown>
      </div>
    </header>
    <div class="asset-summary" role="status">
      <strong>共管理 {{ stats?.total??'—' }} 台设备</strong>
      <span>在线 {{ stats?.online??'—' }}</span>
      <span>离线 {{ stats?.offline??'—' }}</span>
      <span>维护中 {{ stats?.maintenance??'—' }}</span>
      <span v-if="iotRole==='VIEWER'">只读</span>
    </div>
    <section class="monitor-panel iot-registry">
      <div class="workbench-section-head iot-registry-head">
        <nav class="workbench-tabs" aria-label="设备范围">
          <button v-for="[value,label] in modes" :key="value" type="button" :aria-pressed="mode===value" @click="selectMode(value)">{{ label }}<span v-if="value==='retired'&&stats" class="archive-count">{{ stats.retired }}</span></button>
        </nav>
        <div class="asset-search">
          <el-input v-model="filters.keyword" aria-label="搜索设备" placeholder="按名称或序列号搜索" clearable />
          <el-select class="botanical-select" :persistent="false" v-model="filters.deviceType" aria-label="设备类型" placeholder="全部类型">
            <el-option value="" label="全部类型" /><el-option v-for="type in types" :key="type.code" :value="type.code" :label="type.name" />
          </el-select>
          <button class="iot-filter-button" type="button" :aria-expanded="advanced" @click="advanced=!advanced">更多筛选</button>
        </div>
      </div>
      <div v-if="advanced" class="iot-filters iot-advanced">
        <el-select class="botanical-select" :persistent="false" v-model="filters.online" aria-label="在线状态" placeholder="全部在线状态"><el-option value="" label="全部在线状态" /><el-option :value="true" label="在线" /><el-option :value="false" label="离线" /></el-select>
        <el-select class="botanical-select" :persistent="false" v-if="!archived&&mode!=='maintenance'" v-model="filters.status" aria-label="业务状态" placeholder="全部在用状态"><el-option value="in_use" label="全部在用状态" />
          <el-option v-for="key in ['active','inactive']" :value="key" :key="key" :label="deviceStatuses[key]" />
        </el-select>
        <el-select class="botanical-select" :persistent="false" v-model="filters.groupId" aria-label="筛选分组" placeholder="全部分组"><el-option :value="undefined" label="全部分组" />
          <el-option v-for="group in groups" :key="group.id" :value="group.id" :label="group.groupName" /></el-select>
        <el-select class="botanical-select" :persistent="false" v-model="filters.sort" aria-label="排序"><el-option value="createdAt,desc" label="最新登记" />
          <el-option value="deviceName,asc" label="设备名称" /><el-option value="lastSeenAt,desc" label="最近上报" /></el-select>
      </div>
      <el-dialog v-model="batchOpen" title="批量标签与分组" width="min(600px, 94vw)" align-center>
        <p v-if="!chosen.length">请在设备台账中勾选需要操作的设备。</p>
        <div v-else class="dialog-form">
        <span>已选 {{ chosen.length }} 台</span>
        <el-select class="botanical-select" :persistent="false" v-if="isIotAdmin" v-model="groupTarget" aria-label="目标分组" placeholder="选择目标分组"><el-option :value="undefined" label="选择目标分组" />
          <el-option v-for="group in groups" :key="group.id" :value="group.id" :label="group.groupName" />
        </el-select>
        <el-button v-if="isIotAdmin" :disabled="busy||!groupTarget" @click="batch(true)">加入分组</el-button>
        <el-input v-model="batchTags" aria-label="批量标签" placeholder="标签用逗号分隔" />
        <el-button :disabled="busy" @click="batch(false)">替换所选标签</el-button>
        </div>
      </el-dialog>
      <p v-if="error" role="alert" class="monitor-error">{{ error }} <button class="text-button" @click="options();refresh()">重试</button></p>
      <div v-if="loading&&!devices.length&&!error" class="iot-skeleton" role="status" aria-label="正在加载设备">
        <span v-for="n in 4" :key="n"></span>
      </div>
      <div v-else-if="!devices.length&&!error" class="workbench-empty">
        <Box aria-hidden="true" /><strong>{{ archived ? '暂无退役设备' : '暂无符合条件的设备' }}</strong>
        <p>{{ archived ? '已退役的设备会出现在这里，可从此恢复或清理。' : '可调整地块、来源和关键词筛选，或通过页头接入设备。' }}</p>
      </div>
      <div v-if="devices.length" class="monitor-table-wrap workbench-scroll" :aria-busy="loading">
        <table class="monitor-table iot-table">
          <thead><tr><th v-if="canEditIot" class="device-select-column"><ElCheckbox aria-label="全选当前页" :model-value="allPageSelected"
            :indeterminate="selectedOnPage>0&&!allPageSelected" :disabled="busy||!selectableIds.length" @change="selectPage" /></th><th>设备与类型</th><th>所属地块 / 安装点</th>
            <th>连接与上报</th><th class="device-signal-column">电量／信号</th><th class="device-action-column">快捷操作</th></tr></thead>
          <tbody>
            <tr v-for="row in devices" @click="openDevice(row)" :key="row.id" :class="{'device-retired-row':row.status==='retired'}">
              <td v-if="canEditIot" data-label="选择" @click.stop><ElCheckbox :model-value="chosen.includes(row.id)" :disabled="!permitted(row)||busy"
                :aria-label="'选择'+row.deviceName" @change="checked=>{chosen=checked?[...chosen,row.id]:chosen.filter(id=>id!==row.id)}" /></td>
              <td data-label="设备与类型" :title="row.deviceSn">
                <button class="text-button" type="button" @click.stop="openDevice(row)">{{ row.deviceName }}</button>
                <small>{{ row.deviceTypeName || row.deviceType }} <span v-if="row.accessMode==='simulated'" class="demo-tag">模拟</span></small>
              </td>
              <td data-label="地块／安装点">{{ row.fieldName||'未绑定' }}<small v-if="installationPoint(row)">{{ installationPoint(row) }}</small>
                <small v-if="row.parentDeviceName">机库 {{ row.parentDeviceName }}</small></td>
              <td data-label="连接状态"><span class="flight-tag" :class="{ done:row.online }">{{ row.online?'在线':(row.lastSeenAt?'离线':'待连接') }}</span>
                <small>{{ deviceStatuses[row.status] }} · <time v-if="row.lastSeenAt" :datetime="row.lastSeenAt">{{ tableTime(row.lastSeenAt) }}</time><template v-else>未上报</template></small><DeviceHealthTag :device="row" /></td>
              <td data-label="电量／信号" class="device-signal-cell">
                <span>电量 <strong>{{ row.batteryPct==null?'—':row.batteryPct+'%' }}</strong></span>
                <small>信号 {{ row.signalStrengthPct==null?'—':row.signalStrengthPct+'%' }}</small>
              </td>
              <td data-label="快捷操作" class="device-action-cell" @click.stop>
                <div class="device-table-actions">
                  <button v-if="isIotAdmin&&row.status==='active'&&row.accessMode==='simulated'" type="button" class="action-pill is-sim" @click="simulator=row">模拟沙盒</button>
                  <button v-else-if="isIotAdmin&&row.status==='active'&&row.protocol==='mqtt'" type="button" class="action-pill is-real" @click="guide=row">接入配置</button>
                  <DeviceLifecycleActions :device="row" compact menu-edit @edit="open(row)" @changed="refresh" @removed="removed(row.id)" />
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="count>20" class="monitor-footer"><el-pagination v-model:current-page="page" :page-size="20" :total="count" layout="prev, pager, next" /></div>
    </section>
    <Transition name="workbench">
      <aside v-if="chosen.length" class="device-batch-bar" aria-label="设备批量操作">
        <strong>已选 {{ chosen.length }} 台</strong>
        <el-button v-if="isIotAdmin&&!archived" :disabled="busy" @click="lifecycleBatch('enable')">批量启用</el-button>
        <el-button v-if="isIotAdmin&&!archived" :disabled="busy" @click="lifecycleBatch('disable')">批量停用</el-button>
        <el-button v-if="isIotAdmin&&!archived" :disabled="busy" @click="batchOpen=true">加入分组</el-button>
        <el-button v-if="!archived" :disabled="busy" @click="batchOpen=true">更新标签</el-button>
        <el-button v-if="isIotAdmin&&!archived" :disabled="busy" @click="lifecycleBatch('retire')">批量退役</el-button>
        <el-button v-if="isIotAdmin" type="danger" plain :disabled="busy||!selectedAreSimulated" @click="lifecycleBatch('purge_simulated')">批量删除模拟设备</el-button>
        <el-button link @click="chosen=[]">清除选择</el-button>
      </aside>
    </Transition>
    <el-dialog v-model="kitOpen" :title="clearingKit?'清理地块模拟套件':'一键部署地块演示套件'" width="min(580px, 94vw)" align-center :close-on-click-modal="false">
      <form class="dialog-form" @submit.prevent="deployKit">
        <div class="connection-hero simulator-hero"><Box /><div><h3>完整地块演示</h3><p>土壤传感器 · 农业气象站 · 巡田无人机</p></div></div>
        <PatrolFieldSelect v-model="kitField" label="选择地块" :clearable="false" />
        <p v-if="kitError" class="monitor-error" role="alert">{{ kitError }}</p>
        <el-button type="primary" native-type="submit" :loading="busy" :disabled="!kitField">{{ clearingKit?'清理模拟设备':'部署并启动' }}</el-button>
      </form>
    </el-dialog>
    <DeviceConnectionDrawer :device="guide" @close="guide=null" />
    <SimulatorDrawer :device="simulator" @close="simulator=null" @changed="refresh" @removed="refresh" />
    <ElDrawer :model-value="!!detail" title="设备详情" size="min(100vw,960px)"
      @update:model-value="open=>{if(!open)closeDevice()}">
      <PatrolDeviceDetail ref="devicePanel" v-if="detail" :device-id="String(detail)" :key="detail+':'+detailTab" @changed="refresh" @removed="removed(detail)" />
    </ElDrawer>
    <DeviceWizard v-model="wizard" :device="edit" initial-mode="real" :initial-field-id="filters.fieldId" @saved="registerDone" />
    <DeviceGroupDialog v-model="groupOpen" @saved="options();refresh()" />
    <DeviceCsvDialog v-model="csvOpen" @saved="refresh" />
    <DeviceCatalogDialog v-model="catalogOpen" @saved="options();refresh()" />
  </main>
</template>
<style scoped>
.asset-summary{display:flex;flex-wrap:wrap;align-items:center;gap:8px 18px;color:#496456;font-size:14px}
.asset-summary strong{color:#143326}
.asset-summary span:before{content:"";display:inline-block;width:7px;height:7px;margin-right:6px;border-radius:50%;background:#a8b7af}
.asset-summary span:first-of-type:before{background:#34a772}
.asset-summary span:nth-of-type(3):before{background:#e6ab52}
.iot-registry{grid-template-columns:minmax(0,1fr);border-radius:18px;border-color:#e2ece6}
.iot-registry-head,.asset-search{display:flex;align-items:center;gap:8px;min-width:0}
.iot-registry-head{justify-content:space-between}
.asset-search{flex:1 1 375px;max-width:490px}
.asset-search .el-input{flex:1 1 180px;min-width:0}
.asset-search .el-select{width:132px}
.asset-search button{white-space:nowrap;border-radius:10px}
.workbench-tabs button{padding:5px 10px;font-size:13px;justify-content:center;gap:4px}
.workbench-tabs button[aria-pressed="true"] .archive-count{background:#ffffff2b;color:#fff}
.device-table-actions :deep(.device-row-actions.is-compact){min-width:0}
.iot-table .device-table-actions{max-width:100%;flex-wrap:wrap;gap:6px}
.iot-table tbody tr{cursor:pointer;transition:background .18s}
.iot-table tbody tr:hover{background:#f3faf5}
.iot-table td{padding-block:15px;overflow-wrap:anywhere}
.iot-table th{color:#496456;background:#f6faf7;font-size:13px}
.iot-table .text-button{font-weight:650;color:#143326;overflow-wrap:anywhere}
.demo-tag{padding:2px 6px;background:#eff1f6;color:#626e81;font-size:11px;border-radius:8px}
@media(min-width:961px){
  .iot-table{width:100%;table-layout:fixed;min-width:0}
  .device-select-column{width:44px}
  .device-action-column{width:198px}
  .device-signal-column{width:116px}
}
@media(max-width:960px){
  .iot-registry-head .workbench-tabs{width:100%;display:grid;grid-template-columns:repeat(3,minmax(0,1fr))}
  .workbench-tabs button{padding-inline:2px;font-size:12px;gap:2px}
  .asset-search{display:grid;grid-template-columns:minmax(0,1fr) auto;max-width:none}
  .asset-search .el-input{grid-column:1/-1}
  .asset-search .el-select{width:100%}
  .asset-summary{font-size:13px;gap:6px 12px}
  .iot-table,.iot-table tbody,.iot-table tr,.iot-table td{display:block;min-width:0;width:auto}
  .iot-table thead{display:none}
  .iot-table tr{position:relative;margin:8px;padding:12px;border-radius:14px;border:1px solid #e2ece6}
  .iot-table td{padding:6px 0;border:0}
  .iot-table td:before{display:none}
  .iot-table td[data-label="选择"]{position:absolute;right:12px;top:10px}
  .iot-table td[data-label="设备与类型"]{padding-right:36px}
  .iot-table td small{display:inline-block;margin-left:6px}
  .iot-table td[data-label="设备与类型"] small{display:block;margin-left:0}
  .iot-table .device-table-actions{flex-wrap:wrap}
}
</style>
