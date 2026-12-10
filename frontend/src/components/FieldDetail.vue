<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Aim, Box, CircleCheck, Collection, Crop, MagicStick, PartlyCloudy, Sunny, Umbrella } from '@element-plus/icons-vue'
import { getFieldSummary } from '../api/fields'
import { alertStats } from '../api/iot'
import { getPestOverview } from '../api/pest'
import { isStaleSample, moistureStatusFromFc, sampleAge, shanghaiDate } from '../api/agronomy'

const props=defineProps({ field: Object, events: Array, total: Number, page: Number, loading: Boolean, error: String, canWrite: Boolean, canDelete: Boolean })
const emit=defineEmits(['close', 'edit', 'add-event', 'change-page', 'delete', 'edit-event', 'delete-event', 'copilot'])

const snapshot=ref(null)
const unavailable=ref(false)
const pestCount=ref(null), iotCount=ref(null)
let request=0, timer
const stages=['出苗期','苗期','花针期','结荚期','饱果期','收获期']
const sourceLabels={ gdd:'有效积温推算', days:'播后天数推算', manual:'人工校正',
  calibration_floor:'校正已到期 · 按上一校正生育期保底', harvest:'已记录收获' }
const now=ref(Date.now())
const stageIndex=computed(()=>props.field?.growthStageSource==='harvest'?stages.length-1:stages.indexOf(props.field?.currentGrowthStage))
const metrics=computed(()=>snapshot.value?.metrics)
const forecast=computed(()=>snapshot.value?.forecast)
const days=computed(()=>forecast.value?.days??[])
const today=computed(()=>{ void now.value;return shanghaiDate() })
const moisture=computed(()=>moistureStatusFromFc(metrics.value?.relativeFcPct,props.field?.currentGrowthStage))
const sampleText = time => sampleAge(time,now.value)+(time && isStaleSample(time,now.value)?' · 数据已过期':'')
const ndvi=computed(()=>metrics.value?.ndviStats)
const ndviRing=computed(()=>{
  const {red_pct:red,yellow_pct:yellow,green_pct:green}=ndvi.value??{}
  if(![red,yellow,green].every(value=>Number.isFinite(value)&&value>=0)||red+yellow+green<=0) return undefined
  const total=red+yellow+green
  const p=red/total*100, q=(red+yellow)/total*100
  return `conic-gradient(#d36859 0 ${p}%, #e9b557 ${p}% ${q}%, #4ba777 ${q}% 100%)`
})
const display=(value,digits=0)=>Number.isFinite(value)?value.toFixed(digits):'暂无'
const weatherIcon=day=>day.condition.includes('雨')?Umbrella:day.condition==='晴'?Sunny:PartlyCloudy
async function refresh() {
  const current=++request
  const id=props.field?.id
  if (!id) return
  alertStats({fieldId:id}).then(result=>{if(current===request) iotCount.value=result.open})
    .catch(()=>{if(current===request) iotCount.value=null})
  getPestOverview(id).then(result=>{if(current===request) pestCount.value=result.stats.pending_real_count})
    .catch(()=>{if(current===request) pestCount.value=null})
  try {
    const result=await getFieldSummary(id)
    if (current===request) {snapshot.value=result;unavailable.value=false}
  } catch {if (current===request) unavailable.value=true}
}
function diagnose() {
  const row=metrics.value
  const source=(value,time)=>[value==='simulated'?'模拟数据':'实测',sampleText(time)].filter(Boolean).join(' · ')
  const context=[
    '地块：'+props.field.name+'，生育期：'+props.field.currentGrowthStage,
    row?.relativeFcPct!=null?'最新墒情：'+display(row.relativeFcPct,1)+'% FC（'+source(row.moistureSource,row.moistureAt)+'）':'最新墒情暂无',
    row?.soilTempC!=null?'最新地温：'+display(row.soilTempC,1)+' °C（'+source(row.soilTempSource,row.soilTempAt)+'）':'最新地温暂无',
    ndvi.value?.mean!=null?'NDVI：'+display(ndvi.value.mean,2)+'（'+source(row.ndviSimulated?'simulated':'real',row.ndviAt)+'）':'NDVI 暂无',
    '活动 IoT 告警：'+(iotCount.value??'暂无')+'，待处置病虫害：'+(pestCount.value??'暂无'),
    days.value.length?'天气摘要：'+days.value.map(day=>day.date+' '+day.condition+' '+display(day.lowC)+'～'+display(day.highC)+' °C').join('；'):'天气预报暂无',
    ...(forecast.value?.tips?.length?['天气提示：'+forecast.value.tips.join('；')]:[]),
  ]
  emit('copilot',{field:props.field,prompt:'请诊断此地块，优先给出现场核查和近期农事建议，区分模拟与实测。\n'+context.join('\n')})
}
watch([()=>props.field?.id,()=>props.field?.updatedAt,()=>props.field?.currentGrowthStage],([id],[previous])=>{
  if (id!==previous) { snapshot.value=null; pestCount.value=null; iotCount.value=null }
  unavailable.value=false
  refresh()
},{immediate:true})
onMounted(()=>{timer=setInterval(()=>{now.value=Date.now();if(!document.hidden) refresh()},30000)})
onBeforeUnmount(()=>{request++;clearInterval(timer)})

