<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Bell, CircleCheck, FirstAidKit, Tools } from '@element-plus/icons-vue'
import { ElCheckbox, ElTag } from 'element-plus'
import { getNotifications } from '../api/iot'
import { NOTIFICATIONS_CHANGED, pestTime, severity } from '../api/pest'

const props=defineProps({fieldId:Number,count:Number})
const host=ref(),trigger=ref(),open=ref(false),pinned=ref(false),data=ref(null),error=ref(false)
const includeSimulated=ref(false)
let version=0, timer
const time=new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'})
const pestAlerts = computed(() => data.value?.pestAlerts ?? [])
const alertTotal = computed(() => data.value?.alertTotal ?? props.count ?? 0)
const maintenanceTotal = computed(() => data.value?.maintenanceTotal ?? 0)
const badgeCount = computed(() => {
  if (data.value) return alertTotal.value + maintenanceTotal.value
  return props.count ?? null
})
const badgeTone = computed(() => alertTotal.value > 0 ? 'alert' : maintenanceTotal.value > 0 ? 'maintenance' : 'clear')
function dueText(value) {
  const days=(Date.parse(value)-Date.now())/86400000
  if (!Number.isFinite(days)) return '定检日期待补充'
  return days<=0 ? '定检逾期 · 超 '+Math.max(1,Math.ceil(-days))+' 天' : '定检临期 · 剩 '+Math.ceil(days)+' 天'
}
async function load() {
  const current=++version
  error.value=false
  try {
    const result=await getNotifications({fieldId:props.fieldId,includeSimulated:includeSimulated.value})
    if(current===version) data.value=result
  } catch {
    if(current===version) error.value=true
  }
}
function close() { open.value=false; pinned.value=false }
function toggle() {
  if(pinned.value) close()
  else { open.value=true; pinned.value=true }
}
function leave(event) {
  if(event.pointerType==='mouse'&&!pinned.value&&!host.value?.contains(document.activeElement)) close()
}
function dismiss(event) { if(!host.value?.contains(event.target)) close() }
function escape(event) {
  if(event.key==='Escape'&&open.value) {
    const focused=host.value?.contains(document.activeElement)
    close()
    if(focused) trigger.value?.focus()
  }
}
watch(open,value=>{if(value) load()})
watch(()=>props.fieldId,()=>{ data.value=null; version++; load() })
watch(includeSimulated,()=>{data.value=null;load()})
onMounted(()=>{
  load()
  window.addEventListener(NOTIFICATIONS_CHANGED,load)
  document.addEventListener('pointerdown',dismiss)
  document.addEventListener('keydown',escape)
  timer=setInterval(()=>{if(!document.hidden) load()},30000)
})
onBeforeUnmount(()=>{
  clearInterval(timer)
  window.removeEventListener(NOTIFICATIONS_CHANGED,load)
  version++
  document.removeEventListener('pointerdown',dismiss)
  document.removeEventListener('keydown',escape)
})
</script>

