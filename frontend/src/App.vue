<script setup>
import { ElOption, ElSelect } from 'element-plus'
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowDown, ChatDotRound, Close, DataBoard, Document, Expand, FirstAidKit, Fold, Guide, Location, MapLocation, Menu, Iphone, SwitchButton } from '@element-plus/icons-vue'
import { useAuthStore } from './stores/auth'
import { getFields, getWeather } from './api/fields'
import { alertStats, iotSession, resetIotSession } from './api/iot'
import WeatherCapsule from './components/WeatherCapsule.vue'
import ScenarioCapsule from './components/ScenarioCapsule.vue'
import { useScenarioStore } from './stores/scenario'
import { getAutonomyInbox } from './api/agent'
import AgentAutopilotToast from './components/AgentAutopilotToast.vue'
import NotificationCapsule from './components/NotificationCapsule.vue'
import IotAccessPanel from './components/IotAccessPanel.vue'
import LoginView from './views/LoginView.vue'
import CopilotConversation from './components/CopilotConversation.vue'
import { useAgentSpatial } from './stores/agentSpatial'
import SpatialCommandBar from './components/SpatialCommandBar.vue'
import EmptyState from './components/common/EmptyState.vue'
import ErrorRetry from './components/common/ErrorRetry.vue'
import { replaceHashParams } from './composables/hashRoute'
import { loadAgronomyReferences } from './api/agronomy'
import './styles/pest-workbench.css'
import './styles/pocket-field.css'

const MapView = defineAsyncComponent(() => import('./views/MapView.vue'))
const PocketFieldView = defineAsyncComponent(() => import('./views/PocketFieldView.vue'))
const tabs = [
  { href: '#/fields', title: '农田一张图', component: MapView },
  { href: '#/patrol/overview', title: '巡田与物联网' },
  { href: '#/pest', title: '病虫害防控', component: defineAsyncComponent(() => import('./views/PestWorkbench.vue')) },
  { href: '#/operations', title: '精准作业', component: defineAsyncComponent(() => import('./views/OperationsWorkbench.vue')) },
  { href: '#/knowledge', title: '农技知识库', component: defineAsyncComponent(() => import('./views/KnowledgeHub.vue')) },
]
const patrolTabs = [
  { href: '#/patrol/overview', title: '监测与告警', component: defineAsyncComponent(() => import('./views/IotOverview.vue')) },
  { href: '#/patrol/missions', title: '无人机巡田', component: defineAsyncComponent(() => import('./views/PatrolMissions.vue')) },
  { href: '#/patrol/devices', title: '设备管理', component: defineAsyncComponent(() => import('./views/DeviceManagement.vue')) },
]

const hash = ref(window.location.hash || tabs[0].href)
const auth = useAuthStore()
const pocket = computed(() => hash.value.startsWith('#/pocket'))
const pocketLink = computed(() => '#/pocket' + (selectedField.value ? '?fieldId=' + selectedField.value : ''))
const scenarios = useScenarioStore()
const spatial = useAgentSpatial()
const ready = ref(false)
const bootError = ref('')
const collapsed = ref(false)
const mobileNav=ref(false)
const roleLabel=computed(()=>({ADMIN:'管理员',OPERATOR:'运维人员',VIEWER:'只读用户'})[auth.user?.role])
const patrolExpanded = ref(true)
const dark = ref(false)
const selectedField = ref('')
const fieldChoices = ref([])
const copilotField = computed(() => fieldChoices.value.find(field => field.id === selectedField.value))
const copilotDraft = ref(null)
const activePage = ref(null)
const copilotPagePrompt = ref('')
const drawerField = computed(()=>copilotDraft.value
  ? fieldChoices.value.find(field=>field.id===copilotDraft.value.fieldId)??copilotDraft.value.field
  : copilotField.value)
