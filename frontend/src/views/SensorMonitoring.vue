<script setup>
import { decodeBlobError } from '../api/blobError'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useStompClient } from '../composables/useStompClient'
import { ElCheckbox, ElEmpty, ElMessage, ElSkeleton, ElTable, ElTableColumn, ElTag } from 'element-plus'
import { agronomyBand, hasFieldCapacity, soilMoistureStatus } from '../api/agronomy'
import { getField } from '../api/fields'
import { requestMessage } from '../api/patrol'
import { compareTelemetry, exportTelemetry, getMetricDefinitions, iotRole, latestTelemetry,
  telemetryTable } from '../api/iot'
import PatrolFieldSelect from '../components/PatrolFieldSelect.vue'
import TelemetryChart from '../components/TelemetryChart.vue'
import { formatMetricValue, telemetryGap } from '../composables/telemetryDisplay'

const props=defineProps({fieldId:Number, fieldChoices:Array, embedded:Boolean, route:String})
const droughtLine=ref(true), showRelativeFc=ref(true)
const moistureCode='soil_moisture_vwc_pct', soilTemperatureCode='soil_temp_c'
const url=new URLSearchParams(location.hash.split('?')[1])
let serial=url.get('serial'), linkedDevice=Number(url.get('deviceId'))
const ranges=[['1h','1 小时',1,'1m'],['6h','6 小时',6,'5m'],['24h','24 小时',24,'15m'],
  ['7d','7 天',168,'1h'],['30d','30 天',720,'6h']]
const steps={'1m':60000,'5m':300000,'15m':900000,'1h':3600000,'6h':21600000,'1d':86400000}
const formatTime = new Intl.DateTimeFormat('zh-CN',{dateStyle:'short',timeStyle:'medium',timeZone:'Asia/Shanghai'})
const nameSource = source => source==='simulated' ? '模拟数据' : '真实设备'
const qualityLabels={good:'正常',suspect:'可疑',bad:'异常'}
const preferenceKey='peanut.telemetry.preferences'
let initial={}
try { initial=JSON.parse(sessionStorage.getItem(preferenceKey))??{} } catch { /* optional session preference */ }
const mode=ref('device'), field=computed(()=>props.fieldId), source=ref(url.has('source')?(url.get('source')==='all'?'':url.get('source')):serial||linkedDevice?'':initial.source??'')
const selections=ref(initial.selections??[]), fields=ref([]), metricCodes=ref(initial.metrics??[])
const preset=ref(initial.preset??'1h'), customStart=ref(initial.customStart??'')
const moreFilters=ref(false)
watch([source,preset],([origin,period])=>{
  if(origin || period==='custom') moreFilters.value=true
},{immediate:true})
const customEnd=ref(initial.customEnd??''), interval=ref(initial.interval??'15m')
const view=ref(url.get('view')==='table'?'table':'chart'), page=ref(1), total=ref(0), devices=ref([]), definitions=ref([]), samples=ref([])
const table=ref([]), latest=ref({}), range=ref(null), loading=ref(false), directoryLoading=ref(false)
const directoryError=ref(''), dataError=ref(''), connection=ref('idle'), initialized=ref(selections.value.length>0)
let socket, poll, refreshTimer, request=0, directoryRequest=0