<template>
  <div ref="host" class="notifications-host" @pointerenter="$event.pointerType==='mouse'&&(open=true)" @pointerleave="leave">
    <button ref="trigger" class="bp-control notifications-trigger" type="button" aria-label="告警与维保待办"
      :aria-expanded="open" aria-controls="notification-preview" @click="toggle">
      <Bell aria-hidden="true" /><span v-if="badgeCount!==null&&badgeCount!==undefined" class="bp-alert-count" :data-tone="badgeTone">{{ badgeCount }}</span>
    </button>
    <Transition name="notifications">
      <section v-if="open" id="notification-preview" class="notifications-card" aria-label="实时告警与维保待办">
        <header><strong>实时告警与维保待办</strong><a :href="'#/patrol/analytics?view=alerts'+(includeSimulated?'&source=all':'')" @click="close">告警中心</a></header>
        <ElCheckbox v-model="includeSimulated">包含模拟演示数据</ElCheckbox>
        <ElTag v-if="includeSimulated" type="warning" role="status">含模拟演示数据</ElTag>
        <p v-if="error" role="alert">读取待办失败 <el-button link @click="load">重试</el-button></p>
        <p v-else-if="!data" role="status">正在读取待办…</p>
        <p v-else-if="!data.alerts.length&&!data.maintenance.length&&!pestAlerts.length" class="notifications-empty"><CircleCheck />当前设备运行与定检全部正常</p>
        <div v-else class="notifications-grid">
          <div><h3><Bell />未处理设备告警</h3>
            <a v-for="alert in data.alerts" :key="alert.id" :href="'#/patrol/analytics?view=alerts&alertId='+alert.id+(alert.source==='simulated'?'&source=simulated':'')" @click="close">
              <strong>{{ alert.title }}</strong><small>{{ time.format(new Date(alert.time)) }}<template v-if="alert.source==='simulated'"> · 模拟</template></small>
            </a>
            <p v-if="!data.alerts.length">暂无未处理告警</p>
          </div>
          <div><h3><Tools />周期定检提醒</h3>
            <a v-for="device in data.maintenance" :key="device.id" :href="'#/patrol/devices?deviceId='+device.id+'&tab=maintenance'" @click="close">
              <strong>{{ device.name }}</strong><small>{{ dueText(device.dueAt) }}<template v-if="device.source==='simulated'"> · 模拟</template></small>
            </a>
            <p v-if="!data.maintenance.length">暂无临期或逾期设备</p>
          </div>
          <div v-if="pestAlerts.length" class="notifications-pests"><h3><FirstAidKit />待处置病虫害预警</h3>
            <a v-for="alert in pestAlerts" :key="alert.id" :href="'#/pest?detectionId='+alert.id" @click="close">
              <strong>{{ alert.expert_pest_name || alert.pest_name || '病虫害复核' }}</strong>
              <small>{{ severity[alert.severity] }} · {{ pestTime(alert.created_at) }}<template v-if="alert.is_simulated"> · 演示数据</template></small>
            </a>
          </div>
        </div>
      </section>
    </Transition>
  </div>
</template>

<style scoped>
.notifications-host { position:relative; }
.notifications-trigger { border-radius:999px; }
.notifications-trigger .bp-alert-count[data-tone="maintenance"] { color:#92400e; background:#fef3c7; }
.notifications-trigger .bp-alert-count[data-tone="clear"] { color:#4a5c55; background:#edf2ef; }
.notifications-card { position:absolute; z-index:12; right:0; top:calc(100% + 4px); width:min(450px,calc(100vw - 24px)); padding:14px; color:var(--botanical-ink); background:var(--el-bg-color,#fff); border:1px solid var(--botanical-line); border-radius:16px; box-shadow:0 10px 30px #16382724; font-size:.85rem; }
.notifications-card::before { content:''; position:absolute; inset:-6px 0 auto; height:6px; }
.notifications-card header { display:flex; justify-content:space-between; gap:10px; }
.notifications-card a { color:var(--capsule-link,#156144); text-decoration:none; }
.notifications-grid { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:8px; margin-top:10px; }
.notifications-grid > div { background:var(--capsule-card,#f1f6f2); padding:8px; border-radius:10px; min-width:0; }
.notifications-grid > .notifications-pests { grid-column:1 / -1; background:var(--capsule-risk,#fff1ed); }
.notifications-card svg { width:16px; height:16px; flex:none; }
.notifications-card h3,.notifications-empty { display:flex; align-items:center; gap:6px; font-size:.85rem; }
.notifications-card p { margin:9px 0 0; }
.notifications-grid a { display:grid; gap:3px; padding:8px 4px; margin-top:3px; border-top:1px solid var(--botanical-line); overflow-wrap:anywhere; transition:transform 140ms ease; }
.notifications-grid a:active { transform:scale(.98); }
.notifications-grid small { color:var(--botanical-muted); }
.notifications-enter-active,.notifications-leave-active { transition:transform 140ms ease,opacity 140ms ease; }
.notifications-enter-from,.notifications-leave-to { transform:translateY(-4px); opacity:0; }
@media (max-width:760px) { .notifications-host { position:static; } .notifications-card { right:10px; } .notifications-grid a { min-height:44px; } }
@media (prefers-reduced-motion:reduce) { .notifications-enter-active,.notifications-leave-active,.notifications-grid a { transition:none; } }
</style>