const weather = ref(null)
const weatherField = computed(() => copilotField.value ?? fieldChoices.value[0])
const alertCount = ref(null)
const drawer = ref(null)
const copilotOpen = ref(false)
const command = ref()
const mapView = ref()
function runCommand() {
  spatial.drawerTab = 'expert'
  if (!copilotField.value && fieldChoices.value.length===1) selectedField.value = fieldChoices.value[0].id
  copilotDraft.value = null
  if (!drawer.value?.open) openGlobalCopilot()
}
function refreshAgentContext(action, broadcast = false) {
  spatial.contextRevision++
  if (broadcast) loadHeader()
  else loadFieldChoices()
  const actions = Array.isArray(action) ? action : [action]
  const changes = new Map(actions.filter(Boolean).map(item => [item.fieldId + '/' + item.actionType, item]))
  mapView.value?.refreshAgentContext([...changes.values()])
  for (const change of changes.values()) activePage.value?.refreshAgentContext?.(change)
}
const autopilot = ref(null)
const connection = ref('connecting')
const unreadFields = ref([])
const scopedFields = computed(() => selectedField.value ? [selectedField.value] : fieldChoices.value.map(f => f.id))
const pendingFields = computed(() => scopedFields.value.filter(id => spatial.autonomyByField[id]?.pending))
const pendingTotal = computed(() => pendingFields.value.reduce((sum,id) => sum + spatial.autonomyByField[id].pending, 0))
const reportCount = computed(() => unreadFields.value.length + pendingTotal.value)
const autopilotState = computed(() => {
  if (connection.value !== 'live') return connection.value === 'fallback' ? '播报重连中' : '播报连接中'
  const modes = new Set(scopedFields.value.map(id => spatial.autonomyByField[id]?.mode))
  if (modes.size !== 1) return '管家播报在线'
  const [mode] = modes
  return ({ GUARDED_AUTO:'全自动托管运行中', SEMI_AUTO:'帮我起草待确认', ADVISORY:'仅提醒' })[mode] || '管家播报在线'
})
const reportHint = computed(() => autopilotState.value + ' · ' + unreadFields.value.length + ' 条未读播报 · ' + pendingTotal.value + ' 项待拍板')
const statusRequests = new Map()
async function readAutonomy(id) {
  const request = Symbol()
  statusRequests.set(id,request)
  const before = spatial.autonomyByField[id]
  try {
    const inbox = await getAutonomyInbox(id)
    if (statusRequests.get(id) === request && before === spatial.autonomyByField[id]) spatial.setAutonomy(id,inbox)
  } catch { /* Keep the last successful status while the service is unavailable. */ }
  finally { if (statusRequests.get(id) === request) statusRequests.delete(id) }
}
watch([() => scopedFields.value.join(','), () => scenarios.revision, () => auth.user?.id, ready, pocket], async (_,previous,cleanup) => {
  let active = true
  cleanup(() => { active = false; statusRequests.clear() })
  if (previous && previous[1] !== scenarios.revision) spatial.autonomyByField = {}
  if (pocket.value || !ready.value || (auth.enabled && !auth.user)) return
  const ids = scopedFields.value.filter(id => selectedField.value || !spatial.autonomyByField[id])
  // MapView already loads the field inboxes for its briefing.
  if (current.value.component === MapView && !selectedField.value) return
  for (let i=0; active && i<ids.length; i+=3) await Promise.all(ids.slice(i,i+3).map(readAutonomy))
})
async function showPocketReport(fieldId) {
  if (fieldChoices.value.some(field => field.id === fieldId)) await chooseField(fieldId)
  activePage.value?.showToday()
}
function onAutonomyBroadcast(item) {
  if (pocket.value) {
    if (item.fieldId === selectedField.value) {
      activePage.value?.broadcast?.(item)
      loadHeader()
    }
    return
  }
  const types = new Set()
  if (['IOT_ALERT','IOT_RECOVERED'].includes(item.kind)) types.add('ALERT_RESOLVE')
  if (['ROUTINE_FLIGHT','NDVI_READY'].includes(item.kind)) types.add('PATROL_MISSION')
  if (['PEST_DETECTION','NDVI_READY','SPRAY_WINDOW_READY'].includes(item.kind)) types.add('PRESCRIPTION_DRAFT')
  if (item.deepLink?.startsWith('#/operations?') && !item.deepLink.includes('prescriptionId=')) types.add('IRRIGATION_TASK')
  refreshAgentContext([...types].map(actionType => ({ actionType, fieldId:item.fieldId })),true)
  if (!copilotOpen.value || drawerField.value?.id !== item.fieldId) readAutonomy(item.fieldId)
}
function openAgentEntry() {
  const id = unreadFields.value[0] ?? pendingFields.value[0]
  if (!id) return openGlobalCopilot()
  openMorningReport(id)
}
function openMorningReport(id) {
  const field = fieldChoices.value.find(f => f.id === id) ?? {id,name:'地块 #'+id}
  openAgent({fieldId:id,field,tab:'autonomy'})
}
const copilotButton = ref(null)
const iotAccessPanel = ref(null)
let returnFocus
let drawerCloseTimer
let headerRequest = 0

