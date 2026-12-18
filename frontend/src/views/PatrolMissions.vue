<script setup>
import { iotSession, deploySimulatorKit } from '../api/iot'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Aim, MoreFilled, MapLocation, Plus, VideoPlay } from '@element-plus/icons-vue'
import { ElDropdown, ElDropdownMenu, ElDropdownItem, ElDrawer, ElMessageBox, ElSwitch, ElTag, ElTimePicker, ElTooltip } from 'element-plus'
import PatrolMissionMap from '../components/PatrolMissionMap.vue'
import PatrolFieldSelect from '../components/PatrolFieldSelect.vue'
import LegacyPatrolBindings from '../components/LegacyPatrolBindings.vue'
import SimulationBadge from '../components/common/SimulationBadge.vue'
import QuickFarmEvent from '../components/QuickFarmEvent.vue'
import { getDevices } from '../api/devices'
import { getField, getFieldSummary } from '../api/fields'
import { pestError, scanPestFlight } from '../api/pest'
import { operationsLink, listPrescriptions } from '../api/prescriptions'
import { useAuthStore } from '../stores/auth'
import { canEditIot, isIotAdmin } from '../api/iot'
import { createTask, deleteTask, formatTime, getFlight, getFlights, getTasks, newFlight, requestMessage,
  setTaskStatus, triggerFlight, updateTask, uploadFlightImage } from '../api/patrol'
import { coverageRoute, insideSegment, inField, waypointCollection } from '../composables/patrolRoute'
import { replaceHashParams } from '../composables/hashRoute'

