<script setup>
import { onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElCheckbox, ElDrawer, ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessage, ElMessageBox } from 'element-plus'
import PatrolFieldSelect from '../components/PatrolFieldSelect.vue'
import { ArrowDown, Box, CircleCheck, CircleClose, Connection, MagicStick, Tools } from '@element-plus/icons-vue'
import DeviceConnectForm from '../components/DeviceConnectForm.vue'
import DeviceConnectionDrawer from '../components/DeviceConnectionDrawer.vue'
import SimulatorDrawer from '../components/SimulatorDrawer.vue'
import PatrolDeviceDetail from './PatrolDeviceDetail.vue'
import DeviceWizard from '../components/DeviceWizard.vue'
import DeviceGroupDialog from '../components/DeviceGroupDialog.vue'
import DeviceCsvDialog from '../components/DeviceCsvDialog.vue'
import DeviceCatalogDialog from '../components/DeviceCatalogDialog.vue'
import { changeDeviceStatus, deviceStatuses, getDevices, getDeviceStats, retireDevice } from '../api/devices'
import { applyDeviceBatch, canEditIot, deploySimulatorKit, exportDevicesCsv, getDeviceTypes, getGroups, iotRole, isIotAdmin } from '../api/iot'
import { formatTime, requestMessage } from '../api/patrol'