const byCode=computed(()=>Object.fromEntries(definitions.value.map(metric=>[metric.code,metric])))
const selectionNames=computed(()=>Object.fromEntries(devices.value.map(device=>[device.id,device.deviceName])))
const fieldNames=computed(()=>Object.fromEntries(fields.value.map(item=>[item.id,item.name])))
const fieldProfiles=computed(()=>new Map([...(props.fieldChoices ?? []),...fields.value].map(item=>[item.id,item])))
const availableMetrics=computed(()=>{
  if (mode.value==='field') return definitions.value.filter(metric=>metric.enabled)
  const codes=new Set(devices.value.filter(device=>selections.value.includes(device.id)).flatMap(device=>device.metricCodes))
  return definitions.value.filter(metric=>codes.has(metric.code))
})
const selectedCount=computed(()=>mode.value==='device'?selections.value.length:fields.value.length)
const ready=computed(()=>selectedCount.value>0&&metricCodes.value.length>0)
const groupLabel=row=>mode.value==='field'?fieldNames.value[row.fieldId]:selectionNames.value[row.deviceId]
const linkedPreset=computed(()=>new URLSearchParams(props.route?.split('?')[1]).get('preset'))
const linkedMetric=computed(()=>new URLSearchParams(props.route?.split('?')[1]).get('metric'))
watch(linkedPreset,value=>{if(ranges.some(item=>item[0]===value)) preset.value=value},{immediate:true})
watch([availableMetrics,linkedMetric],([metrics,code])=>{
  if(code&&metrics.some(metric=>metric.code===code)) metricCodes.value=[code]
})
function copilotPrompt() {
  if (!ready.value || loading.value) return ''
  const names=metricCodes.value.map(code=>byCode.value[code]?.displayName).filter(Boolean)
  const period=ranges.find(item=>item[0]===preset.value)?.[1]??'自定义时段'
  const context=samples.value.slice(-6).map(row=>[
    formatTime.format(new Date(row.time)),byCode.value[row.metric]?.displayName??row.metric,
    formatted(row.value,row.metric),nameSource(row.source),
  ].join(' ')).join('；')
  return '请分析'+period+'内的'+(names.join('、')||'环境指标')+'，区分实测与演示，给出复核建议。\n'+context
}
defineExpose({copilotPrompt})

function queryRange() {
  if (preset.value==='custom') {
    const from=Date.parse(customStart.value+'+08:00'), to=Date.parse(customEnd.value+'+08:00')
    if (!Number.isFinite(from)||!Number.isFinite(to)||from>=to||to-from>31*86400000||to>Date.now()+900000) {
      throw new Error('请输入有效的北京时间，范围最多 31 天')
    }
    const step=steps[interval.value]
    if ((to-from)/step>2000) throw new Error('当前范围超过 2000 个时间窗口，请增加聚合间隔')
    return {from,to,step,interval:interval.value}
  }
  const choice=ranges.find(item=>item[0]===preset.value)
  const to=Date.now()+1000
  return {from:to-choice[2]*3600000,to,step:steps[choice[3]],interval:choice[3]}
}

function params(period) {
  const query={metrics:metricCodes.value.join(','),start:new Date(period.from).toISOString(),
    end:new Date(period.to).toISOString(),interval:period.interval}
  if(source.value) query.source=source.value
  if(mode.value==='field') query.fieldIds=fields.value.map(item=>item.id).join(',')
  else {
    query.deviceIds=selections.value.join(',')
    if (field.value) query.fieldId=field.value
  }
  return query
}

async function loadHistory(silent=false) {
  const current=++request
  if(!ready.value) {
    samples.value=[]
    table.value=[]
    total.value=0
    loading.value=false
    dataError.value=''
    return
  }
  if(!silent) loading.value=true
  try {
    const selected=queryRange()
    const response=view.value==='table'
      ? await telemetryTable({...params(selected),page:page.value-1,size:50})
      : await compareTelemetry(params(selected))
    if (current!==request) return
    range.value=selected
    if (view.value==='table') {table.value=response.rows;total.value=response.total}
    else samples.value=response.rows
    dataError.value=''
  } catch(error) {
    if(current===request) dataError.value=requestMessage(error,error.message)
  } finally {
    if(current===request) loading.value=false
  }
}

