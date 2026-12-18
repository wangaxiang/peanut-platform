<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Camera, ChatDotRound, CircleCheckFilled, Microphone, Picture, Refresh, Sunny, ArrowDown, Back } from '@element-plus/icons-vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { getFieldSummary } from '../api/fields'
import { isStaleSample, moistureStatusFromFc } from '../api/agronomy'
import { approveAgentAction, rejectAgentAction, getAutonomyInbox, patrolAutonomyNow, streamAgentChat } from '../api/agent'
import { getPestCatalog, getPestDetail, scanPestImage, scanPestSample, severity, treatPest } from '../api/pest'
import PestPhoto from '../components/PestPhoto.vue'
import PocketActionCard from '../components/PocketActionCard.vue'

const props = defineProps({ fieldId:Number, fields:Array, weather:Object })
const emit = defineEmits(['update:field-id','refresh'])
const auth = useAuthStore()
const writable = computed(() => !auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
const field = computed(() => props.fields.find(f => f.id === props.fieldId) || props.fields[0])
const id = computed(() => field.value?.id)
const tab = ref(0), scroll = ref(null), input = ref(null)
const tabs = [['今日待办',CircleCheckFilled],['拍照识病',Camera],['随口问',ChatDotRound]]
const metrics = ref(null), inbox = ref(null), failed = ref(false), busy = ref('')
const pending = computed(() => inbox.value?.pendingActions?.filter(a => a.fieldId === id.value && a.status === 'PENDING') || [])
const recent = computed(() => (inbox.value?.recentRuns || []).filter(r => ['AUTO_EXECUTED','COMPLETED'].includes(r.status)).slice(0,3))
const temp = computed(() => Number.isFinite(props.weather?.value) ? props.weather.value.toFixed(1) + '°C' : '—')
const moisture = computed(() => metrics.value?.relativeFcPct)
const headline = computed(() => {
  const m = metrics.value
  if (!m) return '暂未收到田间数据'
  if (m.activeAlertCount > 0) return '有 ' + m.activeAlertCount + ' 条告警待查看'
  if (m.moistureAt && isStaleSample(m.moistureAt)) return '墒情读数已过期'
  const state = moistureStatusFromFc(m.relativeFcPct,field.value?.currentGrowthStage)
  return { wet:'墒情偏湿 · 暂缓浇水', dry:'墒情偏旱 · 查看补水建议', normal:'田间平稳 · 墒情适宜' }[state?.tone] || '请现场查看墒情'
})
const time = value => value ? new Date(value).toLocaleString('zh-CN',{month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit'}) : ''
const text = value => String(value || '').replace(/^\s*[-*]\s+/gm, '• ').replace(/[*#`]/g,'').trim()
let lastNotice
function toast(type, message) {
  lastNotice?.close()
  lastNotice = ElMessage({type, message, duration:2200, customClass:'pf-toast'})
}
const notify = error => toast('error', error?.response?.data?.msg || '暂时没办成，请刷新后重试')
let generation = 0, loadVersion = 0
async function load() {
  const version = ++loadVersion
  if (!id.value) return
  failed.value = false
  getFieldSummary(id.value).then(r => { if (version === loadVersion) metrics.value = r.metrics })
    .catch(() => { if (version === loadVersion) metrics.value = null })
  try {
    const data = await getAutonomyInbox(id.value)
    if (version === loadVersion) inbox.value = data
  } catch {
    if (version === loadVersion) { failed.value = true; inbox.value = null }
  }
}
function changed(action) {
  emit('refresh', action)
  load()
}
async function run(key, fn) {
  if (busy.value || !writable.value || !id.value) return
  const version = generation
  busy.value = key
  try { await fn(() => version === generation) }
  catch (error) { if (version === generation) { notify(error); load() } }
  finally { if (version === generation) busy.value = '' }
}
function decide(action, approve, warning) {
  if (!action.id || action.status !== 'PENDING' || action.fieldId !== id.value || sending.value) return
  run('decision', async current => {
    if (approve && warning) {
      try {
        await ElMessageBox.confirm(warning, '确认现场允许执行？', {
          confirmButtonText:'确认执行', cancelButtonText:'先等等', type:'warning', customClass:'pf-confirm',
        })
      } catch { return }
      if (!current()) return
    }
    const p = action.proposedPayload
    const result = approve ? await approveAgentAction(action.id, warning ? {...p,acknowledgeWarnings:true} : p)
      : await rejectAgentAction(action.id, '农户地头忽略')
    if (!current()) return
    for (const turn of turns.value) {
      turn.actions = turn.actions.map(a => a.id === action.id ? result : a)
    }
    if (inbox.value) inbox.value.pendingActions = pending.value.filter(a => a.id !== action.id)
    changed(result)
    toast('success', approve ? '管家已执行' : '已忽略')
  })
}
function patrol() {
  run('patrol', async current => {
    await patrolAutonomyNow({fieldId:id.value})
    if (current()) { changed(); toast('success', '巡检完成') }
  })
}

const samples = ['叶斑病','锈病','蚜虫','红蜘蛛']
const detail = ref(null), resultCard = ref(null)
const detection = computed(() => detail.value?.detection)
const boxes = computed(() => detection.value?.detections || [])
const name = computed(() => detection.value?.expertPestName || boxes.value[0]?.name)
const advice = computed(() => detail.value?.advice?.find(a => a.name === name.value) || detail.value?.advice?.[0])
// A different spray draft on the same field is not evidence for this diagnosis.
const rx = computed(() => {
  if (!detection.value) return null
  return inbox.value?.recentRuns?.find(r => r.metrics?.eventKind === 'PEST_DETECTION'
    && r.metrics.eventSourceId === detection.value.id && r.metrics.prescriptionId)?.metrics.prescriptionId
})
const studio = computed(() => '#/operations?fieldId=' + id.value + '&tab=studio' + (rx.value ? '&prescriptionId=' + rx.value : ''))
function choosePhoto(event) {
  const file = event.target.files[0]
  event.target.value = ''
  if (file) scan(file)
}
function scan(file, sample) {
  run('photo', async current => {
    detail.value = null
    const fieldId = id.value
    let record
    if (sample) {
      const catalog = await getPestCatalog()
      if (!current()) return
      const key = catalog.demoSamples?.find(s => s.name === sample)?.key
      if (!key) return toast('warning', '这个样本暂时不可用')
      record = await scanPestSample({fieldId,demoSample:key,placeOnField:true})
    } else record = await scanPestImage(fieldId,file)
    if (!current()) return
    detail.value = {detection:record}
    changed()
    try {
      const result = await getPestDetail(record.id)
      if (current()) detail.value = result
    } catch { if (current()) toast('warning', '已识别，防治建议暂时未加载') }
    await nextTick()
    if (current()) resultCard.value?.scrollIntoView({block:'nearest'})
  })
}
function treat() {
  run('treat', async current => {
    const record = await treatPest(detection.value.id)
    if (current()) {
      detail.value.detection = record
      changed()
      toast('success', '已标记防治完成')
    }
  })
}

const prompts = ['今天要浇水吗','现在能打药吗','帮我查巡田情况','快速记农事']
const turns = ref([]), draft = ref(''), session = ref(null), sending = ref(false)
const Speech = window.SpeechRecognition || window.webkitSpeechRecognition
const listening = ref(false)
let controller, voice
function stopVoice() {
  const old = voice
  voice = null
  listening.value = false
  old?.abort()
}
function dictate() {
  if (voice) return stopVoice()
  try {
    const v = voice = new Speech()
    v.lang = 'zh-CN'
    v.onresult = e => { if (voice === v) draft.value += e.results[0][0].transcript }
    v.onerror = () => { if (voice === v) toast('warning', '没听清，请检查麦克风权限或打字') }
    v.onend = () => { if (voice === v) { voice = null; listening.value = false } }
    v.start()
    listening.value = true
  } catch { stopVoice(); toast('warning', '请使用文字输入') }
}
function bottom() {
  nextTick(() => { if (tab.value === 2 && scroll.value) scroll.value.scrollTop = scroll.value.scrollHeight })
}
function quick(index) {
  if (index !== 3) return ask(prompts[index])
  draft.value = '帮我记农事，今天'
  input.value?.focus()
}
async function ask(prompt) {
  const message = (prompt || draft.value).trim()
  if (!message || sending.value || busy.value || !id.value) return
  stopVoice()
  if (!prompt) draft.value = ''
  const version = generation
  const signal = (controller = new AbortController()).signal
  sending.value = true
  turns.value.push({message, answer:'', actions:[]})
  const turn = turns.value.at(-1)
  bottom()
  try {
    const done = await streamAgentChat({fieldId:id.value,message,sessionId:session.value},signal,(event,data) => {
      if (signal.aborted) return
      if (event === 'delta') turn.answer += data.text
      if (event === 'actions') turn.actions = data
      bottom()
    })
    if (signal.aborted) return
    session.value = done.sessionId
    turn.answer = done.answer || turn.answer || '管家已回复'
    turn.actions = (done.actions || turn.actions).filter(a => a.fieldId === id.value)
    turn.saved = !!(done.turnId || done.id)
    if (turn.actions.length) load()
  } catch {
    if (!signal.aborted) { turn.answer = '暂时没连上管家，请再问一次。'; turn.actions = [] }
  } finally {
    if (version === generation) { sending.value = false; bottom() }
  }
}
function reset() {
  generation++
  loadVersion++
  controller?.abort()
  stopVoice()
  turns.value = []
  session.value = detail.value = metrics.value = inbox.value = null
  failed.value = sending.value = false
  draft.value = busy.value = ''
}
watch([id, () => props.fieldId], ([fieldId, selected]) => {
  if (fieldId && fieldId !== selected) emit('update:field-id',fieldId)
}, {immediate:true})
watch(id, () => {
  reset()
  load()
}, {immediate:true})
watch(tab, value => {
  stopVoice()
  if (value === 0) load()
  if (value === 2) bottom()
  else if (scroll.value) scroll.value.scrollTop = 0
})
const viewport = document.querySelector('meta[name=viewport]')
const previousViewport = viewport?.content
onMounted(() => {
  if (viewport) viewport.content = previousViewport + ', viewport-fit=cover, interactive-widget=resizes-content'
})
onBeforeUnmount(() => {
  lastNotice?.close()
  reset()
  if (viewport) viewport.content = previousViewport
})
defineExpose({broadcast:load, showToday() { if (tab.value === 0) load(); else tab.value = 0 }})
</script>

<template>
  <main class="pocket-field">
    <a class="pf-back" href="#/fields">← 返回管理大屏</a>
    <section class="pf-phone" aria-label="随身农管">
      <header class="pf-head">
        <ElDropdown v-if="fields.length" class="pf-field-picker" placement="bottom-start" trigger="click" :disabled="!!busy"
          @command="fid => emit('update:field-id', Number(fid))">
          <button type="button" class="pf-field-btn" aria-label="选择地块" :disabled="!!busy">
            <span>{{ field?.name || '暂无地块' }}</span><ArrowDown v-if="fields.length > 1" />
          </button>
          <template #dropdown>
            <ElDropdownMenu>
              <ElDropdownItem v-for="f in fields" :key="f.id" :command="f.id" :class="{ 'is-active': f.id === id }">{{ f.name }}</ElDropdownItem>
            </ElDropdownMenu>
          </template>
        </ElDropdown>
        <strong v-else class="pf-field-empty">暂无地块</strong>
        <span v-if="field" class="pf-status-chip">{{ [temp,field.currentGrowthStage].filter(Boolean).join(' · ') }}</span>
        <a href="#/fields"><Back />大屏</a>
      </header>
      <div ref="scroll" class="pf-scroll">
        <section v-if="!field" class="pf-card">还没有可选地块，请到大屏查看。</section>
        <template v-else-if="tab === 0">
          <section class="pf-hero">
            <div class="pf-line"><span><Sunny /> 今日田况</span>
              <button type="button" aria-label="刷新田况" @click="changed()"><Refresh /></button></div>
            <h1>{{ headline }}</h1>
            <div class="pf-numbers">
              <span>墒情 <b>{{ moisture == null ? '—' : Number(moisture).toFixed(1) + '%' }}</b></span>
              <span>气温 <b>{{ temp }}</b></span>
            </div>
            <p v-if="['simulated','scenario'].includes(metrics?.moistureSource) || weather?.source==='scenario'">含模拟数据</p>
          </section>
          <div v-if="failed" class="pf-card">暂时没收到待办<button @click="load">重新加载</button></div>
          <p v-else-if="!inbox" role="status">正在查看田间情况…</p>
          <template v-else-if="pending.length">
            <h2>等你拍板 · {{ pending.length }}</h2>
            <PocketActionCard v-for="a in pending" :key="a.id" :action="a" :writable="writable"
              :busy="!!busy || sending" @decide="decide" />
          </template>
          <section v-else class="pf-card pf-calm">
            <CircleCheckFilled />
            <h2>今天无需人工操心</h2>
            <p>管家自动巡检中</p>
            <button v-if="writable" type="button" :disabled="!!busy" @click="patrol">{{ busy==='patrol' ? '正在巡检…' : '立即巡检一次' }}</button>
          </section>
          <section v-if="recent.length" class="pf-card pf-runs">
            <h2>管家办妥了</h2>
            <div v-for="run in recent" :key="run.id"><time>{{ time(run.createdAt) }}</time>
              <p>{{ text(run.summary || run.headline).split('。')[0] }}</p></div>
          </section>
        </template>

        <template v-else-if="tab === 1">
          <h2>拍照识病</h2>
          <p v-if="!writable">当前账号只能查看，请联系地块管理员。</p>
          <template v-else>
            <label class="pf-camera">
              <Camera /><strong>{{ busy==='photo' ? '正在识别…' : '拍一张叶片' }}</strong>
              <span>对准病斑，靠近拍清楚</span>
              <input type="file" accept="image/*" capture="environment" :disabled="!!busy" @change="choosePhoto">
            </label>
            <label class="pf-album"><Picture />从相册选择
              <input type="file" accept="image/*" :disabled="!!busy" @change="choosePhoto">
            </label>
            <h3>试试演示样本</h3>
            <div class="pf-samples">
              <button v-for="s in samples" :key="s" type="button" :disabled="!!busy" @click="scan(null,s)">{{ s }}</button>
            </div>
            <article v-if="detection" ref="resultCard" class="pf-card pf-result">
              <figure>
                <PestPhoto :path="detection.imageUrl" alt="识别结果" />
                <svg v-if="detection.imageWidth && detection.imageHeight" :viewBox="'0 0 '+detection.imageWidth+' '+detection.imageHeight" aria-hidden="true">
                  <template v-for="(box,i) in boxes" :key="i">
                    <rect v-if="box.bbox?.length === 4" :x="box.bbox[0]" :y="box.bbox[1]"
                      :width="box.bbox[2]-box.bbox[0]" :height="box.bbox[3]-box.bbox[1]" />
                  </template>
                </svg>
              </figure>
              <h2>{{ name || '未检出病虫害' }} <span class="pf-tag">{{ severity[detection.severity] }}</span></h2>
              <p v-if="detection.simulated">演示样本</p>
              <template v-if="name">
                <details v-if="advice?.pesticideReference?.length > 14">
                  <summary><span>推荐药剂 · {{ advice.pesticideReference }}</span></summary>
                </details>
                <p v-else>推荐药剂 · {{ advice?.pesticideReference || '请核对防治细则' }}</p>
                <p class="blocked">安全红线 · {{ advice?.safety || '请先核对产品标签和施药条件' }}</p>
                <p v-if="rx">管家已同步备好施药方案</p>
                <div class="pf-pair">
                  <button type="button" :disabled="!!busy || detection.handlingStatus==='treated' || detection.expertStatus==='rejected'" @click="treat">
                    {{ detection.handlingStatus==='treated' ? '已防治' : '标记已防治' }}
                  </button>
                  <a :href="studio" class="pf-primary">查看施药处方 →</a>
                </div>
              </template>
            </article>
          </template>
        </template>

        <template v-else>
          <h2>随口问管家</h2>
          <div class="pf-quick">
            <button v-for="(q,i) in prompts" :key="q" type="button" :disabled="sending || !!busy || (i===3 && !writable)" @click="quick(i)">{{ q }}</button>
          </div>
          <div v-for="(turn,i) in turns" :key="i" class="pf-turn">
            <p>{{ turn.message }}</p>
            <div class="pf-card">{{ text(turn.answer) || '管家正在想…' }}</div>
            <template v-if="turn.saved">
              <PocketActionCard v-for="a in turn.actions" :key="a.id" :action="a" :writable="writable"
                :busy="!!busy || sending" @decide="decide" />
            </template>
          </div>
        </template>
      </div>
      <form v-if="tab===2 && field" class="pf-input" @submit.prevent="ask()">
        <input ref="input" v-model="draft" maxlength="2000" aria-label="问管家" :placeholder="listening ? '正在听…' : '说说地里的事'" />
        <button v-if="Speech" type="button" aria-label="语音输入" :aria-pressed="listening" @click="dictate"><Microphone /></button>
        <button type="submit" class="pf-primary" :disabled="!draft.trim() || sending || !!busy">发送</button>
      </form>
      <nav aria-label="地头极速版">
        <button v-for="([label,icon],i) in tabs" :key="label" type="button" :aria-current="tab===i ? 'page' : undefined" @click="tab=i">
          <component :is="icon" />{{ label }}<i v-if="!i && pending.length">{{ pending.length }}</i>
        </button>
      </nav>
    </section>
  </main>
</template>