const props=defineProps({fieldId:Number,fieldChoices:Array,route:String})
const emit=defineEmits(['copilot'])
function fertilizerLink(flight) {
  return flight?.fieldId && flight.status==='done' && (flight.ndviImagePath||flight.ndviTileUrl) && (!auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
    ? operationsLink(flight.fieldId,{tab:'studio',flightId:flight.id,mapType:'fertilize',create:1}) : undefined
}
const stressEventOpen=ref(false),stressEventDefaults=ref(null)
const auth=useAuthStore()
const scanId=ref(null)
const scanError=ref('')
const failedScanId=ref(null)
const canScan=computed(()=>!auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
async function scanFlight(flight) {
  if (scanId.value) return
  scanId.value=flight.id
  scanError.value=''
  failedScanId.value=null
  try {
    const detection=await scanPestFlight(flight.id)
    if (location.hash.startsWith('#/patrol/missions')) {
      location.hash='#/pest?detectionId='+detection.id+'&fieldId='+detection.fieldId
    }
  } catch (failure) {
    failedScanId.value=flight.id
    scanError.value=pestError(failure,'巡田病虫害扫描失败')
  } finally { scanId.value=null }
}
const params=computed(()=>new URLSearchParams(props.route?.split('?')[1]))
const view=computed({
  get:()=>params.value.get('draft')==='1'||(params.value.get('view')==='tasks'&&!params.value.has('flightId'))?'tasks':'flights',
  set:value=>{
    if(value!==view.value) replaceHashParams({view:value,draft:null,flightId:null,ndvi:null})
  },
})
const ndviOnly=computed({
  get:()=>params.value.get('ndvi')==='1',
  set:value=>replaceHashParams({ndvi:value?'1':null}),
})
const filter=ref(props.fieldId), draft=ref(false), editingPoints=ref(false), reviewing=ref(false)
const field=ref(null), chosenTask=ref(null), chosenFlight=ref(null), ndvi=ref(false), editingId=ref(null)
const comparison=ref([]), compareOpen=ref(false)
watch(()=>comparison.value.length,count=>{compareOpen.value=count===2})
const points=ref([]), tasks=ref([]), flights=ref([]), drones=ref([])
const busy=ref(false), error=ref(''), file=ref(), page=ref(1), total=ref(0)
const form=reactive({name:'',fieldId:undefined,droneDeviceId:undefined,scheduledAt:'',scheduleCron:'',requiresDock:false,
  scheduleMode:'none',scheduleTime:'08:00',weekDay:1})
const selectedDrone=computed(()=>drones.value.find(drone=>drone.id===form.droneDeviceId))
const weekDays=['周日','周一','周二','周三','周四','周五','周六']
const scheduleModes={none:'手动执行',once:'单次执行',daily:'每天',weekly:'每周',custom:'自定义 Cron'}
const validSchedule=computed(()=>{
  if(form.scheduleMode==='once') return Number.isFinite(Date.parse(form.scheduledAt+'+08:00'))
  if(form.scheduleMode==='custom') return form.scheduleCron.trim().split(/\s+/).length===5
  if(['daily','weekly'].includes(form.scheduleMode)) return /^\d{2}:\d{2}$/.test(form.scheduleTime)
  return true
})
const schedulePreview=computed(()=>{
  if(!validSchedule.value) return ''
  switch(form.scheduleMode) {
    case 'once': return form.scheduledAt.replace('T',' ').slice(0,16)+' 执行一次'
    case 'daily': return '每天 '+form.scheduleTime+' 执行'
    case 'weekly': return '每'+weekDays[form.weekDay]+' '+form.scheduleTime+' 执行'
    case 'custom': return '按自定义 Cron 执行（分、时、日、月、周）'
    default: return ''
  }
})
const canSave=computed(()=>!!(form.name.trim()&&form.fieldId&&selectedDrone.value&&points.value.length>=2&&validSchedule.value))
const statuses={active:'启用',paused:'暂停',pending:'待起飞',dispatching:'正在下发',flying:'飞行中',
  processing:'生成 NDVI',done:'已完成',failed:'失败'}
const grades=[['green_pct','良好','#309e58'],['yellow_pct','中等','#e9b631'],['red_pct','胁迫','#dc3a35']]
const comparisonFields=[['mean','NDVI 均值'],['red_pct','红区 · 胁迫'],['yellow_pct','黄区 · 中等'],['green_pct','绿区 · 良好']]
const canCompare=flight=>flight.status==='done'&&comparisonFields.every(([key])=>Number.isFinite(flight.ndviStats?.[key]))
function toggleComparison(flight) {
  error.value=''
  if (comparison.value.some(item=>item.id===flight.id)) {
    comparison.value=comparison.value.filter(item=>item.id!==flight.id)
    return
  }
  if (comparison.value.length>=2 || (comparison.value.length && comparison.value[0].fieldId!==flight.fieldId)) {
    error.value='请选择同一地块的两次已完成飞行，可先移除已选记录'
    return
  }
  const time=item=>Date.parse(item.endTime??item.startTime??item.createdAt)
  comparison.value=[...comparison.value,flight].sort((a,b)=>time(a)-time(b)||a.id-b.id)
}
function compareValue(item,key) {
  return item.ndviStats[key].toFixed(key==='mean'?2:1)+(key==='mean'?'':'%')
}
function delta(key) {
  const value=comparison.value[1].ndviStats[key]-comparison.value[0].ndviStats[key]
  return (value>0?'+':'')+value.toFixed(key==='mean'?2:1)+(key==='mean'?'':' 个百分点')
}
const stats=computed(()=>chosenFlight.value?.ndviStats)
const ndviValue=(value,digits,suffix='')=>Number.isFinite(value)?value.toFixed(digits)+suffix:'—'
const prescription=ref(null)
let rxRequest=0
async function loadPlan(){
  const token=++rxRequest
  const flight=chosenFlight.value
  prescription.value=null
  if(!flight?.ndviStats || !flight.fieldId)return
  try{
    const page=await listPrescriptions({fieldId:flight.fieldId,mapType:'fertilize',size:10})
    if(token===rxRequest)prescription.value=page.content.find(row=>Number(row.flightId??row.flight_id)===flight.id&&
      (row.mapType??row.map_type)==='fertilize'&&!['cancelled','failed'].includes(row.status))
  }catch{ /* A missing plan must not prevent viewing the flight. */ }
}
watch(chosenFlight,loadPlan,{flush:'sync'})
function compareFlight(){
  if(comparison.value.length===2) compareOpen.value=true
  else if(chosenFlight.value&&canCompare(chosenFlight.value)&&!comparison.value.some(row=>row.id===chosenFlight.value.id))
    toggleComparison(chosenFlight.value)
  else error.value='请从同一地块的长势记录中点击「···」加入对比'
}
const simulated=computed(()=>chosenFlight.value?.droneAccessMode==='simulated')
const selectedField=computed(()=>filter.value??props.fieldChoices?.[0]?.id)
const flightWeather=ref(null)
const weatherField=computed(()=>draft.value?form.fieldId:field.value?.id??selectedField.value)
let request=0,mapRequest=0,weatherRequest=0,droneRequest=0,timer
const path=task=>task?.routeGeojson?.features?.map(item=>item.geometry.coordinates.slice(0,2))??[]
function refreshAgentContext(action) {
  if (action?.actionType==='PRESCRIPTION_DRAFT') return loadPlan()
  if (action?.actionType==='PATROL_MISSION') return refresh(true)
}
defineExpose({ refreshAgentContext })
async function refresh(both=false) {
  const current=++request
  try {
    const query={fieldId:filter.value,page:page.value-1,size:12}
    const tasksVisible=view.value==='tasks'
    const [taskPage,flightPage]=await Promise.all([
      tasksVisible || both===true ? getTasks(query) : null,
      !tasksVisible || both===true ? getFlights({...query,ndviOnly:ndviOnly.value}) : null,
    ])
    if(current!==request) return
    if(taskPage) tasks.value=taskPage.content
    if(flightPage) flights.value=flightPage.content
    total.value=(tasksVisible?taskPage:flightPage).totalElements
    if(tasksVisible||draft.value||params.value.has('flightId')||chosenFlight.value||!flights.value.length)return
    let latest=flights.value.find(row=>row.status==='done'&&row.ndviTileUrl)
    if(!latest&&!ndviOnly.value&&page.value===1&&total.value>flights.value.length){
      const ready=await getFlights({...query,size:1,ndviOnly:true}).catch(()=>null)
      latest=ready?.content[0]
    }
    if(current===request&&!draft.value&&!chosenFlight.value&&!params.value.has('flightId'))
      await chooseFlight(latest??flights.value[0])
  } catch(cause) { if(current===request) error.value=requestMessage(cause,'读取巡田工作台失败') }
}
async function setMapField(id) {
  const current=++mapRequest
  const choice=props.fieldChoices?.find(row=>row.id===id)
  if(choice?.geometry||!id) {field.value=choice??null;return true}
  try {
    const result=await getField(id)
    if(current!==mapRequest) return false
    field.value=result
    return true
  } catch(cause) { if(current===mapRequest) error.value=requestMessage(cause,'读取地块边界失败');return false }
}
async function chooseTask(task) {
  draft.value=false;ndvi.value=false;chosenFlight.value=null
  chosenTask.value=task
  points.value=path(task)
  await setMapField(task.fieldId)
}
async function chooseFlight(flight,showNdvi=Boolean(flight?.ndviTileUrl)) {
  draft.value=false;chosenTask.value=null;chosenFlight.value=flight;ndvi.value=showNdvi
  points.value=[]
  const mapReady=setMapField(flight.fieldId)
  const result=await getTasks({fieldId:flight.fieldId,size:200})
    .catch(()=>null)
  if(chosenFlight.value?.id!==flight.id) return
  points.value=path(result?.content.find(task=>task.id===flight.taskId))
  await mapReady
}
function autoRoute() {
  error.value=''
  try { points.value=coverageRoute(field.value?.geometry);editingPoints.value=false }
  catch(cause) { error.value=cause.message;points.value=[] }
}
async function prepare(id, original=null) {
  const current=++droneRequest
  form.droneDeviceId=undefined
  points.value=[];drones.value=[]
  if(!id||!await setMapField(id)||current!==droneRequest||!draft.value||form.fieldId!==id) return
  if (original && original.fieldId===id) points.value=path(original)
  else autoRoute()
  try {
    const available=await availableDrones(id)
    if(current!==droneRequest||!draft.value||form.fieldId!==id) return
    drones.value=available
    form.droneDeviceId=(available.find(row=>row.id===original?.droneDeviceId)
      ??available.find(row=>row.online)??available[0])?.id
  } catch(cause) { if(current===droneRequest) error.value=requestMessage(cause,'读取可用无人机失败') }
}
function localTime(value) {
  return new Intl.DateTimeFormat('sv-SE',{timeZone:'Asia/Shanghai',dateStyle:'short',timeStyle:'medium'})
    .format(new Date(value)).replace(' ','T')
}
function scheduleForm(task) {
  if(task?.scheduledAt) return {scheduleMode:'once',scheduledAt:localTime(task.scheduledAt)}
  if(!task?.scheduleCron) return {scheduleMode:'none'}
  const clock=task.scheduleCron.match(/^(\d{1,2}) (\d{1,2}) \* \* (\*|[0-7])$/)
  if(!clock) return {scheduleMode:'custom',scheduleCron:task.scheduleCron}
  return {scheduleMode:clock[3]==='*'?'daily':'weekly',
    scheduleTime:clock[2].padStart(2,'0')+':'+clock[1].padStart(2,'0'),weekDay:clock[3]==='*'?1:Number(clock[3])%7}
}
function schedulePayload() {
  if(form.scheduleMode==='once') return {scheduleCron:null,scheduledAt:new Date(form.scheduledAt+'+08:00').toISOString()}
  if(form.scheduleMode==='custom') return {scheduleCron:form.scheduleCron.trim(),scheduledAt:null}
  if(form.scheduleMode==='none') return {scheduleCron:null,scheduledAt:null}
  const [hour,minute]=form.scheduleTime.split(':').map(Number)
  return {scheduleCron:[minute,hour,'*','*',form.scheduleMode==='daily'?'*':form.weekDay].join(' '),scheduledAt:null}
}
async function availableDrones(id) {
  const available=[]
  for(let page=0;;page++) {
    const result=await getDevices({deviceType:'drone',status:'active',page,size:200})
    available.push(...result.content.filter(row=>row.fieldId===null||row.fieldId===id))
    if(page+1>=result.totalPages||result.content.length<200) break
  }
  return available.sort((a,b)=>Number(b.fieldId===id)-Number(a.fieldId===id))
}
function routineName(id) {
  const name=props.fieldChoices?.find(row=>row.id===id)?.name || field.value?.name || '当前地块'
  const now=new Date()
  const [month,day,hour,minute]=[now.getMonth()+1,now.getDate(),now.getHours(),now.getMinutes()].map(n=>String(n).padStart(2,'0'))
  return name.slice(0,78)+' · 例行巡田 '+month+'-'+day+' '+hour+':'+minute
}
const noDrone=ref(false), deploying=ref(false)
const kitField=computed(()=>draft.value?form.fieldId:selectedField.value)
let probe=0
async function probeDrones() {
  const current=++probe
  noDrone.value=false
  if(!kitField.value||!isIotAdmin.value)return
  try {
    const rows=await availableDrones(kitField.value)
    if(current===probe)noDrone.value=!rows.some(row=>row.online)
  } catch { /* 新建与快速巡田会再次检查设备并显示具体错误 */ }
}
watch([kitField,isIotAdmin],probeDrones,{immediate:true})
async function deployKit() {
  const id=kitField.value
  if(!id||!isIotAdmin.value||deploying.value)return
  deploying.value=true
  error.value=''
  try {
    await deploySimulatorKit(id)
    await Promise.all([refresh(),probeDrones()])
    if(draft.value&&form.fieldId===id){
      const rows=await availableDrones(id)
      if(draft.value&&form.fieldId===id) {
        drones.value=rows
        if(!selectedDrone.value?.online)form.droneDeviceId=rows.find(row=>row.online)?.id
      }
    }
  } catch(cause){error.value=requestMessage(cause,'部署演示套件失败')}
  finally{deploying.value=false}
}
async function quickLaunch() {
  const id=selectedField.value
  if(!canEditIot.value||busy.value||draft.value||!id)return
  busy.value=true
  error.value=''
  try {
    const drone=(await availableDrones(id)).find(row=>row.online)
    if(id!==selectedField.value)return
    noDrone.value=!drone
    if(!drone){error.value='当前地块暂无在线无人机，请检查设备连接。';return}
    const choice=props.fieldChoices?.find(row=>row.id===id)
    const target=choice?.geometry?choice:await getField(id)
    const route=coverageRoute(target.geometry)
    if(route.length<2)throw new Error('请在新建任务中手动规划航线')
    const taskName=routineName(id)
    if(id!==selectedField.value||!await confirmLaunch(taskName+' · '+drone.deviceName,drone.accessMode==='simulated',id))return
    if(id!==selectedField.value||!canEditIot.value||draft.value)return
    const task=await createTask({fieldId:id,taskName,droneDeviceId:drone.id,requiresDock:false,
      scheduledAt:null,scheduleCron:null,routeGeojson:waypointCollection(route)})
    page.value=1
    filter.value=id
    await dispatch(task)
  } catch(cause){error.value=requestMessage(cause,'快速巡田失败');refresh()}
  finally{busy.value=false}
}
function cancelDraft(){
  draft.value=false
  editingPoints.value=false
  points.value=[]
  setMapField(selectedField.value)
  if(view.value==='flights')refresh()
}
function startDraft(task=null, copy=false) {
  chosenTask.value=null;chosenFlight.value=null;ndvi.value=false;editingPoints.value=false;error.value=''
  editingId.value=copy?null:task?.id??null
  draft.value=true
  Object.assign(form,{name:copy?task.taskName.slice(0,95)+'（副本）':task?.taskName??routineName(selectedField.value),
    fieldId:task?.fieldId??selectedField.value,droneDeviceId:undefined,
    scheduledAt:'',scheduleCron:'',scheduleTime:'08:00',weekDay:1,requiresDock:task?.requiresDock??false,
    ...scheduleForm(editingId.value?task:null)})
  prepare(form.fieldId,task)
}
watch([()=>params.value.get('draft'),canEditIot],([requested,allowed])=>{
  if(requested!=='1'||!allowed) return
  startDraft()
  replaceHashParams({draft:null,flightId:null,view:'tasks'})
},{immediate:true,flush:'post'})

function stressContext() {
  const row=chosenFlight.value
  return `航次 ${row.taskName} #${row.id} · ${simulated.value?'模拟演示飞行':'真实巡田'} · NDVI 均值 ${ndviValue(stats.value.mean,2)} · 胁迫区 ${stats.value.red_pct.toFixed(1)}%`
}
function analyzeStress() {
  const prior=comparison.value.filter(item=>item.id!==chosenFlight.value.id&&item.fieldId===chosenFlight.value.fieldId)
    .map(item=>`${item.taskName} NDVI ${item.ndviStats.mean.toFixed(2)}`).join('；')
  emit('copilot',{fieldId:chosenFlight.value.fieldId,prompt:'请结合长势、墒情、地温与历史飞行判断胁迫原因，给出现场复核步骤。需复查时直接起草无人机巡田任务卡，有施肥依据时直接起草变量施肥处方卡供我确认。模拟数据仅供演练。\n'
    +stressContext()+(prior?'\n对比航次：'+prior:'')})
}
function recordStress() {
  stressEventDefaults.value={eventType:'inspect',remark:stressContext()+'。请补充实地核查结果。'}
  stressEventOpen.value=true
}
async function removeTask(task) {
  if (busy.value || !await ElMessageBox.confirm('删除「'+task.taskName+'」？已完成飞行记录仍可查看。',
    '删除巡田任务',{type:'warning',confirmButtonText:'确认删除',cancelButtonText:'取消'}).then(()=>true,()=>false)) return
  busy.value=true;error.value=''
  try {
    await deleteTask(task.id)
    if (chosenTask.value?.id===task.id) {chosenTask.value=null;points.value=[]}
    if (tasks.value.length===1&&page.value>1) page.value--
    else {view.value='tasks';await refresh()}
  } catch(cause) {error.value=requestMessage(cause,'删除巡田任务失败')}
  finally {busy.value=false}
}
function addWaypoint(point) {
  if(!draft.value||!editingPoints.value) return
  const geometry=field.value?.geometry
  if(!inField(point,geometry)||(points.value.length&&!insideSegment(points.value.at(-1),point,geometry))) {
    error.value='请在地块内选择航点，连接航段也需位于地块内'
    return
  }
  if(points.value.length>=1000) {error.value='最多 1000 个航点';return}
  error.value=''
  points.value=[...points.value,point]
}
async function getFlightWeather(fieldId) {
  try { return (await getFieldSummary(fieldId)).forecast?.flight }
  catch { return null }
}
async function refreshWeather() {
  const current=++weatherRequest
  flightWeather.value=null
  if (!weatherField.value) return
  const result=await getFlightWeather(weatherField.value)
  if (current===weatherRequest) flightWeather.value=result
}
async function confirmLaunch(name,simulation,fieldId) {
  const weather=await getFlightWeather(fieldId)
  if (weatherField.value===fieldId) flightWeather.value=weather
  if(simulation&&!weather?.risky) return true
  const check='请核对「'+name+'」的航线、无人机状态和现场天气。'
  const detail=weather?.risky ? weather.reasons.join('、')+'。' :
    weather?.available ? '' : '暂未取得完整的地块风雨数据。'
  return ElMessageBox.confirm(detail+check,weather?.risky?'气象安全预警':'确认实机起飞',
    {confirmButtonText:simulation?'继续模拟起飞':'下发起飞',cancelButtonText:'取消',type:'warning'}).then(()=>true,()=>false)
}
async function dispatch(task) {
  const pending=await newFlight(task.id)
  const flight=await triggerFlight(pending.id)
  replaceHashParams({view:'flights',flightId:null,ndvi:null})
  await chooseFlight(flight)
  refresh()
}
async function save(launch) {
  if(!canSave.value||busy.value||(launch&&!selectedDrone.value.online)) return
  busy.value=true;error.value=''
  try {
    if(launch&&!await confirmLaunch(form.name,selectedDrone.value.accessMode==='simulated',form.fieldId)) return
    const payload={taskName:form.name.trim(),fieldId:form.fieldId,droneDeviceId:form.droneDeviceId,
      routeGeojson:waypointCollection(points.value),requiresDock:form.requiresDock&&selectedDrone.value.accessMode==='real',
      ...schedulePayload()}
    const task=editingId.value?await updateTask(editingId.value,payload):await createTask(payload)
    await chooseTask(task)
    filter.value=task.fieldId
    if(launch) await dispatch(task)
    else await refresh()
  } catch(cause) { error.value=requestMessage(cause,'保存或启动巡田失败') }
  finally { busy.value=false }
}
async function start(task) {
  if(busy.value||!task.droneOnline) return
  busy.value=true;error.value=''
  try {
    if(await confirmLaunch(task.taskName,task.droneAccessMode==='simulated',task.fieldId)) await dispatch(task)
  }
  catch(cause){error.value=requestMessage(cause,'下发巡田任务失败')}
  finally{busy.value=false}
}
async function status(task) {
  try {await setTaskStatus(task.id,task.status==='active'?'paused':'active');refresh()}
  catch(cause){error.value=requestMessage(cause,'更新任务状态失败')}
}
const uploadingImage=ref(false)
let disposed=false
async function upload(event) {
  const image=event.target.files?.[0]
  event.target.value=''
  const flightId=chosenFlight.value?.id
  if(!image||!flightId||uploadingImage.value) return
  uploadingImage.value=true
  try {
    const updated=await uploadFlightImage(flightId,image)
    if(!disposed&&chosenFlight.value?.id===flightId) chosenFlight.value=updated
  } catch(cause) {
    if(!disposed&&chosenFlight.value?.id===flightId) error.value=requestMessage(cause,'上传多光谱影像失败')
  } finally {
    uploadingImage.value=false
  }
}
async function updateFlight() {
  if(document.hidden) return
  const prior=chosenFlight.value
  if(!prior||['done','failed'].includes(prior.status)) return
  try {
    const result=await getFlight(prior.id)
    if(chosenFlight.value?.id!==prior.id) return
    chosenFlight.value=result
    if(result.ndviTileUrl) ndvi.value=true
    if(result.status!==prior.status) refresh()
  } catch { /* The next poll retries an interrupted status request. */ }
}
watch(()=>props.fieldId,id=>{
  filter.value=id
  comparison.value=[]
  if (draft.value) return
  flights.value=[];tasks.value=[]
  chosenTask.value=null;chosenFlight.value=null;ndvi.value=false;points.value=[]
  setMapField(selectedField.value)
})
watch(view,next=>{if(next==='tasks'&&!draft.value){chosenFlight.value=null;ndvi.value=false;points.value=[]}})
watch([view,filter,ndviOnly],()=>{if(page.value!==1)page.value=1;else refresh()})
watch(page,refresh)
watch(weatherField,refreshWeather,{immediate:true})
watch(selectedField,id=>{if(!draft.value&&!chosenTask.value&&!chosenFlight.value)setMapField(id)})
watch(()=>params.value.get('flightId'),async(id,previous,cleanup)=>{
  if(!/^\d{1,15}$/.test(id)) {
    if(previous && chosenFlight.value?.id===Number(previous)) {
      chosenFlight.value=null;ndvi.value=false;points.value=[]
      setMapField(selectedField.value)
    }
    return
  }
  let current=true
  cleanup(()=>{current=false})
  try {
    const flight=await getFlight(id)
    if(current&&!draft.value) await chooseFlight(flight)
  } catch(cause) { if(current) error.value=requestMessage(cause,'读取飞行记录失败') }
},{immediate:true})
onMounted(()=>{
  iotSession().catch(()=>{})
  refresh()
  if (!draft.value&&!params.value.has('flightId')&&selectedField.value) setMapField(selectedField.value)
  timer=setInterval(updateFlight,2000)
})
onBeforeUnmount(()=>{disposed=true;clearInterval(timer);request++;mapRequest++;weatherRequest++;droneRequest++})
</script>

<template>
  <main class="iot-workbench missions-workbench">
    <header class="bp-page-bar">
      <div class="mission-heading"><h1>无人机巡田</h1>
        <el-tooltip v-if="weatherField" :content="flightWeather?.reasons?.join('、') || '依据当前观测及今日风雨预报，请以现场条件为准'">
          <el-tag :type="flightWeather?.risky?'warning':flightWeather?.available?'success':'info'" effect="light" round>{{ flightWeather?.risky?'● 风雨预警，谨慎起飞':flightWeather?.available?'● 适航良好':'● 天气暂未核实' }}</el-tag>
        </el-tooltip>
      </div>
      <div class="iot-actions">
        <el-button v-if="canEditIot" class="bp-page-action" :disabled="busy" :icon="Plus" @click="startDraft()">新建航线</el-button>
        <el-button v-if="canEditIot" class="bp-page-action is-primary" :disabled="busy||draft||!selectedField||deploying" :icon="VideoPlay" @click="quickLaunch">一键立即巡田</el-button>
        <ElDropdown v-if="isIotAdmin" trigger="click" placement="bottom-end">
          <el-button class="bp-page-action" :icon="MoreFilled" aria-label="巡田管理" />
          <template #dropdown><ElDropdownMenu>
            <ElDropdownItem @click="reviewing=true">核对历史任务</ElDropdownItem>
          </ElDropdownMenu></template>
        </ElDropdown>
      </div>
    </header>
    <p v-if="error" class="monitor-error" role="alert">{{ error }}</p>
    <div v-if="isIotAdmin&&noDrone&&kitField" class="iot-kit-bar">
      暂无在线无人机，可使用模拟设备体验巡田。
      <el-button type="primary" :loading="deploying" :disabled="busy" @click="deployKit">一键部署演示套件</el-button>
    </div>
    <div class="mission-layout">
      <aside class="monitor-panel mission-sidebar">
        <form v-if="draft" class="dialog-form" @submit.prevent="save(false)">
          <div class="workbench-section-head"><h2>{{ editingId?'编辑巡田航线':'规划巡田航线' }}</h2><el-button link @click="cancelDraft">取消</el-button></div>
          <label for="mission-name">任务名称</label><el-input id="mission-name" v-model="form.name" maxlength="100" />
          <PatrolFieldSelect v-if="!editingId" v-model="form.fieldId" label="任务地块" :clearable="false" @update:model-value="prepare" />
          <p v-else>任务地块 · {{ field?.name }}</p>
          <el-select v-model="form.droneDeviceId" aria-label="可用无人机" placeholder="选择已启用无人机">
            <el-option v-for="drone in drones" :key="drone.id" :value="drone.id"
              :label="drone.deviceName+(drone.accessMode==='simulated'?' · 模拟':' · 实机')+(drone.online?' · 在线':' · 离线')" />
          </el-select>
          <p v-if="!drones.length" class="monitor-muted">暂无可用的已启用无人机。<a href="#/patrol/devices?deviceType=drone&amp;status=in_use">前往设备台账</a></p>
          <p v-else-if="selectedDrone&&!selectedDrone.online" class="monitor-muted">无人机离线，可先保存航线。</p>
          <div class="mission-waypoints">
            <h3>航点 · {{ points.length }}</h3>
            <el-button size="small" @click="autoRoute" :disabled="!field">自动覆盖</el-button>
            <el-button size="small" :type="editingPoints?'primary':'default'" @click="editingPoints=!editingPoints">地图加点</el-button>
            <el-button v-if="editingPoints" size="small" @click="points=points.slice(0,-1)">撤销</el-button>
            <el-button v-if="editingPoints" size="small" @click="points=[]">清空重绘</el-button>
          </div>
          <p v-if="editingPoints" class="monitor-muted">在地图内依次点击新增航点。</p>
          <details class="iot-disclosure"><summary>计划与机库</summary>
            <div class="dialog-form">
              <el-select v-model="form.scheduleMode" aria-label="执行频率">
                <el-option v-for="(label,mode) in scheduleModes" :key="mode" :label="label" :value="mode" />
              </el-select>
              <el-date-picker v-if="form.scheduleMode==='once'" v-model="form.scheduledAt" type="datetime" placeholder="计划执行时间"
                value-format="YYYY-MM-DDTHH:mm:00" format="YYYY-MM-DD HH:mm" aria-label="计划执行时间" />
              <el-select v-if="form.scheduleMode==='weekly'" v-model="form.weekDay" aria-label="每周执行日">
                <el-option v-for="(label,day) in weekDays" :key="day" :label="label" :value="day" />
              </el-select>
              <ElTimePicker v-if="form.scheduleMode==='daily'||form.scheduleMode==='weekly'" v-model="form.scheduleTime"
                format="HH:mm" value-format="HH:mm" aria-label="执行时间" />
              <el-input v-if="form.scheduleMode==='custom'" v-model="form.scheduleCron" placeholder="例如 0 8 * * 1-5" aria-label="Cron 计划" />
              <p v-if="schedulePreview" class="monitor-muted">{{ schedulePreview }} · 北京时间</p>
              <ElSwitch v-if="selectedDrone?.accessMode==='real'" v-model="form.requiresDock" active-text="使用机库自动起降" />
            </div>
          </details>
          <div class="dialog-actions">
            <el-button native-type="submit" :loading="busy" :disabled="!canSave">保存</el-button>
            <el-button v-if="!editingId" type="primary" :icon="VideoPlay" :loading="busy" :disabled="!canSave||!selectedDrone?.online"
              @click="save(true)">保存并起飞</el-button>
          </div>
        </form>
        <template v-else>
          <nav class="workbench-tabs" aria-label="巡田记录">
            <button type="button" :aria-pressed="view==='flights'" @click="view='flights'">长势记录</button>
            <button type="button" :aria-pressed="view==='tasks'" @click="view='tasks'">巡田任务</button>
          </nav>
          <ElSwitch v-if="view==='flights'" v-model="ndviOnly" aria-label="仅看已生成 NDVI" active-text="仅看已生成 NDVI" />
          <ol v-if="view==='tasks'" class="mission-timeline">
            <li v-for="task in tasks" :key="task.id" :class="{'is-selected':chosenTask?.id===task.id}">
              <div class="mission-card-head">
                <button type="button" class="mission-title" @click="chooseTask(task)">{{ task.taskName }}</button>
                <span class="flight-tag" :class="{done:task.status==='active'}">{{ statuses[task.status] }}</span>
                <el-dropdown v-if="canEditIot" trigger="click" :disabled="busy">
                  <el-button text circle :icon="MoreFilled" aria-label="更多任务操作" />
                  <template #dropdown><el-dropdown-menu>
                    <el-dropdown-item @click="startDraft(task)">编辑航线</el-dropdown-item>
                    <el-dropdown-item @click="startDraft(task,true)">复制任务</el-dropdown-item>
                    <el-dropdown-item v-if="task.droneDeviceId" @click="status(task)">{{ task.status==='active'?'暂停':'启用' }}</el-dropdown-item>
                    <el-dropdown-item divided @click="removeTask(task)">删除任务</el-dropdown-item>
                  </el-dropdown-menu></template>
                </el-dropdown>
              </div>
              <p>{{ task.fieldName }} · {{ task.droneName||task.droneSn }}</p>
              <SimulationBadge v-if="task.droneAccessMode==='simulated'" />
              <div v-if="canEditIot&&task.status==='active'&&task.droneDeviceId" class="flight-card-actions">
                <el-button size="small" type="primary" :disabled="busy||!task.droneOnline" @click="start(task)">一键起飞</el-button>
              </div>
            </li>
          </ol>
          <ol v-else class="mission-timeline">
            <li v-for="flight in flights" :key="flight.id" class="flight-item" @click="chooseFlight(flight)" :class="{'is-selected':chosenFlight?.id===flight.id}">
              <div class="mission-card-head">
                <button class="mission-title" :title="flight.taskName+' · '+formatTime(flight.startTime??flight.createdAt)" @click.stop="chooseFlight(flight)">{{ formatTime(flight.startTime??flight.createdAt).slice(0,-3) }}</button>
                <b v-if="Number.isFinite(flight.ndviStats?.mean)">{{ flight.ndviStats.mean.toFixed(2) }}</b>
                <span v-else class="flight-tag">{{ statuses[flight.status] }}</span>
                <el-dropdown v-if="fertilizerLink(flight)||canCompare(flight)||(canScan&&flight.status==='done')" trigger="click">
                  <el-button text circle :icon="MoreFilled" @click.stop aria-label="更多航次操作" />
                  <template #dropdown><el-dropdown-menu>
                    <el-dropdown-item v-if="fertilizerLink(flight)"><a :href="fertilizerLink(flight)">按此长势生成施肥处方</a></el-dropdown-item>
                    <el-dropdown-item v-if="canCompare(flight)" @click="toggleComparison(flight)">{{ comparison.some(row=>row.id===flight.id)?'移出对比':'加入对比' }}</el-dropdown-item>
                    <el-dropdown-item v-if="canScan&&flight.status==='done'" :disabled="!!scanId" @click="scanFlight(flight)">扫描病虫害</el-dropdown-item>
                  </el-dropdown-menu></template>
                </el-dropdown>
              </div>
              <p :title="flight.droneName||flight.droneSn">{{ flight.fieldName }} · {{ statuses[flight.status] }}
                <small v-if="flight.droneAccessMode==='simulated'">模拟</small>
                <small v-if="comparison.some(row=>row.id===flight.id)">已选对比</small>
              </p>
              <p v-if="scanError && failedScanId === flight.id" class="monitor-error" role="alert">{{ scanError }}</p>
            </li>
          </ol>
          <div v-if="!(view==='tasks'?tasks:flights).length" class="workbench-empty mission-empty">
            <span class="mission-empty-icon"><MapLocation aria-hidden="true" /></span>
            <strong>{{ view==='tasks'?'暂无巡田任务':'暂无飞行记录' }}</strong>
            <p>{{ view==='tasks'?'创建任务，规划地块巡田航线。':ndviOnly?'已生成 NDVI 的航次会显示在这里。':'完成一次巡田飞行后，可在这里查看影像与长势。' }}</p>
            <el-button v-if="canEditIot" class="bp-page-action" :icon="Plus" @click="startDraft()">新建巡田任务</el-button>
          </div>
          <el-pagination v-if="total>12" v-model:current-page="page" :page-size="12" :total="total" layout="prev,pager,next" small />
        </template>
      </aside>
      <div class="mission-stage">
      <section class="mission-main">
        <PatrolMissionMap :geometry="field?.geometry" :points="points" :flight="chosenFlight" :ndvi="ndvi" @waypoint="addWaypoint" />
        <div class="mission-map-toolbar"><MapLocation />{{ field?.name??'卫星底图' }}
          <span v-if="points.length" class="way-count"><Aim />{{ points.length }} 个航点</span>
          <span class="toolbar-spacer" aria-hidden="true" />
          <el-button v-if="chosenFlight?.ndviTileUrl" size="small" @click="ndvi=!ndvi">{{ ndvi?'隐藏 NDVI':'显示 NDVI' }}</el-button>
          <el-button size="small" @click="compareFlight">两期对比 {{ comparison.length }}/2</el-button>
          <el-button v-if="comparison.length" size="small" link @click="comparison=[]">清空</el-button>
        </div>
        <el-drawer v-model="compareOpen" append-to-body title="NDVI 前后对比" size="min(450px,94vw)">
          <template v-if="comparison.length===2">
            <h3>{{ comparison[0].fieldName }}</h3>
            <p v-for="(item,i) in comparison" :key="item.id">{{ i?'后':'前' }} · {{ formatTime(item.endTime??item.createdAt) }} · {{ item.taskName }}</p>
            <section v-for="[key,label] in comparisonFields" :key="key" class="compare-grade">
              <strong>{{ label }}</strong><span>{{ compareValue(comparison[0],key) }} → {{ compareValue(comparison[1],key) }}</span>
              <b>{{ delta(key) }}</b>
            </section>
            <el-button @click="comparison=[]">清空对比</el-button>
          </template>
        </el-drawer>
        <div v-if="chosenFlight" class="mission-flight-summary" :data-tone="stats?.red_pct>=15?'warn':'normal'">
          <div class="workbench-section-head"><h2>{{ !Number.isFinite(stats?.red_pct)?chosenFlight.taskName:stats.red_pct>=15?'局部长势偏弱 · 胁迫区 '+ndviValue(stats.red_pct,1,'%'):'长势总体良好 · NDVI '+ndviValue(stats.mean,2) }}</h2><span class="flight-tag">{{ statuses[chosenFlight.status] }}</span></div>

          <p v-if="chosenFlight.errorMessage" class="monitor-muted">{{ chosenFlight.errorMessage }}</p>
          <template v-if="Number.isFinite(stats?.red_pct)">
            <div class="grade-bar"><i v-for="[key,,color] in grades" :key="key" :style="{background:color,width:stats[key]+'%'}"/></div>
            <div class="grade-labels">
              <span v-for="[key,label,color] in grades" :key="key"><i :style="{background:color}"></i>{{ label }} {{ ndviValue(stats[key],1,'%') }}</span>
            </div>
          </template>
          <div class="grade-links">
            <a v-if="prescription" class="flight-primary" :href="operationsLink(chosenFlight.fieldId,{tab:'studio',prescriptionId:prescription.id})">🤖 管家已备好补肥预案 · 查看处方 →</a>
            <a v-else-if="stats?.red_pct>=15&&fertilizerLink(chosenFlight)" class="flight-primary" :href="fertilizerLink(chosenFlight)">生成变量施肥处方 →</a>
            <el-button v-else-if="Number.isFinite(stats?.red_pct)" class="flight-primary" @click="analyzeStress">AI 解读长势</el-button>
            <a :href="'#/fields?fieldId='+chosenFlight.fieldId">农田一张图</a>
            <a :href="'#/patrol/overview?fieldId='+chosenFlight.fieldId+'&preset=7d&metric=soil_moisture_vwc_pct'">近 7 天墒情</a>
            <el-button v-if="canEditIot&&Number.isFinite(stats?.red_pct)" link @click="recordStress">记入农事</el-button>
            <input ref="file" hidden type="file" accept=".tif,.tiff" aria-label="选择多光谱影像" @change="upload">
            <el-button v-if="canEditIot&&!simulated&&['flying','processing','failed'].includes(chosenFlight.status)" :loading="uploadingImage" @click="file.click()" link>上传多光谱</el-button>
          </div>
        </div>
      </section>
      </div>
    </div>
    <LegacyPatrolBindings v-if="isIotAdmin&&reviewing" :open="reviewing" :field-id="filter"
      @close="reviewing=false" @mapped="refresh" />
    <QuickFarmEvent v-if="stressEventOpen&&chosenFlight" v-model="stressEventOpen" :field-id="chosenFlight.fieldId"
      :field-name="field?.name" :area-mu="field?.areaMu==null?undefined:Number(field.areaMu)" :defaults="stressEventDefaults" />
  </main>
</template>
<style scoped>
.mission-heading{display:flex;align-items:center;gap:12px;flex-wrap:wrap}
.mission-layout{grid-template-columns:288px minmax(0,1fr);gap:14px;min-height:max(620px,calc(100dvh - 196px))}
.mission-stage,.mission-sidebar{border-radius:18px}
.mission-main{border:1px solid #e2ece6;border-radius:18px}
.mission-sidebar{min-width:0;max-height:max(620px,calc(100dvh - 196px));padding:12px;scrollbar-width:thin}
.mission-sidebar .workbench-tabs{width:100%}
.workbench-tabs button{flex:1;justify-content:center}
.mission-timeline{grid-template-columns:minmax(0,1fr);gap:7px;margin-top:8px}
.mission-timeline .flight-item{cursor:pointer;border:0;padding:9px 11px;transition:background .18s,box-shadow .18s}
.flight-item:hover{background:#eef6f1}
.flight-item.is-selected{box-shadow:inset 4px 0 #155e42;background:#e6f4ec}
.flight-item b,.flight-item small{border-radius:999px;background:#d8efdf;color:#155e42;padding:3px 7px;font-size:13px}
.flight-item small{font-size:11px;color:#55695f;background:#ffffffaa}
.flight-item p,.flight-item .mission-title{white-space:nowrap;text-overflow:ellipsis;overflow:hidden;margin:0;font-size:13px}
.flight-item .mission-title{font-size:14px;min-height:30px}
.mission-main .mission-map-toolbar,.mission-main .mission-flight-summary{
  background:rgba(255,255,255,.92);backdrop-filter:blur(10px);border:1px solid #ffffffa8;
  color:#143326;box-shadow:0 6px 24px #102b2226;z-index:2
}
.mission-map-toolbar{width:auto;font-size:14px;font-weight:650;gap:7px}
.mission-map-toolbar .el-button{margin:0;border-radius:9px}
.way-count{font-weight:400;color:#547061}
.toolbar-spacer{flex:1}
.mission-flight-summary{width:auto;left:14px;right:14px;bottom:42px;padding:13px 16px;border-radius:16px}
.mission-flight-summary .workbench-section-head{display:flex;justify-content:space-between}
.grade-bar{display:flex;height:8px;overflow:hidden;border-radius:8px;margin:10px 0 6px}
.grade-labels{justify-content:start;gap:14px;color:#465e52}
.grade-links{justify-content:flex-start;gap:8px 16px}
.grade-links :is(a,.el-button){font-size:13px;text-decoration:none;color:#255b44}
.grade-links .flight-primary{display:inline-flex;align-items:center;padding:9px 14px;border:0;border-radius:999px;background:#155e42;color:white;font-weight:650;margin-right:auto}
.grade-links a:hover{text-decoration:underline}
.mission-main :deep(.mini-map-tools){right:8px;top:82px}
.mission-main :deep(.mission-ndvi-key){bottom:auto;top:78px;max-width:calc(100% - 74px)}
.mission-main :deep(.mission-map-error){bottom:auto;top:42%;z-index:3}
@media(max-width:1150px){
  .mission-main :deep(.mission-ndvi-key){top:112px}
}
@media(max-width:960px){
  .mission-layout{grid-template-columns:minmax(0,1fr);min-height:0}
  .mission-sidebar:not(:has(.dialog-form)){max-height:255px}
  .mission-stage{min-height:600px}
  .mission-map-toolbar{font-size:13px;gap:5px;padding:7px}
  .mission-flight-summary{padding:12px;left:9px;right:9px}
  .grade-labels,.grade-links{gap:8px}
  .grade-labels{font-size:11px}
  .mission-main :deep(.mission-ndvi-key){top:130px}
  .mission-main :deep(.mission-ndvi-grades){font-size:10px}
  .mission-map-toolbar{right:58px}
  .mission-map-toolbar .el-button{padding-inline:6px}
  .mission-stage{min-height:620px}
  .iot-actions{gap:6px;flex-wrap:wrap}
  .iot-actions .el-button{margin:0;padding-inline:9px}
}
</style>
