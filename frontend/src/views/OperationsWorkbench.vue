<script setup>
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ArrowDown, ArrowRight, Close, Connection, CopyDocument, Delete, Download, Grid, MagicStick, Plus, Printer, Warning } from '@element-plus/icons-vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessage, ElMessageBox, ElProgress } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { useScenarioStore } from '../stores/scenario'
import { useStompClient } from '../composables/useStompClient'
import PrescriptionCreateDrawer from '../components/PrescriptionCreateDrawer.vue'
import PrescriptionPrintSheet from '../components/PrescriptionPrintSheet.vue'
import OperationsLedgerPanel from '../components/OperationsLedgerPanel.vue'
import IrrigationControlPanel from '../components/IrrigationControlPanel.vue'
import {
  cancelPrescription, completePrescription, confirmPrescription, copyPrescription, dateTime, deletePrescription,
  createDemoPrescriptionDevice,
  downloadPrescription, errorMessage, getPrescription, getPrescriptionContext, levels, levelNames, listPrescriptions, number,
  palettes, previewSummary, rateFields, resetPrescription, savePrescription, statuses, zoneGroups,
} from '../api/prescriptions'
import { displayActor } from '../api/irrigation'
import '../styles/prescription-studio.css'

const PrescriptionMapCanvas = defineAsyncComponent(() => import('../components/PrescriptionMapCanvas.vue'))
const props = defineProps({ route:String, fieldId:Number, fieldChoices:{type:Array,default:()=>[]} })
const emit = defineEmits(['copilot','update:field-id'])
const auth = useAuthStore()
const scenarios = useScenarioStore()
const writable = computed(()=>!auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
const admin = computed(()=>!auth.enabled || auth.user?.role==='ADMIN')
const params = computed(()=>new URLSearchParams(props.route?.split('?')[1]))
const numeric = name => { const value=params.value.get(name); return value && /^\d+$/.test(value) ? Number(value) : undefined }
const activeTab = computed(() => {
  const tab = params.value.get('tab')
  if (['irrigation','ledger','studio'].includes(tab)) return tab
  if (!params.value.has('tab') && ['prescriptionId','create','flightId','mapType'].some(key=>params.value.has(key))) return 'studio'
  return 'irrigation'
})
const fieldId = computed(()=>props.fieldId)
watch([fieldId, () => props.fieldChoices.length], ([id,count])=>{
  if (!id && count===1) emit('update:field-id',props.fieldChoices[0].id)
},{immediate:true})
const currentId = computed(()=>activeTab.value==='studio' ? numeric('prescriptionId') : undefined)
const fromPrescriptionId = computed(()=>numeric('fromPrescriptionId'))
const ledgerPanel = ref(null)
const irrigationPanel = ref(null)
const createOpen=ref(false), printOpen=ref(false), completeOpen=ref(false)
const createInitial=ref(null), context=shallowRef(null), record=shallowRef(null), zones=shallowRef(null)
const list=shallowRef([]), listPage=ref(0), listTotal=ref(0), listBusy=ref(false), loading=ref(false), error=ref(''), contextError=ref('')
const revision=ref(0), busy=ref(''), progress=ref(0)
const decision=ref('formula'), highlighted=ref(), selected=ref(), undoStack=shallowRef([])
const executionMode=ref('mqtt_device'), deviceId=ref(), acknowledged=ref(false), overrideOpen=ref(false), override=ref('')
const completion=ref({ actualAmount:undefined, operator:'', remark:'', writeFarmEvent:true })
const fieldName = computed(()=>context.value?.field?.id===record.value?.fieldId ? context.value?.field?.name :
  props.fieldChoices.find(f=>f.id===record.value?.fieldId)?.name || (record.value ? '地块 #'+record.value.fieldId : ''))
const editable=computed(()=>writable.value && record.value?.status==='draft')
const dirty=computed(()=>Boolean(record.value && zones.value!==record.value.zones))
const spray=computed(()=>record.value?.mapType==='spray')
const groups=computed(()=>record.value ? zoneGroups(zones.value,record.value.mapType):[])
const printGroups=computed(()=>record.value ? zoneGroups(record.value.zones,record.value.mapType):[])
const summary=computed(()=>record.value ? (dirty.value ? previewSummary(record.value,groups.value) : record.value.summary || {}) : {})
const activeGroups=computed(()=>groups.value.filter(group=>group.area>0))
const inactiveGroupCount=computed(()=>groups.value.length-activeGroups.value.length)
const hasSavings=computed(()=>activeGroups.value.length>1 && summary.value.saving_pct>0)
const colors=computed(()=>palettes[record.value?.mapType || 'fertilize'])
const zonedArea=computed(()=>activeGroups.value.reduce((total,group)=>total+group.area,0))
const areaMix=computed(()=>activeGroups.value.map(group=>({
  ...group, label:levelNames[record.value.mapType][group.level], color:colors.value[levels.indexOf(group.level)],
  share:100*group.area/zonedArea.value,
})))
const totalNutrients=computed(()=>['n','p2o5','k2o','cao'].every(key=>Number.isFinite(summary.value['total_'+key+'_kg']))
  ? ['n','p2o5','k2o','cao'].reduce((sum,key)=>sum+summary.value['total_'+key+'_kg'],0) : undefined)
const doseUnit=computed(()=>summary.value.dose_unit?.split('/')[0])
const selectedZone=computed(()=>zones.value?.features.find(f=>f.properties.zone_id===selected.value)?.properties)
const doseText = value => {
  const asKg = doseUnit.value === 'g' && value >= 1000
  const unit = asKg ? 'kg' : doseUnit.value
  return value == null ? '—' : [number(asKg ? value/1000 : value, 2), unit].filter(Boolean).join(' ')
}
const guards=computed(()=>record.value?.guardrails || [])
const blockers=computed(()=>guards.value.filter(g=>g.level==='block'))
const reminders=computed(()=>guards.value.filter(g=>g.level!=='block'))
const hasRotation=computed(()=>reminders.value.some(g=>g.rotationAlternatives?.length))
const hasOnlineDevice=computed(()=>devices.value.some(device=>device.online))
const hasWarn=computed(()=>guards.value.some(g=>g.level==='warn'))
const hasBlock=computed(()=>blockers.value.length>0)
const safety=computed(()=>hasBlock.value?['block','存在阻断']:hasWarn.value?['warn','有提醒']:['ok','安全通过'])
const capability=computed(()=>spray.value?'prescription_spray':'prescription_fertilize')
const devices=computed(()=>(context.value?.devices || []).filter(d=>d.capabilities?.[capability.value]))
const eligibleDevice=computed(()=>devices.value.some(d=>d.id===deviceId.value && d.online))
watch(decision, view => {
  if(view==='execute' && editable.value && !hasOnlineDevice.value) executionMode.value='offline_export'
})
const readyToConfirm=computed(()=>editable.value && (!hasWarn.value || acknowledged.value)
  && (!hasBlock.value || (admin.value && overrideOpen.value && override.value.trim())) && (executionMode.value!=='mqtt_device' || eligibleDevice.value))
const showExecutionProgress=computed(()=>['confirmed','executing','executed'].includes(record.value?.status))
const canCompleteManually=computed(()=>writable.value && record.value?.status==='confirmed' && ['manual_record','offline_export'].includes(record.value.executionMode))
const modes=[['mqtt_device','在线农机下发','接收设备进度回执',Connection],
  ['offline_export','导出给农机','下载导入农机',Download],['manual_record','打印人工执行','打印纸质施工单',Printer]]
const reviewLink=computed(()=>record.value?'#/pest?fieldId='+record.value.fieldId:'#/pest')
const farmlandLink=computed(()=>record.value?'#/fields?fieldId='+record.value.fieldId:'#/fields')

function updateRoute(values) {
  const next=new URLSearchParams(window.location.hash.split('?')[1])
  for(const [key,value] of Object.entries(values)) {
    if(value===undefined || value===null || value==='') next.delete(key)
    else next.set(key,String(value))
  }
  const full='#/operations'+(next.size?'?'+next:'')
  if(window.location.hash!==full) window.location.hash=full
}
async function selectTab(tab) {
  if (activeTab.value==='studio' && tab!=='studio' && !await discard()) return
  updateRoute({
    tab: tab === 'irrigation' ? undefined : tab,
    ...(tab==='studio' ? {} : {prescriptionId:undefined,create:undefined,flightId:undefined,mapType:undefined,targetPestCode:undefined}),
    ...(tab==='irrigation' ? {} : {fromPrescriptionId:undefined}),
  })
}
async function discard() {
  if (!dirty.value) return true
  try { await ElMessageBox.confirm('切换后将放弃尚未保存的分区修改。','放弃未保存修改？',{type:'warning',confirmButtonText:'放弃修改',cancelButtonText:'继续编辑'});return true }
  catch { return false }
}
async function selectRecord(id) {
  if (id===currentId.value || !await discard()) return
  updateRoute({prescriptionId:id})
}
async function sendToIrrigation() {
  if (!record.value || spray.value) return
  if (dirty.value && !await discard()) return
  updateRoute({ fieldId: record.value.fieldId, tab: 'irrigation', prescriptionId: undefined, fromPrescriptionId: record.value.id })
}
async function openFromLedger(row) {
  if (row.mapType === 'irrigation') {
    if (!await discard()) return
    emit('update:field-id', row.fieldId)
    updateRoute({ fieldId:row.fieldId,tab:'irrigation',prescriptionId:undefined,fromPrescriptionId:undefined,create:undefined })
    return
  }
  if (row.id!==currentId.value && !await discard()) return
  emit('update:field-id',row.fieldId)
  updateRoute({fieldId:row.fieldId,tab:'studio',prescriptionId:row.id,fromPrescriptionId:undefined,create:undefined})
}
function openCreator(fromRoute=false) {
  if (!writable.value) return
  createInitial.value={fieldId:fieldId.value,flightId:fromRoute?numeric('flightId'):undefined,
    includeSimulated:fromRoute && params.value.get('includeSimulated')==='1',
    mapType:fromRoute?params.value.get('mapType'):undefined,targetPestCode:fromRoute?params.value.get('targetPestCode'):undefined}
  createOpen.value=true
}
watch([()=>params.value.get('create'),writable,activeTab],([value,canWrite,tab])=>{
  if (canWrite && tab==='studio' && ['1','true'].includes(value)) openCreator(true)
},{immediate:true})
watch(createOpen,open=>{if(!open && params.value.has('create')) updateRoute({create:undefined,includeSimulated:undefined})})
function applyRecord(row) {
  const changed=row.id!==record.value?.id
  record.value=row
  zones.value=row.zones
  progress.value=row.executionProgress || 0
  undoStack.value=[]
  if(changed){ selected.value=undefined;highlighted.value=undefined;decision.value='formula';acknowledged.value=false;overrideOpen.value=false;override.value='';deviceId.value=undefined }
  if(changed || row.status!=='draft') executionMode.value=row.executionMode || 'mqtt_device'
}

const agentListRevision = ref(0)
watch([fieldId,revision,()=>scenarios.revision,agentListRevision],async ([field,refresh],[previousField,previousRefresh],cleanup)=>{
  if (field!==previousField || refresh!==previousRefresh) {
    listPage.value=0
    list.value=[]
    listTotal.value=0
    context.value=null
  }
  contextError.value=''
  error.value=''
  if (!field) { listBusy.value=false; return }
  const ctl=new AbortController();cleanup(()=>ctl.abort())
  listBusy.value=true
  const identity=field
  await Promise.all([
    getPrescriptionContext(identity,ctl.signal).then(value=>{if(!ctl.signal.aborted) context.value=value})
      .catch(async cause=>{if(!ctl.signal.aborted) contextError.value=await errorMessage(cause)}),
    listPrescriptions({fieldId:identity,size:30},ctl.signal).then(page=>{
      if(ctl.signal.aborted)return
      list.value=page.content;listTotal.value=page.totalElements
      if (!currentId.value && page.content.length && activeTab.value==='studio')
        updateRoute({fieldId:identity,prescriptionId:page.content[0].id})
    }).catch(async cause=>{if(!ctl.signal.aborted) error.value=await errorMessage(cause)})
      .finally(()=>{if(!ctl.signal.aborted)listBusy.value=false}),
  ])
},{immediate:true})
watch([currentId,revision],async ([id],_,cleanup)=>{
  if(!id){record.value=null;zones.value=null;loading.value=false;return}
  const ctl=new AbortController();cleanup(()=>ctl.abort())
  loading.value=true;error.value=''
  try {
    const row=await getPrescription(id,ctl.signal)
    if(ctl.signal.aborted)return
    if(row.fieldId!==fieldId.value){ emit('update:field-id',row.fieldId);updateRoute({fieldId:row.fieldId}) }
    applyRecord(row)
  } catch(cause){
    if(!ctl.signal.aborted){record.value=null;zones.value=null;error.value=await errorMessage(cause)}
  } finally {if(!ctl.signal.aborted)loading.value=false}
},{immediate:true})
watch(activeTab,value=>{
  if(value==='studio' && !currentId.value && list.value.length) updateRoute({fieldId:fieldId.value,prescriptionId:list.value[0].id})
})
const historyLabel = row => row.title?.trim() ||
  (props.fieldChoices.find(field => field.id === row.fieldId)?.name ?? '地块 #' + row.fieldId)
    + ' · 变量' + (row.mapType === 'spray' ? '施药' : '施肥') + ' (#' + row.id + ')'
const historyOptions=computed(()=>record.value && !list.value.some(row=>row.id===record.value.id) ? [record.value,...list.value] : list.value)
async function loadMore() {
  if(listBusy.value || list.value.length>=listTotal.value)return
  const field=fieldId.value, page=listPage.value+1
  listBusy.value=true
  try {
    const result=await listPrescriptions({fieldId:field,page,size:30})
    if(field===fieldId.value){list.value=[...list.value,...result.content];listPage.value=page}
  } catch(cause){ElMessage.error(await errorMessage(cause))}
  finally{listBusy.value=false}
}
function created(row) {
  if (row.fieldId!==fieldId.value) emit('update:field-id',row.fieldId)
  applyRecord(row)
  updateRoute({fieldId:row.fieldId,tab:'studio',prescriptionId:row.id,fromPrescriptionId:undefined,mapType:undefined,targetPestCode:undefined,includeSimulated:undefined,flightId:undefined,create:undefined})
  revision.value++
  ElMessage.success('处方草稿已生成')
}
function selectZone(id){ selected.value=id }
function toggleOverride(){
  overrideOpen.value=!overrideOpen.value
  if(!overrideOpen.value) override.value=''
}
function remember() { undoStack.value=[...undoStack.value.slice(-19),zones.value] }
function undo() {
  if(!editable.value || busy.value || !undoStack.value.length)return
  zones.value=undoStack.value.at(-1)
  undoStack.value=undoStack.value.slice(0,-1)
}
function alter(match, edit, rememberChange=true) {
  if(!editable.value || busy.value || !zones.value?.features)return
  let changed=false
  const features=zones.value.features.map(f=>{
    if(!match(f.properties))return f
    const p=edit(f.properties)
    if(p===f.properties || Object.keys(p).every(k=>p[k]===f.properties[k]))return f
    changed=true
    return {...f,properties:p}
  })
  if(changed){if(rememberChange)remember();zones.value={...zones.value,features}}
}
const recommendedZones=computed(()=>new Map((record.value?.originalZones?.features || record.value?.zones?.features || []).map(f=>[f.properties.zone_id,f.properties])))
const fertilizeReference=computed(()=>[...recommendedZones.value.values()].find(x=>x.rate_level==='medium') ||
  [...recommendedZones.value.values()].find(x=>x.rate_level!=='skip'))
const rates={skip:0,low:0.4,medium:0.85,high:1.15}
const rounding = value => Math.round(value*1000)/1000
function setLevel(p,level) {
  if(level===p.rate_level)return p
  const next={...p,rate_level:level}
  if(spray.value){
    const base=summary.value.recommendedChemical?.base_dose_per_mu ?? (rates[p.rate_level] ? p.dose_per_mu/rates[p.rate_level] : 0)
    next.dose_per_mu=rounding(base*rates[level])
    const usualWater=record.value.applicatorMode==='drone'?2:30
    next.water_l_per_mu=level==='skip'?0:p.water_l_per_mu || record.value.waterVolumeLPerMu || usualWater
  }else{
    const original=recommendedZones.value.get(p.zone_id)
    const base=original?.rate_level!=='skip' && original ? original : fertilizeReference.value
    for(const [key] of rateFields.fertilize){
      const nutrient=base?.[key]
      next[key]=level==='skip' || (key==='amount_n' && original?.advisory) ? 0 :
        Number.isFinite(nutrient) ? rounding(nutrient*rates[level]/rates[base.rate_level]) : p[key]
    }
  }
  return next
}
let firstBrush=true
function paint(ids,level){
  const before=zones.value, subset=new Set(ids)
  alter(p=>subset.has(p.zone_id),p=>setLevel(p,level),firstBrush)
  if(before!==zones.value)firstBrush=false
}
function boundary(action){alter(p=>p.is_boundary,p=>setLevel(p,action==='skip'?'skip':levels[Math.max(0,levels.indexOf(p.rate_level)-1)]))}
function multiply(factor){
  if(factor===1)return
  const keys=spray.value?['dose_per_mu']:rateFields.fertilize.map(([key])=>key)
  alter(p=>p.rate_level!=='skip',p=>({...p,...Object.fromEntries(keys.map(key=>[key,rounding(p[key]*factor)]))}))
}
function exact(key,value){
  if(!Number.isFinite(value))return
  alter(p=>p.zone_id===selected.value,p=>({...p,[key]:rounding(value)}))
}
function batch(){
  const zone=selectedZone.value
  if(!zone)return
  const values=Object.fromEntries(rateFields[record.value.mapType].map(([key])=>[key,zone[key]]))
  alter(p=>p.rate_level===zone.rate_level && p.zone_id!==zone.zone_id,p=>({...p,...values}))
}
function toggleLevel(level){highlighted.value=highlighted.value===level?undefined:level}
function groupRate(group, key){
  if(!group.area) return null
  const val = group.sums[key] / group.area
  return Number.isFinite(val) ? val : null
}
async function action(key, task, message) {
  if(busy.value)return
  busy.value=key
  try {const result=await task();if(message)ElMessage.success(message);return result}
  catch(cause){ElMessage.error(await errorMessage(cause))}
  finally{busy.value=''}
}
function updateRow(row) {
  if(!row || record.value?.id!==row.id)return
  applyRecord(row)
  list.value=list.value.map(item=>item.id===row.id?{...item,status:row.status,summary:row.summary}:item)
}
async function save(){if(editable.value && dirty.value)updateRow(await action('save',()=>savePrescription(record.value.id,{zones:zones.value}),'修改已保存并重算'))}
async function reset(){
  if(!editable.value || !record.value.originalZones)return
  try{await ElMessageBox.confirm('分区将恢复为首次生成的推荐用量，并重新计算全田用量。','恢复推荐用量',{type:'warning'})}catch{return}
  updateRow(await action('reset',()=>resetPrescription(record.value.id),'已恢复算法推荐'))
}
async function duplicate(){
  if(!writable.value || !await discard())return
  const row=await action('duplicate',()=>copyPrescription(record.value.id))
  if(row) created(row)
}
async function remove(){
  if(!record.value || !writable.value)return
  try{await ElMessageBox.confirm('删除后无法恢复。','删除处方草稿？',{type:'warning',confirmButtonText:'删除',cancelButtonText:'保留'})}catch{return}
  const success=await action('delete',async()=>{await deletePrescription(record.value.id);return true},'处方已删除')
  if(success){updateRoute({prescriptionId:undefined});revision.value++}
}
async function createDemoDevice(){
  const {id,fieldId,mapType}=record.value
  await action('demo',async ()=>{
    const device=await createDemoPrescriptionDevice({fieldId,mapType})
    const updated=await getPrescriptionContext(fieldId)
    if(record.value?.id!==id)return
    context.value=updated
    deviceId.value=device.id
    executionMode.value='mqtt_device'
    if(eligibleDevice.value) ElMessage.success('已选中在线模拟农机')
    else ElMessage.warning('设备暂未上线，请刷新台账')
  })
}
async function confirm(){
  if(!readyToConfirm.value)return
  if(dirty.value){
    const id=record.value.id
    const previous=JSON.stringify(guards.value)
    await save()
    if(record.value?.id!==id || dirty.value)return
    if(previous!==JSON.stringify(guards.value) && (hasWarn.value || hasBlock.value)){
      acknowledged.value=false
      overrideOpen.value=false
      override.value=''
      ElMessage.warning('重算后安全提示有变化，请重新核对后确认')
      return
    }
    if(!readyToConfirm.value)return
  }
  const row=await action('confirm',()=>confirmPrescription(record.value.id,{
    executionMode:executionMode.value,deviceId:executionMode.value==='mqtt_device'?deviceId.value:undefined,
    acknowledgeWarnings:acknowledged.value,overrideBlockReason:hasBlock.value && overrideOpen.value ? override.value.trim() : undefined,
  }),'已确认处方')
  updateRow(row)
}
async function cancelWork(){
  try{await ElMessageBox.confirm('取消后该处方将退出当前执行流程。','取消处方？',{type:'warning'})}catch{return}
  updateRow(await action('cancel',()=>cancelPrescription(record.value.id),'已取消处方'))
}
function openComplete(){
  completion.value={actualAmount:undefined,operator:auth.user?.username || '',remark:'',writeFarmEvent:true}
  completeOpen.value=true
}
async function complete(){
  const row=await action('complete',()=>completePrescription(record.value.id,completion.value),'处方已完工')
  if(row){updateRow(row);completeOpen.value=false}
}
function download(format){
  if(dirty.value){ElMessage.warning('请先保存修改再导出');return}
  action('export',()=>downloadPrescription(record.value.id,format))
}
function openPrint(){
  if(dirty.value){ElMessage.warning('请先保存修改再打印');return}
  printOpen.value=true
}
function copilotPrompt(){
  if (activeTab.value === 'irrigation') return irrigationPanel.value?.copilotPrompt?.() || ''
  if(!record.value || activeTab.value!=='studio')return ''
  const row=record.value, s=summary.value
  const amounts=spray.value
    ? '总药量 '+number(s.total_dose)+' '+(doseUnit.value || '')+'，总兑水 '+number(s.total_water_l)+' L'
    : '纯养分合计 '+number(totalNutrients.value)+' kg，钙 '+number(s.total_cao_kg)+' kg CaO'
  return '请审核花生变量'+(spray.value?'施药':'施肥')+'处方。地块：'+fieldName.value+'；生育期：'+(row.growthStage || '未记录')+
    '；'+amounts+'；预计节省 '+number(s.saving_pct)+'%；护栏：'+(guards.value.map(g=>'['+g.level+'] '+g.message).join('；') || '未记录')+
    '。请先给出可下发、需调整或暂缓的审核结论，再核对用量、天气窗口和漂移风险，列出具体修改、现场复核与后续处置步骤。演示数据仅供演练，保留全部安全限制。'
}
function reviewCopilot(){
  emit('copilot',{field:context.value?.field,fieldId:record.value.fieldId,prompt:copilotPrompt()})
}
function irrigationCopilot(){
  const prompt = irrigationPanel.value?.copilotPrompt?.()
  emit('copilot', {
    field: props.fieldChoices.find(f => f.id === fieldId.value),
    fieldId: fieldId.value,
    prompt: prompt || '请结合当前地块的生育期与墒情，给出花生滴灌和水肥一体执行建议。',
  })
}
function refreshAgentContext(action) {
  if (fieldId.value && action.fieldId !== fieldId.value) return
  if (!['IRRIGATION_TASK','PRESCRIPTION_DRAFT','FARM_EVENT_BATCH'].includes(action.actionType)) return
  ledgerPanel.value?.refreshAgentContext(action)
  irrigationPanel.value?.refreshTasks()
  if (action.actionType !== 'IRRIGATION_TASK') {
    listPage.value=0
    agentListRevision.value++
  }
}
defineExpose({copilotPrompt,canChangeField:discard,refreshAgentContext})
watch(()=>[record.value?.id,record.value?.fieldId,record.value?.status,record.value?.executionMode],([id,field,status,mode],_,cleanup)=>{
  if(!id || !field || mode!=='mqtt_device' || !['confirmed','executing'].includes(status))return
  let active=true
  const refresh=async()=>{
    try{
      const row=await getPrescription(id)
      if(active && record.value?.id===id){progress.value=Math.max(progress.value,row.executionProgress || 0);if(row.status!==record.value.status)updateRow(row)}
    }catch{/* 实时连接恢复后继续同步 */}
  }
  const socket=useStompClient(['/topic/field/'+field+'/status'],frame=>{
    let message
    try { message=JSON.parse(frame.body) } catch { return }
    if(message.prescriptionId!==id)return
    progress.value=Math.max(progress.value,message.executionProgress || 0)
    refresh()
  })
  socket.activate()
  const timer=setInterval(refresh,5000)
  cleanup(()=>{active=false;clearInterval(timer);socket.deactivate()})
})
function preventLoss(event){if(dirty.value){event.preventDefault();event.returnValue=''}}
onMounted(()=>window.addEventListener('beforeunload',preventLoss))
onBeforeUnmount(()=>window.removeEventListener('beforeunload',preventLoss))
</script>

<template>
  <main class="ps-workbench">
    <header class="bp-page-bar">
      <h1>精准作业</h1>
      <div class="iot-actions">
        <button v-if="record && fieldId && activeTab==='studio'" type="button" class="bp-page-action is-quiet" @click="reviewCopilot"><MagicStick aria-hidden="true" />AI 审处方</button>
        <button v-if="writable && record && fieldId && activeTab==='studio'" type="button" class="bp-page-action" :disabled="!!busy" @click="duplicate"><CopyDocument />复制为新草稿</button>
        <button v-if="writable && fieldId && activeTab==='studio'" type="button" class="bp-page-action is-primary" :disabled="!fieldChoices.length" @click="openCreator()"><Plus />新建处方图</button>
        <button v-if="activeTab==='irrigation' && fieldId" type="button" class="bp-page-action is-quiet" @click="irrigationCopilot"><MagicStick aria-hidden="true" />AI 水肥建议</button>
        <button v-if="writable && activeTab==='irrigation' && fieldId" type="button" class="bp-page-action is-quiet" @click="irrigationPanel?.openRegister()"><Plus aria-hidden="true" />登记水肥控制器</button>
      </div>
    </header>
    <div class="ps-workbench-nav">
        <nav class="ps-top-tabs" aria-label="精准作业视图">
          <button type="button" :aria-current="activeTab==='irrigation'?'page':undefined" @click="selectTab('irrigation')">水肥一体控制</button>
          <button type="button" :aria-current="activeTab==='ledger'?'page':undefined" @click="selectTab('ledger')">作业台账与效益</button>
          <button type="button" :aria-current="activeTab==='studio'?'page':undefined" @click="selectTab('studio')">变量处方工作室</button>
        </nav>
    </div>

    <Transition name="ps-fade" mode="out-in">
      <OperationsLedgerPanel ref="ledgerPanel" @copilot="emit('copilot',$event)" v-if="activeTab==='ledger'" key="ledger" :field-id="fieldId" :field-choices="fieldChoices" :can-create="writable && fieldChoices.length>0" :writable="writable"
        @open="openFromLedger" @start="tab => { selectTab(tab); if (tab === 'studio' && fieldId) openCreator() }" />
      <IrrigationControlPanel v-else-if="activeTab==='irrigation'" ref="irrigationPanel" key="irrigation"
        :field-id="fieldId" :field-choices="fieldChoices" :from-prescription-id="fromPrescriptionId"
        @update:field-id="emit('update:field-id', $event); updateRoute({ fieldId: $event, tab: 'irrigation' })"
        @consumed-prescription="updateRoute({ fromPrescriptionId: undefined })" @open-ledger="selectTab('ledger')" />
      <section v-else key="studio" class="ps-studio" aria-label="变量处方工作室">
        <div v-if="error" role="alert" class="ps-card ps-error ps-inline">{{ error }} <el-button text @click="revision++">重试</el-button></div>
        <div v-if="contextError" class="ps-card ps-inline ps-muted" role="status">地块图层与设备暂不可用 · {{ contextError }} <el-button text @click="revision++">重试</el-button></div>
        <div v-if="loading || (listBusy && !record)" class="ps-card ps-placeholder" role="status">正在读取处方图…</div>
        <div v-else-if="!record" class="ps-card ps-placeholder">
          <Grid /><h2>{{ fieldId?'此地块暂无处方':'选择作业地块' }}</h2>
          <p>{{ fieldId?'生成处方后即可查看分区用量和安全护栏。':'选择地块以查看处方和执行记录。' }}</p>
          <div v-if="!fieldId && fieldChoices.length" class="irr-field-pills">
            <el-button v-for="field in fieldChoices.slice(0,8)" :key="field.id" @click="emit('update:field-id', field.id); updateRoute({ fieldId:field.id })">{{ field.name }}</el-button>
          </div>
        </div>
        <template v-else>
          <div class="ps-card ps-summary-strip" aria-label="处方上下文">
            <h2>{{ record.title || '处方 #'+record.id }}</h2>
            <div class="ps-summary-status">
              <span class="ps-type-tag">{{ spray?'变量施药':'变量施肥' }}</span>
              <span class="ps-status" :data-status="record.status">{{ statuses[record.status] || record.status }}</span>
              <small class="ps-safety" :data-level="safety[0]">{{ safety[1] }}</small>
            </div>
            <el-select v-if="historyOptions.length" class="botanical-select ps-history-picker" :model-value="currentId" aria-label="历史处方" placeholder="历史处方" filterable :loading="listBusy" @change="selectRecord">
              <el-option v-for="row in historyOptions" :key="row.id" :value="row.id" :label="historyLabel(row)">
                <span class="ps-history-option"><span class="ps-status-dot" :data-status="row.status"></span><span>{{ historyLabel(row) }}</span>
                  <small class="ps-type-tag">{{ row.mapType==='spray'?'施药':'施肥' }}</small><small>{{ statuses[row.status] }}</small></span>
              </el-option>
              <template v-if="list.length<listTotal" #footer><el-button text :loading="listBusy" @click="loadMore">载入更多历史处方</el-button></template>
            </el-select>
          </div>
          <div class="ps-studio-grid">
            <PrescriptionMapCanvas :key="record.id" :record="record" :zones="zones" :context="context" :editable="editable" :dirty="dirty"
                :busy="!!busy" :can-undo="undoStack.length>0" :highlight="highlighted" :selected="selected" :progress="progress"
                @select="selectZone" @paint="paint" @brush-start="firstBrush=true" @boundary="boundary" @multiply="multiply"
                @undo="undo" @reset="reset" @save="save" @highlight="highlighted=$event" />
            <aside class="ps-card ps-decision" aria-label="处方决策工作栏">
              <Transition name="ps-fade">
                <section v-if="editable && selectedZone" class="ps-zone-editor" aria-label="分区用量微调">
                  <header>
                    <h3>分区 #{{ selectedZone.zone_id }} 微调</h3>
                    <button type="button" class="ps-icon-action" aria-label="关闭分区微调" @click="selectZone(undefined)"><Close aria-hidden="true" /></button>
                  </header>
                  <div class="ps-grid-diagnostic"><strong>#{{ selectedZone.zone_id }} · {{ number(selectedZone.area_mu,3) }} 亩</strong>
                    <span>NDVI {{ number(selectedZone.ndvi_mean,2) }} · {{ selectedZone.is_boundary?'地边网格':'内部网格' }}</span>
                    <p>{{ selectedZone.reason }}</p><p v-if="selectedZone.advisory" class="ps-review">{{ selectedZone.advisory }}</p></div>
                  <div class="ps-rate-buttons" role="group" aria-label="快捷档位">
                    <button v-for="(l,i) in levels" :key="l" type="button" :aria-pressed="selectedZone.rate_level===l" :disabled="!editable || !!busy"
                            @click="alter(p=>p.zone_id===selected,p=>setLevel(p,l))"><i :style="{background:colors[i]}"></i>{{ levelNames[record.mapType][l] }}</button>
                  </div>
                  <label v-for="[key,label] in rateFields[record.mapType]" :key="key" class="ps-step-field">
                    <span>{{ label }} <small>{{ key==='dose_per_mu'?selectedZone.dose_unit:key==='water_l_per_mu'?'L/亩':'kg/亩' }}</small></span>
                    <el-input-number :model-value="selectedZone[key]" :min="0" :step="0.1" :precision="2" :aria-label="label"
                                     :disabled="!editable || !!busy || selectedZone.rate_level==='skip'" @change="value=>exact(key,value)" />
                  </label>
                  <el-button v-if="editable" :disabled="!!busy || selectedZone.rate_level==='skip'" @click="batch">应用到全部同档位网格</el-button>
                </section>
              </Transition>
              <div class="ps-decision-tabs" role="group" aria-label="决策视图">
                <button v-for="[id,label] in [['formula','配料与护栏'],['execute','确认与执行']]" :key="id"
                        type="button" :aria-pressed="decision===id" @click="decision=id">{{ label }}</button>
              </div>
              <Transition name="ps-fade" mode="out-in">
                <section v-if="decision==='formula'" key="formula" class="ps-decision-body">
                  <section class="ps-effect-hero" :class="{ 'is-blocked': hasBlock }" aria-labelledby="ps-effect-title">
                    <h3 id="ps-effect-title">成效与安全结论</h3>
                    <div v-if="hasSavings" class="ps-effect-savings">
                      <strong>{{ spray ? '减药' : '节肥' }} <b>{{ number(summary.saving_pct) }}%</b></strong>
                      <span v-if="summary.estimated_saving_yuan>0">约省 ¥{{ number(summary.estimated_saving_yuan,0) }}</span>
                    </div>
                    <template v-else>
                      <strong class="ps-effect-uniform">{{ activeGroups.length<=1 ? '均匀处方' : '暂无变量节本' }} · 覆盖 {{ number(summary.total_area_mu ?? zonedArea,2) }} 亩</strong>
                      <p v-if="activeGroups.length<=1 && !record.flightId" class="ps-muted">关联无人机巡田 NDVI 后可自动变量节本</p>
                    </template>
                    <div v-if="hasBlock" class="ps-guard" data-level="block" role="alert">
                      <Warning aria-hidden="true" />
                      <div><strong>存在阻断</strong><ul><li v-for="(guard,i) in blockers" :key="i">
                        {{ guard.message }}
                        <small v-if="guard.rotationAlternatives?.length">备选轮换药剂：{{ guard.rotationAlternatives.map(a=>a.name).join('、') }}</small>
                      </li></ul></div>
                    </div>
                    <p v-else-if="!hasWarn" class="ps-safety" data-level="ok">安全通过</p>
                    <details v-if="reminders.length" class="ps-details ps-reminders" :data-level="hasWarn ? 'warn' : undefined">
                      <summary>{{ reminders.length }} 条农艺提醒{{ hasRotation ? '（含轮换建议）' : '' }}</summary>
                      <ul><li v-for="(guard,i) in reminders" :key="i">
                        <strong>{{ guard.level==='warn' ? '注意' : '通过' }}</strong> · {{ guard.message }}
                        <small v-if="guard.rotationAlternatives?.length">备选轮换药剂：{{ guard.rotationAlternatives.map(a=>a.name).join('、') }}</small>
                      </li></ul>
                    </details>
                  </section>
                  <section v-if="areaMix.length" class="ps-area-mix" aria-labelledby="ps-area-title">
                    <h3 id="ps-area-title">分区面积占比</h3>
                    <div class="ps-area-track" role="group" aria-label="按面积占比高亮地图档位">
                      <button v-for="g in areaMix" :key="g.level" type="button" :aria-pressed="highlighted===g.level"
                        :aria-label="`${g.label} ${number(g.share,1)}%`" :title="`${g.label} · ${number(g.area,2)} 亩`"
                        :style="{ flexBasis:g.share+'%', '--zone-color':g.color }" @click="toggleLevel(g.level)"></button>
                    </div>
                    <div class="ps-area-legend" role="group" aria-label="按档位高亮地图">
                      <button v-for="g in areaMix" :key="g.level" type="button" :aria-pressed="highlighted===g.level" @click="toggleLevel(g.level)">
                        <i :style="{background:g.color}" aria-hidden="true"></i>
                        {{ g.label }} <strong>{{ number(g.share,1) }}%</strong><small>{{ number(g.area,2) }} 亩</small>
                      </button>
                    </div>
                  </section>
                  <section class="ps-mix-card" aria-labelledby="ps-mix-title">
                    <h3 id="ps-mix-title">{{ spray?'配药与兑水':'每田配肥清单' }}</h3>
                    <template v-if="spray">
                      <p v-if="record.chemicalName"><strong>{{ record.chemicalName }}</strong></p>
                      <dl><div><dt>总药量</dt><dd>{{ doseText(summary.total_dose) }}</dd></div>
                        <div><dt>总兑水</dt><dd>{{ number(summary.total_water_l,2) }} L</dd></div>
                        <div><dt>每 {{ number(summary.tank_capacity_l,0) }} L 箱平均加药</dt><dd>{{ number(summary.dose_per_tank,2) }} {{ doseUnit }}</dd></div>
                        <div><dt>估算架次／箱数</dt><dd>{{ number(summary.tank_count,0) }}</dd></div></dl>
                    </template>
                    <dl v-else><div v-for="p in (summary.commercial_fertilizers ?? []).filter(item => item.total_kg > 0)" :key="p.name"><dt>{{ p.name }}</dt>
                      <dd>{{ number(p.total_kg,2) }} kg · {{ p.reference_bags }} 袋</dd></div></dl>
                    <p v-if="dirty" class="ps-muted">预览中 · 保存后重算</p>
                    <details class="ps-details ps-load-details">
                      <summary>查看各档位用量明细表（{{ activeGroups.length }} 个档位）</summary>
                      <div class="ps-table-scroll">
                        <p class="ps-load-unit">{{ spray ? `亩药量（${summary.dose_unit || 'mL/亩'}）· 亩兑水（L/亩）` : '各档位均值单位：kg/亩（纯养分）' }}</p>
                        <table class="ps-table ps-load-table">
                          <thead>
                            <tr>
                              <th scope="col">档位</th>
                              <th scope="col">面积（亩）</th>
                              <template v-if="spray"><th scope="col">亩药量</th><th scope="col">亩兑水</th></template>
                              <template v-else><th scope="col">氮 N</th><th scope="col">磷 P₂O₅</th><th scope="col">钾 K₂O</th><th scope="col">钙 CaO</th></template>
                            </tr>
                          </thead>
                          <tbody>
                            <tr v-for="g in areaMix" :key="g.level" :class="{chosen:highlighted===g.level}">
                              <td><button type="button" class="ps-text-button" :aria-pressed="highlighted===g.level" @click="toggleLevel(g.level)"><i :style="{background:g.color}" aria-hidden="true"></i>{{ g.label }}</button></td>
                              <td>{{ number(g.area,2) }}</td>
                              <td v-for="[key] in rateFields[record.mapType]" :key="key" :class="{'is-zero':!groupRate(g,key)}">
                                {{ groupRate(g,key) ? number(groupRate(g,key),2) : '—' }}
                              </td>
                            </tr>
                          </tbody>
                        </table>
                      </div>
                      <p v-if="inactiveGroupCount" class="ps-muted">其余 {{ inactiveGroupCount }} 个档位当前面积为 0</p>
                    </details>
                    <details v-if="summary.dataQualityNotes?.length" class="ps-details"><summary>数据质量</summary><p v-for="n in summary.dataQualityNotes" :key="n">{{ n }}</p></details>
                  </section>
                </section>
                <section v-else key="execute" class="ps-decision-body">
                  <div v-if="showExecutionProgress" class="ps-execution-progress">
                    <span>{{ statuses[record.status] }} · {{ record.status==='executed' ? 100 : progress }}%</span>
                    <el-progress :percentage="record.status==='executed' ? 100 : progress" :status="record.status==='executed'?'success':undefined" :show-text="false" />
                  </div>
                  <div v-if="record.status==='failed'" class="ps-guard" data-level="block" role="status">{{ record.failureReason || '设备报告执行失败' }}</div>
                  <div v-if="blockers.length" class="ps-guard" data-level="block" role="alert">
                    <Warning aria-hidden="true" />
                    <div><strong>存在阻断</strong><ul><li v-for="(guard,i) in blockers" :key="i">
                      {{ guard.message }}
                      <small v-if="guard.rotationAlternatives?.length">备选轮换药剂：{{ guard.rotationAlternatives.map(a=>a.name).join('、') }}</small>
                    </li></ul></div>
                  </div>
                  <div class="ps-execution-modes" role="group" aria-label="执行方式">
                    <button v-for="[id,label,hint,icon] in modes" :key="id" type="button" :disabled="!!busy" :aria-pressed="executionMode===id"
                            @click="executionMode=id"><component :is="icon" /><span><strong>{{ label }}</strong><small>{{ hint }}</small></span></button>
                  </div>
                  <p v-if="editable && !hasOnlineDevice && !spray" class="ps-muted">暂无在线撒施机，建议转入水肥一体机执行，也可离线导出。</p>
                  <template v-if="executionMode==='mqtt_device'">
                    <label v-if="editable && hasOnlineDevice" class="ps-control-label">地块执行设备
                      <el-select v-model="deviceId" aria-label="地块执行设备" placeholder="选择在线设备">
                        <el-option v-for="d in devices" :key="d.id" :value="d.id" :label="d.deviceName" :disabled="!d.online">
                          <span>{{ d.deviceName }} · {{ d.online?'在线':'离线' }}</span><span v-if="d.accessMode==='simulated'" class="ps-sim">模拟设备</span>
                        </el-option>
                      </el-select>
                    </label>
                    <div v-else-if="editable" class="ps-device-help">
                      <el-button type="primary" :loading="busy==='demo'" :disabled="!!busy" @click="createDemoDevice">一键创建模拟作业农机</el-button>
                      <span class="ps-muted">暂无匹配的在线农机</span>
                      <a class="ps-text-button" href="#/patrol/devices">去接入农机设备 <ArrowRight aria-hidden="true" /></a>
                    </div>
                    <p v-else-if="record.device" class="ps-inline">{{ record.device.deviceName }} <span v-if="record.device.accessMode==='simulated'" class="ps-sim">模拟设备</span></p>
                  </template>
                  <div v-if="editable && (hasWarn || hasBlock || dirty)" class="ps-review-actions">
                    <label v-if="hasWarn" class="ps-check"><input v-model="acknowledged" type="checkbox">已核对气象、农艺提醒与产品标签</label>
                    <template v-if="hasBlock && admin">
                      <button type="button" class="ps-text-button ps-override-toggle" :aria-expanded="overrideOpen" aria-controls="ps-override-reason" @click="toggleOverride">
                        管理员特批放行 <ArrowDown aria-hidden="true" />
                      </button>
                      <Transition name="ps-fade">
                        <label v-if="overrideOpen" id="ps-override-reason" class="ps-control-label">管理员特批理由
                          <el-input v-model="override" type="textarea" aria-label="管理员特批理由" :maxlength="2000" />
                        </label>
                      </Transition>
                    </template>
                    <p v-if="hasBlock && !admin" class="ps-review">须由管理员复核和特批。</p>
                    <p v-if="dirty" class="ps-review">确认时自动保存并重算，风险变化时需重新核对。</p>
                  </div>
                  <div class="ps-output-actions">
                    <el-button v-if="editable" type="primary" :loading="busy==='confirm'" :disabled="!readyToConfirm || !!busy" @click="confirm">
                      {{ executionMode==='mqtt_device' ? (dirty ? '保存修改并审核下发' : '审核并下发') : (dirty ? '保存并确认锁定' : '确认并锁定处方') }}
                    </el-button>
                    <template v-if="executionMode!=='manual_record'">
                      <el-button v-if="writable && !spray && ['draft','confirmed','executed'].includes(record.status)" plain :icon="Connection" :disabled="!!busy" @click="sendToIrrigation">转入水肥一体机执行</el-button>
                    </template>
                    <el-dropdown v-if="executionMode==='offline_export'" trigger="click" :disabled="!!busy || dirty || (editable && hasBlock)" @command="download">
                      <el-button :icon="Download" :disabled="!!busy || dirty || (editable && hasBlock)">下载农机处方文件 <ArrowDown aria-hidden="true" /></el-button>
                      <template #dropdown>
                        <el-dropdown-menu><el-dropdown-item command="shapefile">Shapefile ZIP</el-dropdown-item><el-dropdown-item command="geojson">GeoJSON</el-dropdown-item></el-dropdown-menu>
                      </template>
                    </el-dropdown>
                    <el-button v-else-if="executionMode==='manual_record'" :icon="Printer" :disabled="!!busy || dirty" @click="openPrint">打印 A4 施工单</el-button>
                    <el-button v-if="canCompleteManually && executionMode!=='mqtt_device'" type="primary" @click="openComplete">标记完工并写入农事台账</el-button>
                  </div>
                  <a v-if="record.status==='executed' && spray" class="ps-text-button" :href="reviewLink">7 天后复查防效 <ArrowRight /></a>
                  <a v-if="record.farmEventId" class="ps-text-button" :href="farmlandLink">查看农事记录 #{{ record.farmEventId }}</a>
                  <details v-if="record.executionLogs?.length" class="ps-details">
                    <summary>审计日志（{{ record.executionLogs.length }}）</summary>
                    <ol class="ps-audit"><li v-for="log in record.executionLogs" :key="log.id"><strong>{{ ({
                      created:'生成处方',zones_edited:'编辑网格',zones_reset:'恢复推荐',duplicated:'复制处方',confirmed:'确认',
                      command_sent:'指令已发送',accepted:'设备已接收',executing:'执行进度',executed:'完工',failed:'执行失败',cancelled:'取消',
                    })[log.eventType] || log.eventType }}</strong> · {{ dateTime(log.createdAt) }} · {{ displayActor(log.actor) }}
                      <span v-if="log.payload?.simulated" class="ps-sim">模拟执行</span><small v-if="log.payload?.overrideBlockReason">特批：{{ log.payload.overrideBlockReason }}</small>
                      <small v-if="Number.isFinite(log.payload?.progress)">进度 {{ log.payload.progress }}%</small></li></ol>
                  </details>
                  <div v-if="writable" class="ps-inline ps-retire-actions">
                    <el-button v-if="['draft','confirmed'].includes(record.status)" text :disabled="!!busy" @click="cancelWork">取消处方</el-button>
                    <el-button v-if="record.status==='draft' || (record.status==='cancelled' && !record.confirmedAt)" text type="danger" :icon="Delete" :disabled="!!busy" @click="remove">删除草稿</el-button>
                  </div>
                </section>
              </Transition>
            </aside>
          </div>
        </template>
      </section>
    </Transition>
    <PrescriptionCreateDrawer v-if="writable" v-model="createOpen" :fields="fieldChoices" :initial="createInitial" @created="created" />
    <PrescriptionPrintSheet v-model="printOpen" :record="record" :context="context" :groups="printGroups" :field-name="fieldName" />
    <el-dialog v-model="completeOpen" title="完工与农事回写" width="min(92vw, 580px)" align-center class="ps-dialog">
      <form class="ps-drawer-body" @submit.prevent="complete">
        <label class="ps-control-label">实际总用量（{{ spray?doseUnit:'kg' }}）<el-input-number v-model="completion.actualAmount" :min="0" :max="99999999.99" :precision="2" aria-label="实际总用量" /></label>
        <label class="ps-control-label">作业人<el-input v-model="completion.operator" :maxlength="50" aria-label="作业人" /></label>
        <label class="ps-control-label">完工备注<el-input v-model="completion.remark" :maxlength="4000" type="textarea" aria-label="完工备注" /></label>
        <label class="ps-check"><input v-model="completion.writeFarmEvent" type="checkbox">同时写入农事台账</label>
        <div class="ps-drawer-actions"><el-button @click="completeOpen=false">取消</el-button><el-button type="primary" native-type="submit" :loading="busy==='complete'">标记完工</el-button></div>
      </form>
    </el-dialog>
  </main>
</template>
