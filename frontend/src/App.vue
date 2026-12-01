<script setup>
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowDown, Bell, ChatDotRound, Close, DataBoard, Document, Expand, Fold, Location, MapLocation, SwitchButton } from '@element-plus/icons-vue'
import { useAuthStore } from './stores/auth'
import { getFields, getWeather } from './api/fields'
import { alertStats } from './api/iot'
import LoginView from './views/LoginView.vue'
import CopilotConversation from './components/CopilotConversation.vue'
import EmptyState from './components/common/EmptyState.vue'
import ErrorRetry from './components/common/ErrorRetry.vue'
import MapView from './views/MapView.vue'

const tabs = [
  { href: '#/fields', title: '农田管理', component: MapView },
  { href: '#/patrol/overview', title: '巡田与物联网' },
  { href: '#/knowledge', title: '知识问答', component: defineAsyncComponent(() => import('./views/KnowledgeChat.vue')) },
  { href: '#/knowledge/chunks', title: '知识库管理', component: defineAsyncComponent(() => import('./views/ChunkAdmin.vue')) },
]
const FlightList = defineAsyncComponent(() => import('./views/FlightList.vue'))
const SensorDashboard = defineAsyncComponent(() => import('./views/SensorDashboard.vue'))
const patrolTabs = [
  { href: '#/patrol/overview', title: '监测总览', component: defineAsyncComponent(() => import('./views/IotOverview.vue')) },
  { href: '#/patrol/devices', title: '设备管理', component: defineAsyncComponent(() => import('./views/DeviceManagement.vue')) },
  { href: '#/patrol/simulator', title: '模拟设备实验室', component: defineAsyncComponent(() => import('./views/SimulatorLab.vue')) },
  { href: '#/patrol/alerts', title: '告警中心', component: defineAsyncComponent(() => import('./views/AlertCenter.vue')) },
  { href: '#/patrol', title: '巡田任务', component: defineAsyncComponent(() => import('./views/PatrolTask.vue')) },
  { href: '#/patrol/flights', title: '飞行记录', component: FlightList },
  { href: '#/patrol/ndvi', title: 'NDVI 监测', component: FlightList, props: { ndviOnly: true } },
  { href: '#/sensors', title: '传感器监测', component: defineAsyncComponent(() => import('./views/SensorMonitoring.vue')) },
  { href: '#/patrol/sensors/legacy', title: '旧传感器趋势', component: SensorDashboard },
]

const hash = ref(window.location.hash)
const auth = useAuthStore()
const ready = ref(false)
const bootError = ref('')
const collapsed = ref(false)
const patrolExpanded = ref(true)
const dark = ref(false)
const selectedField = ref('')
const fieldChoices = ref([])
const copilotField = computed(() => fieldChoices.value.find(field => field.id === selectedField.value))
const weather = ref(null)
const alertCount = ref(null)
const drawer = ref(null)
const copilotButton = ref(null)
let returnFocus
let drawerCloseTimer
let headerRequest = 0