const types = {
  sow: { text: '播种', icon: '●' },
  fertilize: { text: '施肥', icon: '✚' },
  spray: { text: '打药', icon: '✦' },
  harvest: { text: '收获', icon: '◆' },
  irrigate: { text: '灌溉', icon: '◉' },
  inspect: { text: '巡检', icon: Aim },
  clearing: { text: '清棵蹲苗', icon: Crop },
  growth_control: { text: '化控防旺长', icon: CircleCheck },
  foliar_calcium: { text: '追钙与叶面肥', icon: Collection },
  mulch_weed: { text: '起垄除草覆膜', icon: Box },
  drying: { text: '晾晒归仓', icon: Sunny },
}
</script>

<template>
  <aside v-if="field" class="field-detail" aria-label="地块详情">
    <div class="detail-header">
      <div><span class="detail-caption">地块档案</span><h2>{{ field.name }}</h2></div>
      <button class="icon-button" type="button" aria-label="关闭地块详情" @click="$emit('close')">×</button>
    </div>
    <div class="detail-body">
      <div class="detail-actions">
        <button v-if="canWrite" class="text-button edit-field" type="button" @click="$emit('edit')">编辑档案</button>
        <el-button v-if="canDelete" type="danger" link @click="$emit('delete')">删除地块</el-button>
      </div>
      <section class="field-stage" aria-label="花生生育进度">
        <div><strong>生育进度</strong><span>{{ field.daysAfterSow < 0 ? '计划播种 · 距播期 '+(-field.daysAfterSow)+' 天' : field.currentGrowthStage==='未播种'?'待播种':field.currentGrowthStage }}</span></div>
        <small v-if="sourceLabels[field.growthStageSource]">{{ sourceLabels[field.growthStageSource] }}<template v-if="field.growthStageSource==='manual'"> · 剩余 {{ field.calibrationDaysRemaining }} 天</template></small>
        <ol>
          <li v-for="(stage,index) in stages" :key="stage" :class="{ reached:index<=stageIndex }"
            :aria-current="index===stageIndex?'step':undefined"><i aria-hidden="true" />{{ stage }}</li>
        </ol>
      </section>
      <dl class="field-facts">
        <div><dt>面积</dt><dd>{{ Number(field.areaMu).toLocaleString('zh-CN') }} 亩</dd></div>
        <div><dt>土壤</dt><dd>{{ field.soilType || '未填写' }}</dd></div>
        <div><dt>品种</dt><dd>{{ field.variety || '未填写' }}</dd></div>
        <div><dt>负责人</dt><dd>{{ field.ownerName || '未填写' }}</dd></div>
        <div><dt>备注</dt><dd>{{ field.remark || '未填写' }}</dd></div>
        <div><dt>播种日期</dt><dd>{{ field.sowDate || '未填写' }}</dd></div>
        <div v-if="field.fieldCapacityVwc!=null"><dt>田间持水量</dt><dd>{{ field.fieldCapacityVwc }}% VWC</dd></div>
        <div v-if="field.varietyCycleDays!=null"><dt>品种周期</dt><dd>{{ field.varietyCycleDays }} 天</dd></div>
        <div v-if="!(field.daysAfterSow < 0)"><dt>生育期</dt><dd>{{ field.currentGrowthStage }}</dd></div>
        <div v-if="field.daysAfterSow >= 0 && field.daysAfterSow !== null">
          <dt>{{ field.growthStageSource==='harvest'?'收获时播后天数':'播后天数' }}</dt><dd>{{ field.daysAfterSow }} 天</dd>
        </div>
      </dl>
      <section class="field-live-panel" aria-label="田间实时微看板">
        <h3>田间实时微看板</h3>
        <p v-if="unavailable" class="ops-muted">暂时无法读取田间数据 <button type="button" class="text-button" @click="refresh">重试</button></p>
        <div class="field-snapshot">
          <section><h4>实时墒情</h4><strong v-if="metrics?.relativeFcPct!=null">{{ display(metrics.relativeFcPct,1) }}% FC</strong><strong v-else>暂无</strong>
            <small v-if="moisture" class="soil-status" :data-tone="moisture.tone">{{ moisture.label }} · 适宜 {{ moisture.min }}–{{ moisture.max }}% FC · 按当前生育期评估</small>
            <small v-if="metrics?.relativeFcPct!=null">{{ sampleText(metrics.moistureAt) }}</small>
            <small v-if="metrics?.moistureSource==='simulated'">模拟墒情</small>
            <small v-if="metrics?.soilTempC!=null">地温 {{ display(metrics.soilTempC,1) }} °C<span v-if="metrics.soilTempSource==='simulated'"> · 模拟</span></small>
            <small v-if="metrics?.soilTempC!=null">{{ sampleText(metrics.soilTempAt) }}</small>
          </section>
          <section><h4>最新 NDVI</h4><div v-if="ndvi?.mean!=null" class="field-ndvi">
            <span v-if="ndviRing" class="field-ndvi-ring" :style="{background:ndviRing}"
              role="img" :aria-label="`胁迫 ${ndvi.red_pct}% · 中等 ${ndvi.yellow_pct}% · 良好 ${ndvi.green_pct}%`" />
            <strong>{{ display(ndvi.mean,2) }}</strong>
            </div><strong v-else>暂无</strong>
            <small v-if="ndvi?.mean!=null">{{ sampleText(metrics.ndviAt) }}</small>
            <small v-if="metrics?.ndviSimulated">模拟飞行</small>
          </section>
          <section class="field-weather-card">
            <h4>三天预报 <small v-if="forecast?.cached">缓存预报</small></h4>
            <div v-if="forecast" class="field-operation-tags">
              <span :data-ready="forecast.flight?.available&&!forecast.flight?.risky" :title="forecast.flight?.reasons.join('；')">{{ forecast.flight?.risky?'暂缓飞防':forecast.flight?.available?'适飞':'适飞待核实' }}</span>
              <span :data-ready="forecast.spray?.status==='potential'" :title="forecast.spray?.reasons.join('；')">{{ forecast.spray?.status==='avoid'?'暂缓施药':forecast.spray?.status==='potential'?'适药':'适药待核实' }}</span>
            </div>
            <ul v-if="days.length" class="field-weather-days">
              <li v-for="day in days" :key="day.date">
                <time :datetime="day.date">{{ day.date===today?'今日剩余':day.date.slice(5) }}</time>
                <span><component :is="weatherIcon(day)" aria-hidden="true" />{{ day.condition }}</span>
                <span>{{ display(day.lowC) }} / {{ display(day.highC) }} °C</span>
                <small :title="'降水量 '+display(day.precipitationMm,1)+' mm · 最大风速 '+display(day.maxWindKmh)+' km/h'">
                  降水 {{ day.precipitationProbabilityPct == null ? '暂无' : display(day.precipitationProbabilityPct)+'%' }}
                </small>
              </li>
            </ul>
            <small v-else>天气预报暂无</small>
            <ul v-if="forecast?.tips.length" class="field-weather-tips"><li v-for="tip in forecast.tips" :key="tip">{{ tip }}</li></ul>
          </section>
          <section class="field-alert-card">
            <a :href="`#/patrol/analytics?view=alerts&fieldId=${field.id}&status=open`">IoT 告警 <strong>{{ iotCount ?? '暂无' }}</strong></a>
            <a :href="`#/pest?fieldId=${field.id}`">待处置病虫害 <strong>{{ pestCount ?? '暂无' }}</strong></a>
          </section>
        </div>
        <nav class="field-live-links" aria-label="地块快捷操作">
          <a :href="'#/patrol/devices?fieldId='+field.id">设备台账</a>
          <a :href="'#/patrol/analytics?fieldId='+field.id">环境曲线</a>
          <a :href="'#/patrol/missions?fieldId='+field.id">无人机巡田</a>
          <a :href="'#/pest?fieldId='+field.id">病虫害防控</a>
          <a :href="'#/knowledge?fieldId='+field.id+'&report=1'">生长周报</a>
          <button type="button" class="field-copilot-cta" @click="diagnose"><MagicStick aria-hidden="true" />AI 诊断此地块</button>
        </nav>
      </section>
      <div class="timeline-heading">
        <h3>农事记录</h3>
        <button v-if="canWrite" class="text-button" type="button" @click="$emit('add-event')">＋ 记录农事</button>
      </div>
      <p v-if="error" class="inline-error" role="alert">{{ error }}</p>
      <p v-else-if="loading" class="timeline-empty" role="status">正在加载记录…</p>
      <p v-else-if="!events.length" class="timeline-empty">暂无农事记录</p>
      <ol v-else class="timeline">
        <li v-for="event in events" :key="event.id">
          <span class="timeline-icon" :class="event.eventType" aria-hidden="true">
            <component v-if="typeof types[event.eventType]?.icon==='object'" :is="types[event.eventType].icon" />
            <template v-else>{{ types[event.eventType]?.icon }}</template>
          </span>
          <div>
            <strong>{{ types[event.eventType]?.text }}</strong>
            <p v-if="event.amount != null">{{ event.amount }} {{ event.unit }}</p>
            <p v-if="event.operator">{{ event.operator }}</p>
            <p v-if="event.remark">{{ event.remark }}</p>
            <div v-if="canWrite">
              <el-button link @click="$emit('edit-event', event)">编辑</el-button>
              <el-button type="danger" link @click="$emit('delete-event', event)">删除</el-button>
            </div>
          </div>
          <time :datetime="event.eventDate">{{ event.eventDate }}</time>
        </li>
      </ol>
      <el-pagination v-if="total > 20" small layout="prev, pager, next" :page-size="20" :total="total"
        :current-page="page + 1" :pager-count="5" @current-change="$emit('change-page', $event - 1)" />
    </div>
  </aside>