async function loadDirectory(keyword='') {
  const current=++directoryRequest
  directoryLoading.value=true
  try {
    const [rows,metrics]=await Promise.all([latestTelemetry({fieldId:mode.value==='device'?field.value:undefined,
      source:source.value||undefined,keyword:keyword||undefined}),getMetricDefinitions()])
    if(current!==directoryRequest) return
    const previous=new Map(devices.value.map(device=>[device.id,device]))
    devices.value=keyword ? [...rows,...selections.value.filter(id=>!rows.some(row=>row.id===id)&&previous.has(id))
      .map(id=>previous.get(id))] : rows
    definitions.value=metrics
    latest.value={...latest.value,...Object.fromEntries(rows.map(row=>[row.id,row]))}
    if (mode.value==='device'&&!keyword) {
      selections.value=selections.value.filter(id=>rows.some(row=>row.id===id))
      if((!initialized.value || !selections.value.length || serial || linkedDevice) && rows.length) {
        const recent=rows.filter(row=>row.lastTelemetryAt).sort((a,b)=>Date.parse(b.lastTelemetryAt)-Date.parse(a.lastTelemetryAt))
        const environmental=recent.find(row=>row.metricCodes.some(code=>/^(soil_|air_|rainfall_)/.test(code)))
        selections.value=[(rows.find(row=>row.deviceSn===serial||row.id===linkedDevice)??environmental??recent[0]??rows[0]).id]
        serial=null
        linkedDevice=null
        initialized.value=true
      }
    }
    if (!metricCodes.value.length && availableMetrics.value.length) metricCodes.value=availableMetrics.value.slice(0,2).map(metric=>metric.code)
    directoryError.value=''
  } catch(error) {
    if(current===directoryRequest) directoryError.value=requestMessage(error,'无法读取设备或指标')
  } finally {
    if(current===directoryRequest) directoryLoading.value=false
  }
}

async function addField(id) {
  if(!id || fields.value.some(item=>item.id===id) || fields.value.length>=5) return
  try {
    const item=await getField(id)
    if(fields.value.length<5&&!fields.value.some(row=>row.id===id)) fields.value=[...fields.value,item]
  } catch(error) { ElMessage.error(requestMessage(error,'无法读取地块')) }
}

function scheduleHistory() {
  if(refreshTimer) return
  refreshTimer=setTimeout(()=>{refreshTimer=undefined;loadHistory(true)},1600)
}
function updateNotice(frame) {
  const notice=JSON.parse(frame.body)
  const old=latest.value[notice.deviceId]
  if(old) latest.value={...latest.value,[notice.deviceId]:{...old,...notice}}
  if(preset.value!=='custom') scheduleHistory()
}
function connect() {
  if(socket) socket.deactivate()
  connection.value='idle'
  const topics=mode.value==='field'?fields.value.map(item=>'/topic/iot/field/'+item.id+'/telemetry')
    :selections.value.map(id=>'/topic/iot/device/'+id+'/status')
  if(!topics.length) return
  connection.value='connecting'
  const current=useStompClient(topics, updateNotice, state => {
    if (socket === current) connection.value=state
  })
  socket=current
  current.activate()
}

const charts=computed(()=>{
  if (!range.value) return []
  const plots=new Map()
  const series=new Map()
  for(const row of samples.value) {
    const metric=byCode.value[row.metric]
    if(!metric) continue
    const group=groupLabel(row)
    if(!group) continue
    const moisture=row.metric===moistureCode
    const agronomic=moisture||row.metric===soilTemperatureCode
    const profile=fieldProfiles.value.get(row.fieldId)
    const capacity=profile?.fieldCapacityVwc
    const relative=moisture&&showRelativeFc.value&&hasFieldCapacity(capacity)
    const name=relative?'相对田间持水量':metric.displayName
    const unit=relative?'%FC':metric.canonicalUnit
    const plotKey=agronomic ? [row.metric,row.fieldId,unit].join('|') : unit
    const key=[group,row.deviceId,row.fieldId,row.metric,row.source].join('|')
    if(!series.has(key)) {
      const band=agronomic&&profile ? agronomyBand(profile.currentGrowthStage,relative?'relative_fc_pct':row.metric,capacity) : null
      const thresholds=moisture&&droughtLine.value&&band ? [{name:'当前生育期缺水参考',value:band.min,agronomy:true}] : []
      const item={label:group+' · '+name+' · '+nameSource(row.source),simulated:row.source==='simulated',data:[],thresholds}
      series.set(key,item)
      if(!plots.has(plotKey)) {
        const title=agronomic ? [profile?.name,name].filter(Boolean).join(' · ') : undefined
        const hint=moisture&&showRelativeFc.value&&!relative ? '田间持水量暂无，继续显示 %VWC' : undefined
        plots.set(plotKey,{key:plotKey,unit,title,band,hint,series:[]})
      }
      plots.get(plotKey).series.push(item)
    }
    const points=series.get(key).data
    const x=Date.parse(row.time), previous=points.at(-1)
    const device=latest.value[row.deviceId]
    if(previous && x-previous.x>telemetryGap(range.value.step,device?.sampleIntervalSeconds)) {
      points.push({x:previous.x+range.value.step,y:null})
    }
    points.push({x,y:relative&&Number.isFinite(row.value)?row.value*100/capacity:row.value})
  }
  return [...plots.values()]
})

