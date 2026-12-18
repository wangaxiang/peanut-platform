<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { getAutonomyBroadcasts } from '../api/agent'
import { iotFields, iotRole } from '../api/iot'
import { useAuthStore } from '../stores/auth'
import { useStompClient } from '../composables/useStompClient'

const props = defineProps({ fieldId: Number })
const emit = defineEmits(['event', 'unread', 'connection', 'report'])
const auth = useAuthStore()
const cards = ref([])
const timers = new Map()
const keyOf = item => item.fieldId + '/' + item.runId
const storageKey = 'peanut:autonomy:' + (auth.user?.id ?? 'local')
const seen = new Map()
const remember = item => seen.set(keyOf(item), { fieldId:item.fieldId, unread:true, time:Date.now() })
let disposed = false
let disconnectedAt
const topics = computed(() => {
  if (!iotRole.value) return ''
  return iotFields.value == null ? '/topic/agent/autonomy'
    : [...new Set(iotFields.value)].map(id => '/topic/agent/field/' + id + '/autonomy').join(',')
})

function save() {
  while (seen.size > 300) seen.delete(seen.keys().next().value)
  try { sessionStorage.setItem(storageKey, JSON.stringify([...seen])) } catch { /* Storage may be disabled. */ }
  emit('unread', [...seen.values()].filter(entry => entry.unread).map(entry => entry.fieldId).reverse())
}
function hide(key, read = false) {
  clearTimeout(timers.get(key)?.timer)
  timers.delete(key)
  cards.value = cards.value.filter(item => keyOf(item) !== key)
  if (read && seen.has(key)) {
    seen.get(key).unread = false
    save()
  }
}
function readField(id) {
  for (const [key, entry] of seen) {
    if (entry.fieldId !== id) continue
    entry.unread = false
    if (timers.has(key)) hide(key)
  }
  save()
}
defineExpose({ readField })

function pause(key) {
  const clock = timers.get(key)
  if (!clock?.timer) return
  clearTimeout(clock.timer)
  clock.timer = null
  clock.left = Math.max(0, clock.left - (performance.now() - clock.start))
}
function resume(key) {
  const clock = timers.get(key)
  if (!clock || clock.timer) return
  clock.start = performance.now()
  clock.timer = setTimeout(() => hide(key), clock.left)
}
function valid(item) {
  return Number.isSafeInteger(item?.fieldId) && item.fieldId > 0 && Number.isSafeInteger(item.runId) && item.runId > 0
    && item.status !== 'NO_ACTION' && typeof item.summary === 'string'
}
function receive(item, show = true) {
  if (disposed || !valid(item) || seen.has(keyOf(item))) return
  const key = keyOf(item)
  remember(item)
  save()
  if (show) {
    if (cards.value.length === 2) hide(keyOf(cards.value[0]))
    cards.value.push(item)
    timers.set(key, { left:15000 })
    resume(key)
  }
  emit('event', item)
}
async function catchUp(since) {
  try {
    const rows = await getAutonomyBroadcasts(since ? undefined : props.fieldId)
    if (disposed || !Array.isArray(rows)) return
    const recent = rows.filter(row => valid(row) && !seen.has(keyOf(row))
      && Date.parse(row.createdAt) >= (since || Date.now() - 300000))
    // The API returns newest first. Only surface the latest on page load.
    if (since) recent.reverse().forEach(item => receive(item))
    else if (recent.length) {
      for (const row of recent.slice(1).reverse()) remember(row)
      receive(recent[0])
    }
  } catch { /* Live delivery remains available when history is unavailable. */ }
}

onMounted(() => {
  try {
    for (const [key, entry] of JSON.parse(sessionStorage.getItem(storageKey) || '[]')) {
      if (Number.isSafeInteger(entry?.fieldId) && entry.time > Date.now() - 86400000) seen.set(key, entry)
    }
  } catch { seen.clear() }
  save()
  catchUp()
})
watch(topics, (list, _, cleanup) => {
  if (!list) { emit('connection', 'fallback'); return }
  let active = true
  const socket = useStompClient(list.split(','), frame => {
    if (!active) return
    let item
    try { item = JSON.parse(frame.body) } catch { return }
    receive(item)
  }, state => {
    if (!active) return
    emit('connection', state)
    if (state === 'fallback') disconnectedAt ??= Date.now()
    if (state === 'live' && disconnectedAt) {
      catchUp(disconnectedAt)
      disconnectedAt = undefined
    }
  })
  socket.activate()
  cleanup(() => {
    active = false
    socket.deactivate({ force:true }).catch(() => {})
  })
}, { immediate:true })
onBeforeUnmount(() => {
  disposed = true
  for (const clock of timers.values()) clearTimeout(clock.timer)
  timers.clear()
})

