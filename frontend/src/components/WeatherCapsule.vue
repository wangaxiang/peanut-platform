<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowDown, PartlyCloudy } from '@element-plus/icons-vue'
import { getFieldSummary } from '../api/fields'
import { useScenarioStore } from '../stores/scenario'

const props=defineProps({field:Object,weather:Object})
const scenarios=useScenarioStore()
const container=ref(null), trigger=ref(null)
const open=ref(false), pinned=ref(false), forecast=ref(null), loading=ref(false), failed=ref(false)
const days=computed(()=>forecast.value?.days?.slice(0,3)??[])
const source=computed(()=>props.weather?.source==='scenario'?'演练气象':props.weather?.source==='open-meteo'?'Open-Meteo':'地块气象站')
const date=new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'})
const observedAt=computed(()=>{
  if (props.weather?.time == null) return null
  const time=new Date(props.weather.time).getTime()
  return Number.isFinite(time) ? date.format(time) : null
})
let request=0, refreshedAt=0

function hover(event) {
  if(event.pointerType==='mouse') open.value=true
}
function leave(event) {
  if(event.pointerType==='mouse'&&!pinned.value&&!container.value?.contains(document.activeElement)) open.value=false
}
function toggle() {
  pinned.value=!pinned.value
  open.value=pinned.value
}
function close() { open.value=false; pinned.value=false }
function dismiss(event) {
  if(!container.value?.contains(event.target)) close()
}
function escape(event) {
  if(!open.value||event.key!=='Escape') return
  const focused=container.value?.contains(document.activeElement)
  close()
  if(focused) trigger.value?.focus()
}

async function load() {
  const id=props.field?.id
  if(!open.value||!id||loading.value||Date.now()-refreshedAt<300000) return
  const current=++request
  loading.value=true
  failed.value=false
  try {
    const result=await getFieldSummary(id)
    if(current===request) {
      forecast.value=result.forecast
      refreshedAt=Date.now()
    }
  } catch {
    if(current===request) failed.value=true
  } finally {
    if(current===request) loading.value=false
  }
}
watch(open,load)
watch([()=>props.field?.id,()=>scenarios.revision],()=>{
  request++; refreshedAt=0; loading.value=false; failed.value=false; forecast.value=null
  load()
})
onMounted(()=>{
  document.addEventListener('pointerdown',dismiss)
  document.addEventListener('keydown',escape)
})
onBeforeUnmount(()=>{
  request++
  document.removeEventListener('pointerdown',dismiss)
  document.removeEventListener('keydown',escape)
})
const reading=(value,unit,digits=0)=>Number.isFinite(value)?value.toFixed(digits)+unit:'暂无'
</script>

<template>
  <div ref="container" class="weather-host" @pointerenter="hover" @pointerleave="leave">
    <button ref="trigger" type="button" class="bp-weather bp-control" aria-label="地块天气" aria-controls="weather-card" :aria-expanded="open" @click="toggle">
      <PartlyCloudy aria-hidden="true" />
      <span class="weather-trigger-text">{{ weather ? reading(weather.value,' °C',1)+' · '+weather.condition : '地块天气' }}</span>
      <ArrowDown class="weather-trigger-arrow" aria-hidden="true" />
    </button>
    <Transition name="weather-pop">
      <section v-if="open" id="weather-card" class="weather-card" aria-label="地块农事气象">
        <header><strong>地块农事气象</strong><span v-if="field">{{ field.name }}</span></header>
        <template v-if="field">
          <dl class="weather-current">
            <div><dt>当前气温</dt><dd>{{ reading(weather?.value,' °C',1) }}</dd></div>
            <div><dt>相对湿度</dt><dd>{{ reading(weather?.humidityPct,'%') }}</dd></div>
          </dl>
          <p v-if="weather" class="weather-meta">{{ source }}<template v-if="observedAt"> · 更新于 {{ observedAt }}</template></p>
          <p v-else class="weather-meta">暂无当前观测</p>
          <h3>未来三天 <small v-if="forecast?.cached">缓存预报</small></h3>
          <ul v-if="days.length" class="weather-days">
            <li v-for="day in days" :key="day.date">
              <time :datetime="day.date">{{ day.date?.slice(5) || '—' }}</time>
              <strong>{{ day.condition }}</strong><span>{{ reading(day.lowC,'') }}–{{ reading(day.highC,' °C') }}</span>
              <small>降水 {{ reading(day.precipitationProbabilityPct,'%') }}</small>
            </li>
          </ul>
          <p v-else-if="loading" role="status">正在读取预报…</p>
          <p v-else-if="failed">预报读取失败 <el-button link @click="load">重试</el-button></p>
          <p v-else>暂无可用预报</p>
          <ul v-if="forecast?.tips?.length" class="weather-tips"><li v-for="tip in forecast.tips" :key="tip">{{ tip }}</li></ul>
          <p v-else-if="days.length" class="weather-meta">暂无农事气象风险提示，作业前请核对现场条件。</p>
        </template>
        <p v-else>登记地块后可查看当地天气和农事提示。</p>
      </section>
    </Transition>
  </div>
</template>

<style scoped>
.weather-host { position:relative; }
.weather-host .bp-weather { border-radius:999px; white-space:nowrap; }
.weather-host .bp-weather svg:last-child { width:12px; }
.weather-card { position:absolute; z-index:12; right:0; top:calc(100% + 4px); width:min(314px, calc(100vw - 24px));
  box-sizing:border-box; padding:14px; background:var(--el-bg-color,#fff); color:var(--botanical-ink);
  border:1px solid var(--botanical-line); border-radius:16px; box-shadow:0 10px 30px #16382724;
  font-size:.86rem; font-variant-numeric:tabular-nums; }
.weather-card::before { content:''; position:absolute; inset:-6px 0 auto; height:6px; }
.weather-card header,.weather-current { display:flex; align-items:baseline; justify-content:space-between; gap:12px; }
.weather-card header span,.weather-meta,.weather-days small { color:var(--botanical-muted); font-size:.76rem; }
.weather-current { justify-content:flex-start; margin:12px 0 0; }
.weather-current > div,.weather-days li { background:var(--capsule-card,#f1f6f2); border-radius:9px; padding:6px 9px; flex:1; }
.weather-current dt { font-size:.76rem; } .weather-current dd { margin:2px 0 0; font-weight:700; }
.weather-card h3 { margin:12px 0 6px; font-size:.88rem; }
.weather-card p { margin:6px 0 0; }
.weather-days { display:grid; grid-template-columns:repeat(3,minmax(0,1fr)); list-style:none; padding:0; gap:4px; margin:0; }
.weather-days li { display:grid; gap:2px; min-width:0; }
.weather-tips { margin:8px 0 0; padding:7px 7px 7px 22px; background:var(--capsule-risk,#fbf3df); color:var(--capsule-alert,#654b1f); border-radius:9px; }
@media (max-width:760px) { .weather-trigger-text,.weather-trigger-arrow { display:none; } }
.weather-pop-enter-active,.weather-pop-leave-active { transition:opacity 140ms ease,transform 140ms ease; }
.weather-pop-enter-from,.weather-pop-leave-to { opacity:0; transform:translateY(-4px); }
@media (max-width:760px) { .weather-host { position:static; } .weather-card { right:10px; } }
@media (prefers-reduced-motion:reduce) { .weather-pop-enter-active,.weather-pop-leave-active { transition:none; } }
</style>