function moistureReading(item) {
  const field=fieldProfiles.value.get(item.device?.fieldId)
  return item.code==='soil_moisture_vwc_pct'
    && soilMoistureStatus(item.reading?.value,field?.fieldCapacityVwc,field?.currentGrowthStage)
}
const cards=computed(()=>mode.value==='device'?selections.value.flatMap(id=>metricCodes.value.map(code=>{
  const device=latest.value[id]
  const reading=device?.metrics[code]
  const history=samples.value.filter(row=>row.deviceId===id&&row.metric===code)
  const before=history.length>1?history.at(-2).value:null
  return {id,code,device,reading,change:reading&&before!==null?reading.value-before:null}
})):[])

function fresh(device,reading) {
  if(!reading) return '暂无数据'
  if(!device.online) return '设备离线'
  if(device.sampleIntervalSeconds && Date.now()-Date.parse(reading.timestamp)>device.sampleIntervalSeconds*3000) return '数据已过期'
  return '在线'
}
function formatted(value,code) {
  return formatMetricValue(value,byCode.value[code]?.precisionDigits)
}
async function download() {
  try {
    const {data}=await exportTelemetry(params(queryRange()))
    const url=URL.createObjectURL(data)
    const link=document.createElement('a')
    link.href=url;link.download='telemetry.csv';link.click()
    setTimeout(()=>URL.revokeObjectURL(url),1000)
    ElMessage.success('已导出 CSV')
  } catch(error) { ElMessage.error(await decodeBlobError(error,'导出失败')) }
}
watch(()=>props.fieldId,(id,previous)=>{
  samples.value=[]
  if(mode.value==='field') {
    fields.value=fields.value.filter(item=>item.id!==previous)
    addField(id)
    return
  }
  selections.value=[];metricCodes.value=[];initialized.value=false
})
watch(mode,value=>{ if(value==='field') addField(field.value) })
watch([linkedMetric,()=>props.fieldId],([metric,id])=>{
  if(url.has('serial')||url.has('deviceId')||metric!==moistureCode||!id) return
  if(mode.value==='field') addField(id)
  else mode.value='field'
},{immediate:true})
watch([mode,field,source,iotRole],()=>loadDirectory())
watch(availableMetrics,metrics=>{
  metricCodes.value=metricCodes.value.filter(code=>metrics.some(metric=>metric.code===code))
  if(!metricCodes.value.length&&metrics.length) metricCodes.value=[metrics[0].code]
})
watch([mode,selections,fields,iotRole],connect)
watch([mode,selections,fields,field,source,metricCodes,preset,customStart,customEnd,interval,view],()=>{
  if(mode.value==='device') sessionStorage.setItem(preferenceKey,JSON.stringify({
    source:source.value,selections:selections.value,metrics:metricCodes.value,
    preset:preset.value,customStart:customStart.value,customEnd:customEnd.value,interval:interval.value,
  }))
  if(page.value!==1) page.value=1
  else loadHistory()
})
watch(page,()=>loadHistory())
onMounted(()=>{
  loadDirectory()
  if(selections.value.length) { connect(); loadHistory() }
  poll=setInterval(()=>{
    if(document.hidden) return
    if(mode.value==='device') {
      for(const id of selections.value) latestTelemetry({deviceId:id}).then(([row])=>{
        if(row) latest.value={...latest.value,[id]:row}
      }).catch(error=>{if(connection.value!=='live') directoryError.value=requestMessage(error,'最新数据刷新失败')})
    }
    if(connection.value!=='live' && preset.value!=='custom') loadHistory(true)
  },30000)
})
onBeforeUnmount(()=>{request++;directoryRequest++;clearInterval(poll);clearTimeout(refreshTimer);socket?.deactivate()})
</script>