const icons = [Location, DataBoard, ChatDotRound, Document]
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
    id && getWeather(id).then(value => { if (request === headerRequest) weather.value = value }),
    alertStats(id ? { fieldId: id } : {}).then(value => { if (request === headerRequest) alertCount.value = value.open }),
  ])
}
watch(() => ready.value && (!auth.enabled || !!auth.user), value => {
  if (value) {
    loadFieldChoices()
    loadHeader()
  } else {
    drawer.value?.close()
    fieldChoices.value = []
  }
})
watch(selectedField, () => { if (ready.value && (!auth.enabled || auth.user)) loadHeader() })
function selectMapField(field) {
  const index = fieldChoices.value.findIndex(item => item.id === field.id)
  if (index < 0) fieldChoices.value.push(field)
  else fieldChoices.value[index] = field
  selectedField.value = field.id
}
function fieldDeleted(id) {
  fieldChoices.value = fieldChoices.value.filter(field => field.id !== id)
  if (selectedField.value === id) selectedField.value = ''
}
function chooseField() {
  if (!patrolPage.value && current.value.component === MapView) {
    window.location.hash = selectedField.value ? '#/fields?fieldId=' + selectedField.value : '#/fields'
  }
}
function openCopilot() {
  if (drawer.value?.open) {
    closeCopilot()
    return
  }
  if (!drawer.value) return
  returnFocus = document.activeElement
  drawer.value.showModal()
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
  clearTimeout(drawerCloseTimer)
  drawer.value?.classList.remove('leaving')
  const target = returnFocus?.isConnected && returnFocus !== document.body ? returnFocus : copilotButton.value
  target?.focus()
}
function shortcuts(event) {
  if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k') {
    event.preventDefault()
    openCopilot()
  }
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
  const id = params.get('fieldId')
  return { initialFieldId: /^\d+$/.test(id) ? Number(id) : selectedField.value || undefined, initialDeviceLayer: params.get('devices') === '1' }
})
const NdviMap = defineAsyncComponent(() => import('./views/NdviMap.vue'))
const DeviceDetail = defineAsyncComponent(() => import('./views/PatrolDeviceDetail.vue'))
const ndviFlight = computed(() => /^#\/patrol\/ndvi\/(\d+)$/.exec(hash.value)?.[1])
const deviceId = computed(() => /^#\/patrol\/devices\/(\d+)$/.exec(hash.value.split('?')[0])?.[1])
const sensorSerial = computed(() => /^#\/sensors\/([A-Za-z0-9_-]{1,64})$/.exec(hash.value)?.[1])
const patrolPage = computed(() => {
  const route = ndviFlight.value ? '#/patrol/ndvi' : deviceId.value ? '#/patrol/devices'
    : sensorSerial.value ? '#/patrol/sensors/legacy' : hash.value.split('?')[0]
  return patrolTabs.find(tab => tab.href === route)
})
const current = computed(() => tabs.find(tab => tab.href === (patrolPage.value ? '#/patrol/overview' : hash.value.split('?')[0])) ?? tabs[0])
function updateHash() {
  hash.value = window.location.hash
  const id = new URLSearchParams(hash.value.split('?')[1]).get('fieldId')
  if (id && /^[0-9]+$/.test(id)) selectedField.value = Number(id)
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
  window.removeEventListener('hashchange', updateHash)
  window.removeEventListener('keydown', shortcuts)
})
</script>

<template>
  <ErrorRetry v-if="bootError && !ready" :message="bootError" @retry="initialize" />
  <EmptyState v-else-if="!ready" message="正在检查会话" />
  <LoginView v-else-if="auth.enabled && !auth.user" />
  <div v-else class="bp-shell" :class="{ compact: collapsed, 'command-mode': dark && current.component === MapView }">
    <nav class="bp-sidebar" aria-label="模块导航">
      <div class="forest-brand">
        <span class="forest-mark"><MapLocation aria-hidden="true" /></span>
        <div class="bp-nav-label"><strong>花生种植</strong><small>精准服务平台</small></div>
        <button class="forest-toggle" type="button" :aria-expanded="!collapsed" aria-label="折叠或展开导航" @click="collapsed = !collapsed">
          <component :is="collapsed ? Expand : Fold" aria-hidden="true" />
        </button>
      </div>
      <div class="forest-links">
        <template v-for="(tab, index) in tabs" :key="tab.href">
          <div class="forest-link-group">
            <div class="forest-primary" :class="{ active: tab === current }">
              <a :href="tab.href" :title="tab.title" :aria-current="tab === current && !patrolPage ? 'page' : undefined">
                <component :is="icons[index]" aria-hidden="true" /><span class="bp-nav-label">{{ index === 0 ? '农田一张图' : tab.title }}</span>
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
      </div>
    </nav>
    <div class="bp-content">
      <header class="bp-top">
        <span class="bp-breadcrumb">{{ current.title }}<template v-if="patrolPage"> / {{ patrolPage.title }}</template></span>
        <div class="bp-controls">
          <el-select v-model="selectedField" class="bp-field-chooser" aria-label="全局地块"
                     placeholder="全部地块" filterable :persistent="false" @change="chooseField">
            <el-option label="全部地块" value="" />
            <el-option v-for="field in fieldChoices" :key="field.id" :value="field.id" :label="field.name" />
          </el-select>
          <span class="bp-weather" :title="weather ? '气象站最近观测 ' + weather.time : undefined">
            {{ weather ? weather.value.toFixed(1) + ' °C · 气象站' : '天气暂无' }}
          </span>
          <a class="bp-control" href="#/patrol/alerts" aria-label="告警中心">
            <Bell aria-hidden="true" /><span v-if="alertCount !== null" class="bp-alert-count">{{ alertCount }}</span>
          </a>
          <button ref="copilotButton" class="bp-control" type="button" aria-haspopup="dialog" @click="openCopilot">
            <ChatDotRound aria-hidden="true" />Agri-Copilot
          </button>
          <button v-if="auth.user" class="bp-control" type="button" aria-label="退出登录" @click="logout">
            <SwitchButton aria-hidden="true" />
          </button>
        </div>
      </header>
      <ErrorRetry v-if="bootError" :message="bootError" @retry="logout" />
      <div class="bp-grid" :class="{ 'is-map': current.component === MapView }">
        <template v-if="patrolPage">
          <NdviMap v-if="ndviFlight" :key="ndviFlight" :flight-id="ndviFlight" />
          <DeviceDetail v-else-if="deviceId" :key="hash" :device-id="deviceId" />
          <SensorDashboard v-else-if="sensorSerial" :key="sensorSerial" :initial-serial="sensorSerial" />
          <component v-else :is="patrolPage.component" :key="patrolPage.href" v-bind="patrolPage.props" />
        </template>
        <MapView v-else-if="current.component === MapView" v-bind="fieldRoute" :key="hash" :dark="dark"
                 @toggle-theme="dark = !dark" @field-change="selectMapField" @field-deleted="fieldDeleted" />
        <component v-else-if="current.href === '#/knowledge'" :is="current.component"
                   :field-id="selectedField || undefined" :fields="fieldChoices" @update:field-id="selectedField = $event" />
        <component v-else :is="current.component" />
      </div>
    </div>
    <dialog ref="drawer" class="bp-drawer" aria-labelledby="copilot-title" @cancel.prevent="closeCopilot" @close="restoreFocus">
      <div class="bp-drawer-head">
        <div class="copilot-brand-icon"><ChatDotRound aria-hidden="true" /></div>
        <div class="copilot-title"><h2 id="copilot-title">Agri-Copilot</h2><p>农艺问答模式 · 模块七将解锁自动执行</p></div>
        <button type="button" class="bp-control" aria-label="关闭 Copilot" autofocus @click="closeCopilot"><Close /></button>
      </div>
      <CopilotConversation :field="copilotField" />
    </dialog>
  </div>
</template>