const props=defineProps({fieldId:Number})
const realForm=ref(false), guide=ref(null), simulator=ref(null), detail=ref(null)
const kitOpen=ref(false), kitField=ref(), kitError=ref(''), batchOpen=ref(false)
const modes=[['','全部设备'],['real','实机接入'],['simulated','模拟演示']]
let openedFromRoute=false
const filters=reactive({ keyword:'',deviceType:'',fieldId:props.fieldId,online:'',status:'',source:'',groupId:undefined,sort:'createdAt,desc' })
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
const groupTarget=ref()
const batchTags=ref('')
const busy=ref(false)
const advanced=ref(false)
let request=0,timer,debounce
function parameters() {
  return Object.fromEntries(Object.entries(filters).filter(([,value])=>value!=='' && value!=null))
}
async function refresh() {
  const current=++request
  loading.value=true
  try {
    const [list,totals]=await Promise.all([getDevices({...parameters(),page:page.value-1,size:20}),getDeviceStats()])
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
async function change(row,status) {
  busy.value=true
  try{await changeDeviceStatus(row.id,status);await refresh();ElMessage.success('设备状态已更新')}
  catch(e){ElMessage.error(requestMessage(e,'更新设备状态失败'))}
  finally{busy.value=false}
}
async function retire(row) {
  try{await ElMessageBox.confirm(`退役「${row.deviceName}」并保留历史记录？`,'退役设备',
    {confirmButtonText:'确认退役',cancelButtonText:'取消',type:'warning'})}catch{return}
  busy.value=true
  try{await retireDevice(row.id);await refresh();ElMessage.success('设备已退役')}
  catch(e){ElMessage.error(requestMessage(e,'设备退役失败'))}
  finally{busy.value=false}
}
async function exportCsv() {
  busy.value=true
  try{
    const {data}=await exportDevicesCsv(parameters())
    const url=URL.createObjectURL(data)
    const anchor=document.createElement('a')
    anchor.href=url;anchor.download='patrol-devices.csv';anchor.click()
    setTimeout(()=>URL.revokeObjectURL(url),1000)
  }catch(e){ElMessage.error(requestMessage(e,'导出失败'))}
  finally{busy.value=false}
}
async function batch(group) {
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
function openDevice(row) {
  if(row.accessMode==='simulated') simulator.value=row
  else detail.value=row.id
}
function registerDone(row) {
  refresh()
  if(isIotAdmin.value) guide.value=row
  else ElMessage.success('设备已登记，可由管理员生成接入配置')
}
function openKit() {
  kitField.value=filters.fieldId
  kitError.value=''
  kitOpen.value=true
}
async function deployKit() {
  if(!kitField.value||busy.value) return
  busy.value=true
  kitError.value=''
  try {
    const entries=await deploySimulatorKit(kitField.value)
    filters.fieldId=kitField.value
    filters.source='simulated'
    filters.keyword=''
    page.value=1
    kitOpen.value=false
    await refresh()
    simulator.value=entries[0].device
    ElMessage.success('地块演示套件已启动')
  } catch(cause) { kitError.value=requestMessage(cause,'部署地块演示套件失败') }
  finally { busy.value=false }
}
function manage(key) {
  if(key==='catalog') catalogOpen.value=true
  if(key==='groups') groupOpen.value=true
  if(key==='import') csvOpen.value=true
  if(key==='export') exportCsv()
  if(key==='batch') batchOpen.value=true
}
watch(()=>props.fieldId,id=>{filters.fieldId=id})
function initialize() {
  if(!location.hash.startsWith('#/patrol/devices?') || openedFromRoute) return
  const params=new URLSearchParams(location.hash.split('?')[1])
  for(const key of ['deviceType','status','source','keyword']) filters[key]=params.get(key)??''
  if(/^\d{1,15}$/.test(params.get('fieldId'))) filters.fieldId=Number(params.get('fieldId'))
  const on=params.get('online')
  if(on==='true'||on==='false') filters.online=on==='true'
  advanced.value=!!(filters.status||filters.source||filters.online!=='')
  if(params.get('add')==='1'&&canEditIot.value) realForm.value=true
  if(params.get('kit')==='1'&&isIotAdmin.value) openKit()
  if(/^\d+$/.test(params.get('deviceId'))) detail.value=Number(params.get('deviceId'))
  if(iotRole.value) openedFromRoute=true
}
watch(iotRole,()=>{initialize();options();refresh()})
onMounted(()=>{
  initialize();options();refresh()
  timer=setInterval(()=>{if(!document.hidden&&!loading.value&&!wizard.value) refresh()},10000)
})
onBeforeUnmount(()=>{clearInterval(timer);clearTimeout(debounce);request++})
</script>

<template>
  <main class="monitor-page iot-page iot-workbench device-workbench">
    <header class="workbench-hero">
      <div><h1>设备接入与模拟</h1><p>统一管理实机连接、田间设备与模拟演示。</p></div>
      <div class="iot-actions">
        <el-button v-if="canEditIot" type="primary" :icon="Connection" @click="realForm=true">接入真实设备</el-button>
        <el-button v-if="isIotAdmin" class="kit-button" :icon="MagicStick" @click="openKit">一键部署模拟套件</el-button>
        <ElDropdown v-if="canEditIot" trigger="click" @command="manage">
          <el-button :icon="ArrowDown">更多管理</el-button>
          <template #dropdown><ElDropdownMenu>
            <ElDropdownItem v-if="isIotAdmin" command="catalog">类型与指标字典</ElDropdownItem>
            <ElDropdownItem v-if="isIotAdmin" command="groups">分组管理</ElDropdownItem>
            <ElDropdownItem command="import">CSV 导入</ElDropdownItem>
            <ElDropdownItem command="export">导出 CSV</ElDropdownItem>
            <ElDropdownItem command="batch">批量标签与分组</ElDropdownItem>
          </ElDropdownMenu></template>
        </ElDropdown>
      </div>
    </header>
    <dl class="device-stat-grid">
      <div v-for="(label,key) in { total:'设备总数',online:'在线',offline:'离线',maintenance:'维护中' }" :key="key" class="monitor-panel">
        <span class="device-stat-icon" :data-metric="key"><component :is="{total:Box,online:CircleCheck,offline:CircleClose,maintenance:Tools}[key]" /></span>
        <dt>{{ label }}</dt><dd>{{ stats?.[key]??'—' }}</dd>
      </div>
    </dl>
    <section class="monitor-panel iot-registry">
      <div class="workbench-section-head">
        <nav class="workbench-tabs" aria-label="设备来源">
          <button v-for="[value,label] in modes" :key="value" type="button" :aria-pressed="filters.source===value" @click="filters.source=value">{{ label }}</button>
        </nav>
        <span class="monitor-muted">{{ count }} 台设备</span>
      </div>
      <div class="iot-filters">
        <el-input v-model="filters.keyword" aria-label="搜索设备" placeholder="按名称或序列号搜索" clearable />
        <el-select class="botanical-select" :persistent="false" v-model="filters.deviceType" aria-label="设备类型" placeholder="全部类型">
          <el-option value="" label="全部类型" /><el-option v-for="type in types" :key="type.code" :value="type.code" :label="type.name" />
        </el-select>
        <PatrolFieldSelect v-model="filters.fieldId" />
        <button class="iot-filter-button" type="button" :aria-expanded="advanced" @click="advanced=!advanced">更多筛选</button>
      </div>
      <div v-if="advanced" class="iot-filters iot-advanced">
        <el-select class="botanical-select" :persistent="false" v-model="filters.online" aria-label="在线状态" placeholder="全部在线状态"><el-option value="" label="全部在线状态" /><el-option :value="true" label="在线" /><el-option :value="false" label="离线" /></el-select>
        <el-select class="botanical-select" :persistent="false" v-model="filters.status" aria-label="业务状态" placeholder="全部业务状态"><el-option value="" label="全部业务状态" />
          <el-option v-for="(label,key) in deviceStatuses" :value="key" :key="key" :label="label" />
        </el-select>
        <el-select class="botanical-select" :persistent="false" v-model="filters.groupId" aria-label="筛选分组" placeholder="全部分组"><el-option :value="undefined" label="全部分组" />
          <el-option v-for="group in groups" :key="group.id" :value="group.id" :label="group.groupName" /></el-select>
        <el-select class="botanical-select" :persistent="false" v-model="filters.sort" aria-label="排序"><el-option value="createdAt,desc" label="最新登记" />
          <el-option value="deviceName,asc" label="设备名称" /><el-option value="lastSeenAt,desc" label="最近上报" /></el-select>
      </div>
      <el-dialog v-model="batchOpen" title="批量标签与分组" width="min(500px,94vw)">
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
      <p v-else-if="!devices.length&&!error" class="monitor-empty">暂无符合条件的设备。可调整筛选，或添加设备。</p>
      <div v-if="devices.length" class="monitor-table-wrap" :aria-busy="loading">
        <table class="monitor-table iot-table">
          <thead><tr><th v-if="canEditIot">选择</th><th>设备</th><th>类型与来源</th><th>地块／安装点</th>
            <th>连接状态</th><th>电量／信号</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="row in devices" :key="row.id">
              <td v-if="canEditIot" data-label="选择"><ElCheckbox :model-value="chosen.includes(row.id)" :disabled="!permitted(row)||row.status==='retired'"
                :aria-label="'选择'+row.deviceName" @change="checked=>{chosen=checked?[...chosen,row.id]:chosen.filter(id=>id!==row.id)}" /></td>
              <td data-label="设备"><button class="text-button" type="button" @click="openDevice(row)">{{ row.deviceName }}</button><small>{{ row.deviceSn }}</small></td>
              <td data-label="类型与来源">{{ row.deviceTypeName || row.deviceType }}
                <small v-if="row.accessMode==='simulated'" class="iot-sim-badge">模拟数据</small>
                <small v-else>真实设备</small>
              </td>
              <td data-label="地块／安装点">{{ row.fieldName||'未绑定' }}<small v-if="row.installLocation">{{ row.installLocation }}</small>
                <small v-if="row.parentDeviceName">机库 {{ row.parentDeviceName }}</small></td>
              <td data-label="连接状态"><span class="flight-tag" :class="{ done:row.online }">{{ row.online?(row.accessMode==='simulated'?'模拟上报中':'在线'):(row.lastSeenAt?'离线':'待连接') }}</span>
                <small>{{ deviceStatuses[row.status] }} · {{ formatTime(row.lastSeenAt) }}</small></td>
              <td data-label="电量／信号">{{ row.batteryPct==null?'—':row.batteryPct+'%' }} ／ {{ row.signalStrengthPct==null?'—':row.signalStrengthPct+'%' }}</td>
              <td data-label="操作"><div v-if="row.status!=='retired'&&permitted(row)" class="device-row-actions">
                <el-button v-if="row.accessMode==='real'&&isIotAdmin&&row.status==='active'&&row.protocol==='mqtt'"
                  link type="primary" @click="guide=row">接入配置</el-button>
                <el-button v-if="row.accessMode==='simulated'" link type="primary" @click="simulator=row">模拟控制</el-button>
                <ElDropdown trigger="click" @command="key=>{if(key==='edit')open(row);if(key==='enable')change(row,row.status==='active'?'inactive':'active');if(key==='maintenance')change(row,'maintenance');if(key==='retire')retire(row)}">
                  <el-button link :aria-label="'管理 '+row.deviceName" :icon="ArrowDown">管理</el-button>
                  <template #dropdown><ElDropdownMenu>
                    <ElDropdownItem command="edit">编辑</ElDropdownItem>
                    <ElDropdownItem command="enable">{{ row.status==='active'?'停用':'启用' }}</ElDropdownItem>
                    <ElDropdownItem v-if="row.status!=='maintenance'" command="maintenance">标为维护中</ElDropdownItem>
                    <ElDropdownItem v-if="isIotAdmin" command="retire">退役</ElDropdownItem>
                  </ElDropdownMenu></template>
                </ElDropdown>
              </div><span v-else>—</span></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="count>20" class="monitor-footer"><el-pagination v-model:current-page="page" :page-size="20" :total="count" layout="prev, pager, next" /></div>
    </section>
    <el-dialog v-model="kitOpen" title="一键部署地块演示套件" width="min(480px,94vw)" :close-on-click-modal="false">
      <form class="dialog-form" @submit.prevent="deployKit">
        <div class="connection-hero simulator-hero"><Box /><div><h3>完整地块演示</h3><p>土壤传感器 · 农业气象站 · 巡田无人机</p></div></div>
        <PatrolFieldSelect v-model="kitField" label="选择演示地块" :clearable="false" />
        <p v-if="kitError" class="monitor-error" role="alert">{{ kitError }}</p>
        <el-button type="primary" native-type="submit" :loading="busy" :disabled="!kitField">部署并启动</el-button>
      </form>
    </el-dialog>
    <DeviceConnectForm v-model="realForm" :field-id="filters.fieldId" @saved="registerDone" />
    <DeviceConnectionDrawer :device="guide" @close="guide=null" />
    <SimulatorDrawer :device="simulator" @close="simulator=null" />
    <ElDrawer :model-value="!!detail" title="设备详情" size="min(100vw,960px)"
      @update:model-value="open=>{if(!open)detail=null}">
      <PatrolDeviceDetail v-if="detail" :device-id="String(detail)" :key="detail" />
    </ElDrawer>
    <DeviceWizard v-model="wizard" :device="edit" @saved="refresh" />
    <DeviceGroupDialog v-model="groupOpen" @saved="options();refresh()" />
    <DeviceCsvDialog v-model="csvOpen" @saved="refresh" />
    <DeviceCatalogDialog v-model="catalogOpen" @saved="options();refresh()" />
  </main>
</template>