<template>
  <main class="monitor-page iot-page telemetry-page">
    <header v-if="!embedded" class="iot-heading">
      <div><h1>传感器监测</h1><p>查看田间实时指标、历史曲线和多地块对比。</p></div>

    </header>
    <section class="monitor-panel telemetry-filters bp-filterbar" aria-label="监测筛选">
      <label>对比方式<el-select class="botanical-select" :persistent="false" v-model="mode" aria-label="对比方式"><el-option value="device" label="按设备" /><el-option value="field" label="按地块" /></el-select></label>
      <label v-if="mode==='field'">添加对比地块
        <PatrolFieldSelect label="添加对比地块" popper-class="telemetry-options" @update:model-value="addField" />
      </label>
      <label v-if="mode==='device'">设备
        <el-select v-model="selections" multiple filterable remote collapse-tags :remote-method="loadDirectory"
          :loading="directoryLoading" :multiple-limit="5" popper-class="telemetry-options"
          aria-label="选择设备" placeholder="搜索并选择，最多五台">
          <el-option v-for="device in devices" :key="device.id" :value="device.id"
            :label="device.deviceName+' · '+nameSource(device.source)" />
        </el-select>
      </label>
      <label class="telemetry-metric-filter">监测指标
        <el-select v-model="metricCodes" multiple filterable collapse-tags :multiple-limit="8"
          popper-class="telemetry-options" aria-label="选择指标" placeholder="选择监测指标">
          <el-option v-for="metric in availableMetrics" :key="metric.code" :value="metric.code" :label="metric.displayName" />
        </el-select>
      </label>
      <div class="workbench-tabs range-tabs" aria-label="时间范围">
        <button v-for="[key,label] in ranges" :key="key" type="button" :aria-pressed="preset===key" @click="preset=key">{{ label }}</button>
        <button type="button" :aria-pressed="preset==='custom'" @click="preset='custom'; moreFilters=true">自定义</button>
      </div>
      <el-button :aria-expanded="moreFilters" @click="moreFilters=!moreFilters">{{ moreFilters?'收起筛选':'更多筛选' }}</el-button>
      <div v-if="mode==='field' && fields.length" class="telemetry-field-tags">
        <el-tag v-for="item in fields" :key="item.id" closable @close="fields=fields.filter(row=>row.id!==item.id)">{{ item.name }}</el-tag>
      </div>
      <div v-if="moreFilters" class="telemetry-advanced">
        <label>数据来源<el-select class="botanical-select" :persistent="false" v-model="source" aria-label="数据来源" placeholder="全部来源"><el-option value="" label="全部来源" /><el-option value="real" label="真实设备" /><el-option value="simulated" label="模拟数据" /></el-select></label>
        <template v-if="preset==='custom'">
        <label>开始时间<el-date-picker v-model="customStart" type="datetime" value-format="YYYY-MM-DDTHH:mm" aria-label="开始时间（北京时间）" /></label>
        <label>结束时间<el-date-picker v-model="customEnd" type="datetime" value-format="YYYY-MM-DDTHH:mm" aria-label="结束时间（北京时间）" /></label>
        <label>聚合间隔<el-select class="botanical-select" :persistent="false" v-model="interval" aria-label="聚合间隔"><el-option v-for="(_,key) in steps" :key="key" :value="key" :label="key" /></el-select></label>
          <p>自定义时间使用北京时间</p>
        </template>
      </div>
    </section>
    <div v-if="directoryError||dataError" class="monitor-error" role="alert">
      {{ directoryError||dataError }}
      <el-button @click="directoryError?loadDirectory():loadHistory()">重试</el-button>
    </div>
    <section v-if="cards.length" aria-label="实时指标">
      <div class="telemetry-section-heading">
        <h2>实时指标</h2><el-tag :type="connection==='live'?'success':'info'">{{ connection==='live'?'实时连接':connection==='connecting'?'正在连接':'定时刷新' }}</el-tag>
      </div>
      <TransitionGroup name="telemetry-switch" tag="div" class="telemetry-cards">
        <article v-for="item in cards" :key="item.id+'-'+item.code" class="monitor-panel telemetry-card">
          <header class="telemetry-card-head">
            <p>{{ item.device?.deviceName }} · {{ byCode[item.code]?.displayName }}</p>
            <a v-if="item.device" :href="'#/patrol/devices/'+item.id" :aria-label="item.device.deviceName+' 详情'">详情 →</a>
          </header>
          <strong v-if="item.reading">{{ formatted(item.reading.value,item.code) }} <small>{{ item.reading.unit }}</small></strong>
          <strong v-else>暂无数据</strong>
          <span v-if="moistureReading(item)" class="soil-status" :data-tone="moistureReading(item).tone">约 {{ moistureReading(item).percent }}% FC · {{ moistureReading(item).label }}</span>
          <div class="telemetry-field-tags">
            <el-tag :type="item.device?.source==='simulated'?'warning':'info'">{{ nameSource(item.device?.source) }}</el-tag>
            <el-tag v-if="item.device" :type="fresh(item.device,item.reading)==='在线'?'success':'info'">{{ fresh(item.device,item.reading) }}</el-tag>
          </div>
          <p v-if="item.reading">{{ formatTime.format(new Date(item.reading.timestamp)) }} · {{ qualityLabels[item.reading.quality] }}</p>
          <p v-if="item.change!==null">较上一历史窗口 {{ item.change>0?'+':'' }}{{ formatted(item.change,item.code) }} {{ item.reading.unit }}</p>
        </article>
      </TransitionGroup>
    </section>
    <section class="telemetry-results" aria-label="历史遥测">
      <div class="telemetry-section-heading">
        <h2>历史遥测</h2>
        <div class="telemetry-chart-actions">
          <ElCheckbox v-if="metricCodes.includes(moistureCode)&&view==='chart'" v-model="showRelativeFc">换算 %FC</ElCheckbox>
          <ElCheckbox v-if="metricCodes.includes(moistureCode)" v-model="droughtLine">当前生育期缺水参考线</ElCheckbox>
          <div class="telemetry-view-options" role="group" aria-label="数据呈现方式">
            <button type="button" :aria-pressed="view==='chart'" @click="view='chart'">曲线</button>
            <button type="button" :aria-pressed="view==='table'" @click="view='table'">数据表</button>
          </div>
          <el-button :disabled="!ready||loading||!!dataError" @click="download">导出 CSV</el-button>
        </div>
      </div>
      <el-skeleton v-if="loading||(!ready&&directoryLoading)" :rows="5" />
      <el-empty v-else-if="!ready" description="请选择设备或地块及监测指标" />
      <el-empty v-else-if="view==='chart'&&!charts.length || view==='table'&&!table.length" description="该时间范围暂无遥测数据" />
      <TransitionGroup v-else-if="view==='chart'" name="telemetry-switch" tag="div">
        <TelemetryChart v-for="chart in charts" :key="chart.key" :unit="chart.unit" :title="chart.title"
          :band="chart.band" :hint="chart.hint" :series="chart.series" :bounds="[range.from,range.to]" />
      </TransitionGroup>
      <div v-else class="monitor-panel telemetry-table">
        <el-table :data="table" aria-label="遥测数据表">
          <el-table-column label="北京时间" min-width="175"><template #default="{row}">{{ formatTime.format(new Date(row.time)) }}</template></el-table-column>
          <el-table-column label="设备或地块" min-width="135"><template #default="{row}">{{ groupLabel(row) }}</template></el-table-column>
          <el-table-column label="指标" min-width="125"><template #default="{row}">{{ byCode[row.metric]?.displayName }}</template></el-table-column>
          <el-table-column label="数值" min-width="115"><template #default="{row}">{{ formatted(row.value,row.metric) }} {{ byCode[row.metric]?.canonicalUnit }}</template></el-table-column>
          <el-table-column label="来源" min-width="110"><template #default="{row}">{{ nameSource(row.source) }}</template></el-table-column>
          <el-table-column label="质量" min-width="90"><template #default="{row}">{{ qualityLabels[row.quality]||'未记录' }}</template></el-table-column>
        </el-table>
        <el-pagination v-model:current-page="page" :page-size="50" :pager-count="5" :total="total" layout="prev, pager, next" />
      </div>
    </section>
  </main>
</template>