function title(item) {
  if (item.title && item.title !== '田间提醒') return item.title
  if (item.deepLink?.includes('prescriptionId=')) return item.kind === 'NDVI_READY' ? '补肥处方已生成' : '防控预案已生成'
  if (item.deepLink?.startsWith('#/patrol/devices')) return '设备维护已安排'
  return ({PEST_DETECTION:'病虫害防控', NDVI_READY:'长势巡查', IOT_ALERT:'设备告警', IOT_RECOVERED:'告警已解除'})[item.kind] || '田间提醒'
}
function actionLabel(item) {
  if (item.deepLink?.includes('prescriptionId=')) return '查看处方 →'
  if (item.deepLink?.startsWith('#/pest')) return '查看病斑 →'
  if (item.deepLink?.startsWith('#/patrol/devices')) return '查看设备 →'
  return '查看成果 →'
}
</script>

<template>
  <Teleport to="body">
    <TransitionGroup name="report" tag="div" class="agent-reports" aria-live="polite" aria-relevant="additions">
      <article v-for="item in cards" :key="keyOf(item)" :class="{ veto:item.status==='VETOED' }"
        @mouseenter="pause(keyOf(item))" @mouseleave="resume(keyOf(item))"
        @focusin="pause(keyOf(item))" @focusout="resume(keyOf(item))">
        <div class="report-label">🤖 {{ item.status==='VETOED' ? '田间管家已安全拦截' : item.status==='ACTION_STAGED' ? '田间管家等你拍板' : '田间管家已自动处理' }}</div>
        <strong>{{ item.fieldName }} · {{ title(item) }}</strong>
        <p>{{ item.summary }}</p>
        <div class="report-actions">
          <a v-if="item.deepLink?.startsWith('#/')" :href="item.deepLink" @click="hide(keyOf(item),true)">{{ actionLabel(item) }}</a>
          <button v-else class="open-report" type="button" @click="emit('report',item.fieldId)">查看晨报 →</button>
          <button type="button" @click="hide(keyOf(item),true)">知道了</button>
        </div>
      </article>
    </TransitionGroup>
  </Teleport>
</template>

<style scoped>
.agent-reports { position:fixed; top:72px; right:16px; width:min(370px,calc(100vw - 32px)); z-index:1200; display:grid; gap:10px; pointer-events:none }
@media (max-width:760px) {
  .agent-reports { top:112px; left:8px; right:8px; width:auto }
}
article { pointer-events:auto; padding:15px 18px; border:1px solid #cde5d4; border-left:4px solid #299562; border-radius:16px; background:linear-gradient(120deg,#edfaf0,#fff); color:#183e2d; box-shadow:0 10px 32px #163e2821; overflow-wrap:anywhere }
article.veto { border-left-color:#d68124; background:linear-gradient(120deg,#fff5e4,#fff) }
.report-label { color:#21764f; font-size:13px; font-weight:650; margin-bottom:6px }
.veto .report-label { color:#934d0a }
strong { font-size:16px; line-height:1.45 }
p { font-size:14px; line-height:1.65; margin:6px 0 10px }
.report-actions { display:flex; align-items:center; justify-content:flex-end; gap:10px }
a,button { display:inline-flex; align-items:center; justify-content:center; font:inherit; font-weight:600; font-size:14px; text-decoration:none; border:0; border-radius:18px; padding:7px 13px; cursor:pointer }
a,button.open-report { background:#176644; color:white; margin-right:auto }
button { background:#e6f1e9; color:#24543b }
a:hover,button:hover { filter:brightness(.94) }
@media(prefers-reduced-motion:no-preference) {
  .report-enter-active,.report-leave-active,.report-move { transition:opacity .22s, transform .22s }
  .report-enter-from,.report-leave-to { transform:translateX(18px); opacity:0 }
  .report-leave-active { position:absolute; width:100%; pointer-events:none }
}
</style>