</template>

<style scoped>
.field-stage { margin: 8px 0 14px; }
.field-stage > div { display:flex; justify-content:space-between; gap:4px; font-size:.85rem; }
.field-stage > div span { color:var(--command-muted,#486354); }
.field-stage ol { list-style:none; display:grid; grid-template-columns:repeat(6,minmax(0,1fr)); gap:3px; padding:0; margin:6px 0 0; }
.field-operation-tags { display:flex; flex-wrap:wrap; gap:6px; margin-bottom:6px; font-size:.72rem; }
.field-operation-tags span { padding:2px 7px; border-radius:12px; background:#fbefd9; color:#764c13; }
.field-operation-tags [data-ready="true"] { background:#e7f5ec; color:#15573c; }
.field-stage li { text-align:center; font-size:.73rem; color:var(--command-muted,#486354); }
.field-stage i { display:block; height:5px; margin-bottom:5px; border-radius:6px; background:var(--command-line,#dde9df); }
.field-stage .reached i { background:#60b780; }
.field-stage [aria-current] { color:inherit; font-weight:700; }
.field-stage [aria-current] i { background:#d9a447; }
.field-snapshot { display:grid; grid-template-columns:1fr 1fr; gap:6px; margin-bottom:10px; }
.field-snapshot section { padding:7px; border:1px solid var(--command-line,#d9e7de); border-radius:9px; min-width:0; }
.field-snapshot section h4 { margin:0 0 4px; font-size:.75rem; }
.field-snapshot small { display:block; font-size:.70rem; color:var(--command-muted,#486354); }
.field-ndvi { display:flex; gap:6px; align-items:center; }
.field-ndvi-ring { width:23px; height:23px; border-radius:50%; mask:radial-gradient(transparent 46%,#000 50%); }
.field-weather-card,.field-alert-card { grid-column:1/-1; }
.field-alert-card { display:flex; align-items:baseline; gap:8px; flex-wrap:wrap; }
.field-alert-card a { color:var(--command-ink,#156144); font-weight:700; text-underline-offset:3px; }
.field-weather-card h4 small { display:inline; font-weight:400; }
.field-weather-days { display:grid; list-style:none; padding:0; margin:0; font-size:.72rem; }
.field-weather-days li { display:grid; grid-template-columns:4.7em minmax(0,1fr) auto auto; align-items:center;
  gap:4px; padding:4px 0; border-bottom:1px solid var(--command-line,#d9e7de); white-space:nowrap; }
.field-weather-days li:last-child { border-bottom:none; }
.field-weather-days li > span:nth-child(2) { overflow:hidden; text-overflow:ellipsis; }
.detail-actions { display:flex; align-items:center; justify-content:space-between; gap:8px; }
.field-weather-days svg,.field-copilot-cta svg,.timeline-icon svg { width:1em; height:1em; vertical-align:middle; }
.field-weather-days svg,.field-copilot-cta svg { margin-inline-end:3px; }
.field-weather-tips { padding-inline-start:14px; margin:6px 0 0; font-size:.72rem; }
</style>