const icons = [Location, DataBoard, FirstAidKit, Guide, Document]
async function initialize() {
  bootError.value = ''
  try {
    await auth.initialize()
    ready.value = true
  } catch {
    bootError.value = '无法检查会话，请重试'
  }
}
async function loadFieldChoices() {
  try {
    const entries = []
    let page = 0
    let result
    do {
      result = await getFields({ page: page++, size: 100 })
      entries.push(...result.content)
    } while (page < result.totalPages)
    fieldChoices.value = entries
    loadHeader()
  } catch {
    fieldChoices.value = []
  }
}
async function loadHeader() {
  const request = ++headerRequest
  const id = selectedField.value
  alertCount.value = null
  weather.value = null
  await Promise.allSettled([
    weatherField.value && getWeather(weatherField.value.id).then(value => { if (request === headerRequest) weather.value = value }),
    alertStats({fieldId:id || undefined, source:'all'}).then(value => { if (request === headerRequest) alertCount.value = value.open }),
  ])
}
watch([ready, () => auth.enabled, () => auth.user?.id, () => auth.user?.role], (_, previous, cleanup) => {
  const version = spatial.watchdogRevision + 1
  spatial.$reset()
  unreadFields.value = []
  connection.value = 'connecting'
  spatial.watchdogRevision = version
  if (ready.value && (!auth.enabled || auth.user)) {
    spatial.refreshWatchdogs()
    const poll = setInterval(() => {
      if (!document.hidden && !spatial.watchdogOpen) spatial.refreshWatchdogs()
    }, 60000)
    cleanup(() => clearInterval(poll))
    loadFieldChoices()
    scenarios.load().catch(() => {})
    loadAgronomyReferences().catch(() => {})
    iotSession().then(loadHeader, loadHeader)
  } else {
    drawer.value?.close()
    headerRequest++
    weather.value = null
    resetIotSession()
    fieldChoices.value = []
  }
})
watch(() => scenarios.revision, () => {
  spatial.clearPriorityPins()
  if (ready.value && (!auth.enabled || auth.user)) {
    loadFieldChoices()
    spatial.refreshWatchdogs()
  }
})
watch(() => spatial.spatialDirective, directive => {
  const { flyToFieldId, switchLayer, focusReason } = directive ?? {}
  if (!Number.isSafeInteger(flyToFieldId) || flyToFieldId <= 0 || !/定位|切换.*图层|地图|locate_on_map/i.test(focusReason ?? '')) return
  if (location.hash.split('?')[0] !== '#/fields') {
    const query = new URLSearchParams({ fieldId:String(flyToFieldId) })
    if (switchLayer === 'devices') query.set('devices','1')
    if (switchLayer === 'pest') query.set('pests','1')
    location.hash = '#/fields?' + query
  }
}, { flush:'sync' })
watch(() => spatial.watchdogOpen, open => {
  if (open && !scenarios.scenario) scenarios.load().catch(() => {})
})
watch(() => spatial.notifyWatchdog, (show, _, cleanup) => {
  if (!show) return
  const timer = setTimeout(() => { spatial.notifyWatchdog = false }, 12000)
  cleanup(() => clearTimeout(timer))
})
watch(selectedField, () => { if (ready.value && (!auth.enabled || auth.user)) loadHeader() })
function selectMapField(field) {
  if (!field) {
    selectedField.value = ''
    if (location.hash.startsWith('#/fields')) replaceHashParams({ fieldId: null, lng: null, lat: null })
    return
  }
  const index = fieldChoices.value.findIndex(item => item.id === field.id)
  if (index < 0) fieldChoices.value.push(field)
  else fieldChoices.value[index] = field
  selectedField.value = field.id
  const linked = new URLSearchParams(location.hash.split('?')[1]).get('fieldId')
  if (location.hash.startsWith('#/fields') && linked !== String(field.id)) {
    replaceHashParams({ fieldId: field.id, lng: null, lat: null })
  }
}
function fieldDeleted(id) {
  fieldChoices.value = fieldChoices.value.filter(field => field.id !== id)
  if (selectedField.value === id) selectedField.value = ''
}
async function chooseField(id) {
  if ((id ?? '') === selectedField.value) return
  const route = hash.value
  if (await activePage.value?.canChangeField?.() === false || route !== hash.value) return
  selectedField.value = id ?? ''
  const [path,query]=route.split('?')
  const stale = {
    '#/fields': ['lng','lat'],
    '#/operations': ['prescriptionId','fromPrescriptionId','flightId','create','targetPestCode','mapType'],
    '#/pest': ['detectionId','lat','lng','capture'],
    '#/patrol/overview': ['alertId','deviceId','serial'],
    '#/patrol/devices': ['deviceId','tab'],
    '#/patrol/missions': ['flightId','ndvi','draft'],
  }
  const changes=Object.fromEntries((stale[path] ?? []).map(key=>[key,null]))
  if (path==='#/patrol/overview' && new URLSearchParams(query).has('alertId')) changes.view='alerts'
  replaceHashParams({...changes,fieldId:id || null})
}
function openCopilot() {
  if (drawer.value?.open) {
    closeCopilot()
    return
  }
  if (!drawer.value) return
  returnFocus = document.activeElement
  drawer.value.showModal()
  copilotOpen.value=true
}
function openAgent({ field, fieldId, prompt, tab = 'expert' }) {
  copilotDraft.value = { fieldId, field }
  spatial.drawerTab = tab
  spatial.pendingPrompt = prompt ? { message:prompt, fieldId } : null
  if (!drawer.value?.open) openCopilot()
}
function openPageCopilot({ field, fieldId, prompt, sendNow }) {
  spatial.drawerTab = 'expert'
  const id=field?.id ?? fieldId ?? (fieldChoices.value.length===1 ? fieldChoices.value[0].id : null)
  if (sendNow && id) {
    openAgent({ field:field ?? {id,name:'地块 #'+id}, fieldId:id, prompt })
    return
  }
  copilotDraft.value = { text: prompt, sendNow, fieldId:id, field:field??(id?{id,name:'地块 #'+id}:null) }
  if (!drawer.value?.open) openCopilot()
}
function selectAgentField(id) {
  const draft = copilotDraft.value
  selectedField.value = id
  copilotDraft.value = null
  if (id && draft?.sendNow && !draft.fieldId) spatial.pendingPrompt = {fieldId:id, message:draft.text}
}
function openGlobalCopilot() {
  spatial.drawerTab = 'expert'
  copilotDraft.value=null
  copilotPagePrompt.value=activePage.value?.copilotPrompt?.() ?? ''
  openCopilot()
}
function closeCopilot() {
  const panel = drawer.value
  if (!panel?.open || panel.classList.contains('leaving')) return
  if (matchMedia('(prefers-reduced-motion: reduce)').matches) {
    panel.close()
    return
  }
  panel.classList.add('leaving')
  // Closing the native dialog releases the page even if CSS animations are interrupted.
  drawerCloseTimer = setTimeout(() => {
    if (panel.open) panel.close()
  }, 160)
}
function restoreFocus() {
  copilotOpen.value=false
  clearTimeout(drawerCloseTimer)
  drawer.value?.classList.remove('leaving')
  const target = returnFocus?.isConnected && returnFocus !== document.body ? returnFocus : copilotButton.value
  target?.focus()
}
function shortcuts(event) {
  if(event.key==='Escape'&&mobileNav.value) mobileNav.value=false
  if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k') {
    if (!command.value || event.target.closest?.('input,textarea,[contenteditable=true]')) return
    event.preventDefault()
    command.value.open()
  }
}
function followDrawerLink(event) {
  const link=event.target.closest('a[href^="#/"]')
  if(link&&!link.target&&!event.ctrlKey&&!event.metaKey&&!event.shiftKey) closeCopilot()
}
async function logout() {
  try {
    await auth.logout()
  } catch {
    bootError.value = '无法结束会话，请重试'
  }
}
const fieldRoute = computed(() => {
  if (hash.value.split('?')[0] !== '#/fields') return {}
  const params = new URLSearchParams(hash.value.split('?')[1])
  const linkedField = params.get('fieldId')
  const lng = params.get('lng'), lat = params.get('lat')
  const point = (!linkedField || Number(linkedField) === selectedField.value)
    && lng?.trim() && lat?.trim() && Math.abs(Number(lng)) <= 180 && Math.abs(Number(lat)) <= 90
    ? [Number(lng), Number(lat)] : undefined
  return {
    initialFieldId: selectedField.value || undefined,
    initialDeviceLayer: params.get('devices') === '1',
    initialPestLayer: params.get('pests') === '1',
    initialPestPoint: point,
  }
})
const patrolPage = computed(() => patrolTabs.find(tab => tab.href === hash.value.split('?')[0]))
function compatibleRoute(value) {
  const [path, search] = value.split('?')
  const params = new URLSearchParams(search)
  const device = /^#\/patrol\/devices\/(\d+)$/.exec(path)
  const ndvi = /^#\/patrol\/ndvi\/(\d+)$/.exec(path)
  const sensor = /^#\/sensors\/([^/]+)$/.exec(path)
  let target = path || tabs[0].href
  if (path === '#/prescriptions') {
    target = '#/operations'
  } else if (path === '#/irrigation') {
    target = '#/operations'
    params.set('tab', 'irrigation')
  } else if (device) {
    target = '#/patrol/devices'
    params.set('deviceId', device[1])
  } else if (path === '#/patrol/simulator') {
    target = '#/patrol/devices'
    params.set('source', 'simulated')
  } else if (sensor || ['#/patrol/analytics','#/sensors','#/patrol/sensors/legacy','#/patrol/alerts'].includes(path)) {
    target = '#/patrol/overview'
    if (path.endsWith('/alerts') && !params.has('view')) params.set('view','alerts')
    if (sensor && !params.has('serial')) {
      try { params.set('serial',decodeURIComponent(sensor[1])) }
      catch { params.set('serial',sensor[1]) }
    }
  } else if (ndvi || ['#/patrol','#/patrol/flights','#/patrol/ndvi'].includes(path)) {
    target = '#/patrol/missions'
    if (path.includes('/flights') || path.includes('/ndvi')) params.set('view','flights')
    if (ndvi) params.set('flightId',ndvi[1])
    if (path === '#/patrol/ndvi') params.set('ndvi','1')
  }
  return target === path ? value : target + (params.size ? '?' + params : '')
}
const knowledgeChunks = computed(() => hash.value.split('?')[0] === '#/knowledge/chunks')
const current = computed(() => {
  const path = patrolPage.value ? '#/patrol/overview' : knowledgeChunks.value ? '#/knowledge' : hash.value.split('?')[0]
  return tabs.find(tab => tab.href === path) ?? tabs[0]
})
function updateHash() {
  mobileNav.value=false
  const route = compatibleRoute(window.location.hash)
  if (route !== window.location.hash) history.replaceState(history.state, '', route)
  const [previousPath, previousQuery] = hash.value.split('?')
  hash.value = route
  const id = new URLSearchParams(hash.value.split('?')[1]).get('fieldId')
  if (id && /^[0-9]+$/.test(id)) selectedField.value = Number(id)
  else if (route.split('?')[0] === '#/fields' && previousPath === '#/fields'
      && new URLSearchParams(previousQuery).has('fieldId')) selectedField.value = ''
  if (patrolPage.value) patrolExpanded.value = true
}
onMounted(() => {
  updateHash()
  initialize()
  window.addEventListener('hashchange', updateHash)
  window.addEventListener('keydown', shortcuts)
})
onBeforeUnmount(() => {
  clearTimeout(drawerCloseTimer)
  statusRequests.clear()
  window.removeEventListener('hashchange', updateHash)
  window.removeEventListener('keydown', shortcuts)
})
</script>

<template>
  <ErrorRetry v-if="bootError && !ready" :message="bootError" @retry="initialize" />
  <EmptyState v-else-if="!ready" message="正在检查会话" />
  <LoginView v-else-if="auth.enabled && !auth.user" />
  <template v-else-if="pocket">
    <PocketFieldView ref="activePage" :field-id="selectedField || undefined" :fields="fieldChoices"
      :weather="weather" @update:field-id="chooseField" @refresh="refreshAgentContext" />
    <AgentAutopilotToast ref="autopilot" :key="auth.user?.id ?? 'local'" :field-id="selectedField || undefined"
      @event="onAutonomyBroadcast" @report="showPocketReport" @connection="connection=$event" />
  </template>
  <div v-else class="bp-shell" :class="{ compact: collapsed, 'command-mode': dark && current.component === MapView }">
    <nav class="bp-sidebar" :class="{'mobile-open':mobileNav}" aria-label="模块导航">
      <div class="forest-brand">
        <span class="forest-mark"><MapLocation aria-hidden="true" /></span>
        <div class="bp-nav-label"><strong>花生种植</strong><small>精准服务平台</small></div>
        <span class="mobile-current">{{ patrolPage?.title??current.title }}</span>
        <button class="forest-toggle" type="button" :aria-expanded="!collapsed" aria-label="折叠或展开导航" @click="collapsed = !collapsed">
          <component :is="collapsed ? Expand : Fold" aria-hidden="true" />
        </button>
        <button class="mobile-nav-toggle" type="button" :aria-expanded="mobileNav" aria-controls="forest-links"
          :aria-label="mobileNav?'关闭模块菜单':'打开模块菜单'" @click="mobileNav=!mobileNav">
          <component :is="mobileNav?Close:Menu" aria-hidden="true" />
        </button>
      </div>
      <button v-if="mobileNav" class="mobile-nav-scrim" type="button" aria-label="关闭模块菜单" @click="mobileNav=false" />
      <div id="forest-links" class="forest-links" @click="event=>{if(event.target.closest('a'))mobileNav=false}">
        <template v-for="(tab, index) in tabs" :key="tab.href">
          <div class="forest-link-group">
            <div class="forest-primary" :class="{ active: tab === current }">
              <a :href="tab.href" :title="tab.title" :aria-current="tab === current && !patrolPage ? 'page' : undefined">
                <component :is="icons[index]" aria-hidden="true" /><span class="bp-nav-label">{{ tab.title }}</span>
              </a>
              <button v-if="index === 1" class="forest-branch" type="button" aria-label="巡田与物联网子菜单"
                      :aria-expanded="patrolExpanded && !collapsed" aria-controls="patrol-tree"
                      @click="collapsed ? (collapsed = false, patrolExpanded = true) : (patrolExpanded = !patrolExpanded)">
                <ArrowDown aria-hidden="true" />
              </button>
            </div>
            <Transition name="forest-tree">
              <div v-if="index === 1 && patrolExpanded && !collapsed" id="patrol-tree" class="forest-subnav" aria-label="智能巡田导航">
                <a v-for="child in patrolTabs" :key="child.href" :href="child.href"
                   :aria-current="child === patrolPage ? 'page' : undefined">{{ child.title }}</a>
              </div>
            </Transition>
          </div>
        </template>
        <a class="pocket-entry" :href="pocketLink" title="地头极速版"><Iphone /><span class="bp-nav-label">地头极速版</span></a>
      </div>
    </nav>
    <div class="bp-content">
      <header class="bp-top">
        <span class="bp-breadcrumb">{{ current.title }}<template v-if="patrolPage"> / {{ patrolPage.title }}</template></span>
        <div class="bp-controls">
          <a class="bp-control pocket-launch" :href="pocketLink" title="地头极速版" aria-label="地头极速版"><Iphone /></a>
          <IotAccessPanel v-if="!auth.enabled" ref="iotAccessPanel" @changed="loadHeader" />
          <el-select v-if="!knowledgeChunks" :model-value="selectedField" class="bp-field-chooser" aria-label="全局地块"
                     placeholder="全部地块" filterable :persistent="false" @change="chooseField">
            <el-option label="全部地块" value="" />
            <el-option v-for="field in fieldChoices" :key="field.id" :value="field.id" :label="field.name" />
          </el-select>
          <a v-if="selectedField && current.component!==MapView && !knowledgeChunks" class="bp-control bp-field-map"
             :href="'#/fields?fieldId='+selectedField" aria-label="在农田一张图定位此地块" title="在农田一张图定位此地块"><MapLocation aria-hidden="true" /></a>
          <WeatherCapsule :field="weatherField" :weather="weather" />
          <ScenarioCapsule v-if="!auth.enabled || auth.user?.role === 'ADMIN'" />
          <NotificationCapsule :field-id="selectedField || undefined" :count="alertCount" />
          <button ref="copilotButton" class="bp-control agent-entry" type="button" aria-haspopup="dialog"
            :title="reportHint" :aria-label="'Agri-Agent · '+reportHint" @click="openAgentEntry">
            <span class="agent-light" :class="{online:connection==='live'}" aria-hidden="true"></span>
            <ChatDotRound aria-hidden="true" /><span class="copilot-button-label">Agri-Agent</span><span class="copilot-mobile-label">Agent</span>
            <span v-if="reportCount" class="agent-badge">{{ reportCount > 99 ? '99+' : reportCount }}</span>
          </button>
          <button v-if="auth.user" class="bp-control" type="button" aria-label="退出登录" @click="logout">
            <span class="bp-role">{{ roleLabel }}</span>
            <SwitchButton aria-hidden="true" />
          </button>
        </div>
        <AgentAutopilotToast ref="autopilot" :key="auth.user?.id ?? 'local'" :field-id="selectedField || undefined"
          @event="onAutonomyBroadcast" @report="openMorningReport" @unread="unreadFields=$event" @connection="connection=$event" />
      </header>
      <ErrorRetry v-if="bootError" :message="bootError" @retry="logout" />
      <div class="bp-grid" :class="{ 'is-map': current.component === MapView, 'is-chat': current.href === '#/knowledge' && !knowledgeChunks }">
        <component v-if="patrolPage" ref="activePage" :is="patrolPage.component" :key="patrolPage.href" :route="hash" :field-id="selectedField || undefined" :field-choices="fieldChoices" @alerts-changed="loadHeader" @request-iot-access="iotAccessPanel?.show()" @copilot="openPageCopilot" />
        <MapView v-else-if="current.component === MapView" ref="mapView" v-bind="fieldRoute" :dark="dark"
                 @toggle-theme="dark = !dark" @field-change="selectMapField" @field-deleted="fieldDeleted" @copilot="openPageCopilot" @consult="runCommand" @open-agent="openAgent" />
        <component v-else-if="current.href === '#/knowledge'" ref="activePage" :is="current.component" @copilot="openPageCopilot"
                   :field-id="selectedField || undefined" :fields="fieldChoices" :route="hash" @open-agent="openAgent" />
        <component v-else-if="current.href === '#/pest'" ref="activePage" :is="current.component" :route="hash"
                   :field-id="selectedField || undefined" :field-choices="fieldChoices" @copilot="openPageCopilot" />
        <component v-else-if="current.href === '#/operations'" ref="activePage" :is="current.component" :route="hash"
                   :field-id="selectedField || undefined" :field-choices="fieldChoices" @copilot="openPageCopilot"
                   @update:field-id="selectedField = $event ?? ''" />
        <component v-else ref="activePage" :is="current.component" @copilot="openPageCopilot" />
        <SpatialCommandBar ref="command" :map-active="current.component===MapView" @submit="runCommand" />
        <Transition name="agent-fade">
          <button v-if="spatial.notifyWatchdog && !copilotOpen" class="watchdog-notice"
            @click="runCommand(); spatial.watchdogOpen=true">主动哨兵已命中并为您起草审批单，点击查看</button>
        </Transition>
      </div>
    </div>
    <dialog id="copilot-drawer" ref="drawer" class="bp-drawer" :class="{'is-dark':dark}" aria-labelledby="copilot-title" @click="followDrawerLink"
      @cancel.prevent="closeCopilot" @close="restoreFocus">
      <div class="bp-drawer-head">
        <div class="copilot-brand-icon"><ChatDotRound aria-hidden="true" /></div>
        <div class="copilot-title"><h2 id="copilot-title">Agri-Agent</h2><p>花生田间智能管家</p></div>
        <button type="button" class="bp-control" aria-label="关闭 Agri-Agent" autofocus @click="closeCopilot"><Close /></button>
      </div>
      <CopilotConversation @read="autopilot?.readField($event)" :open="copilotOpen" :field="drawerField" :fields="fieldChoices" :draft="copilotDraft" @refresh="refreshAgentContext"
        :page-prompt="copilotDraft ? undefined : copilotPagePrompt" @select="selectAgentField" @close="closeCopilot" />
    </dialog>
  </div>
</template>

<style scoped>
.agent-entry { position:relative }
.agent-light { width:8px; height:8px; flex:none; border-radius:50%; background:#b98b3e }
.agent-light.online { background:#17a45c }
.agent-badge { position:absolute; top:-6px; right:-6px; min-width:19px; padding:0 5px; border-radius:15px; background:#c34d22; color:white; font:700 12px/19px system-ui; box-shadow:0 0 0 2px white }
@media(prefers-reduced-motion:no-preference) {
  .agent-light.online { animation:agent-pulse 2.6s ease-out infinite }
  @keyframes agent-pulse { from { box-shadow:0 0 0 0 #20ad6066 } 75%,to { box-shadow:0 0 0 5px #20ad6000 } }
}
</style>
