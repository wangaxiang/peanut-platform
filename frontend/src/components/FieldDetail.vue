<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElButton, ElDropdown, ElDropdownMenu, ElDropdownItem, ElPagination } from 'element-plus'
import {
  Aim, ArrowRight, Box, CircleCheck, Close, Collection, Crop, DataAnalysis,
  DataBoard, MoreFilled, Document, FirstAidKit, MagicStick, PartlyCloudy,
  Sunny, Umbrella, WarningFilled,
} from '@element-plus/icons-vue'
import { getFieldSummary } from '../api/fields'
import { useScenarioStore } from '../stores/scenario'
import PeanutAgronomyRadar from './PeanutAgronomyRadar.vue'
import SeasonStoryboardDrawer from './SeasonStoryboardDrawer.vue'
import FieldMemoryPopover from './FieldMemoryPopover.vue'
import { alertStats } from '../api/iot'
import { getPestOverview } from '../api/pest'
import { operationsLink, statuses } from '../api/prescriptions'
import { displayActor, formatFarmRemark, parseFarmRemark } from '../api/irrigation'
import { isStaleSample, moistureStatusFromFc, sampleAge, shanghaiDate } from '../api/agronomy'

const props = defineProps({
  field: Object,
  prescription: Object,
  events: Array,
  total: Number,
  page: Number,
  loading: Boolean,
  error: String,
  canWrite: Boolean,
  canDelete: Boolean,
})
const emit = defineEmits(['close', 'edit', 'add-event', 'change-page', 'delete', 'edit-event', 'delete-event', 'copilot'])

const scenarios = useScenarioStore()
const activeTab = ref('live')
const bodyEl = ref(null)
const snapshot = ref(null)
const storyboardOpen = ref(false)
const memory = ref(null)
const moreMenu = ref(null)
const menuOpen = ref(false)
function closeMenu(event) {
  if (!menuOpen.value) return
  event.stopPropagation()
  moreMenu.value?.handleClose()
}
function moreAction(action) {
  if (action === 'memory') memory.value?.open()
  if (action === 'story') storyboardOpen.value = true
  if (action === 'edit' && props.canWrite) emit('edit')
  if (action === 'delete' && props.canDelete) emit('delete')
}
const unavailable = ref(false)
const pestCount = ref(null)
const latestPest = ref(null)
const pestLink = computed(() => {
  const detection = latestPest.value?.id
  return '#/pest?fieldId=' + props.field.id + (detection ? '&detectionId=' + detection : '')
})
const iotCount = ref(null)
let request = 0
let timer

const stages = ['出苗期', '苗期', '花针期', '结荚期', '饱果期', '收获期']
const sourceLabels = {
  gdd: '有效积温推算',
  days: '播后天数推算',
  manual: '人工校正',
  calibration_floor: '校正已到期 · 按上一校正生育期保底',
  harvest: '已记录收获',
  scenario: '演练生育期',
}
const now = ref(Date.now())
const stageIndex = computed(() =>
  props.field?.growthStageSource === 'harvest'
    ? stages.length - 1
    : stages.indexOf(props.field?.currentGrowthStage),
)
const stageBadgeText = computed(() => {
  if (!props.field) return ''
  if (props.field.daysAfterSow < 0) return `距播期 ${-props.field.daysAfterSow} 天`
  return props.field.currentGrowthStage === '未播种' ? '待播种' : props.field.currentGrowthStage
})
const areaText = computed(() =>
  props.field?.areaMu != null
    ? `${Number(props.field.areaMu).toLocaleString('zh-CN', { maximumFractionDigits: 2 })} 亩`
    : '',
)
const metrics = computed(() => snapshot.value?.metrics)
const forecast = computed(() => snapshot.value?.forecast)
const days = computed(() => forecast.value?.days?.slice(0, 3) ?? [])
const today = computed(() => {
  void now.value
  return scenarios.scenario?.simulatedDate ?? shanghaiDate()
})
const moisture = computed(() => moistureStatusFromFc(metrics.value?.relativeFcPct, props.field?.currentGrowthStage))
const sampleText = time =>
  scenarios.scenario?.active
    ? '演练采样'
    : sampleAge(time, now.value) + (time && isStaleSample(time, now.value) ? ' · 已过期' : '')
const sourceTag = source => (source === 'scenario' ? '演练' : source === 'simulated' ? '模拟' : '')
const ndvi = computed(() => metrics.value?.ndviStats)
const sourceSummary = computed(() => {
  const m = metrics.value
  if (scenarios.scenario?.active) return '演练'
  return m?.moistureSource === 'simulated' || m?.soilTempSource === 'simulated' || m?.ndviSimulated ? '模拟' : ''
})
const moistureHint = computed(() => {
  const status = moisture.value
  const m = metrics.value
  return [status ? '适宜 ' + status.min + '–' + status.max + '% FC' : '相对含水量 % FC',
    sourceTag(m?.moistureSource), sampleText(m?.moistureAt)].filter(Boolean).join(' · ')
})
const temperatureHint = computed(() => metrics.value?.soilTempC == null ? '暂无地温数据'
  : [sourceTag(metrics.value.soilTempSource) || '地温实测', sampleText(metrics.value.soilTempAt)].join(' · '))
const dayLabel = date => {
  const offset = (Date.parse(date) - Date.parse(today.value)) / 86400000
  return ['今日','明日','后日'][offset] ?? date.slice(5)
}
defineExpose({refreshAgentContext:refresh})
const ndviRing = computed(() => {
  const { red_pct: red, yellow_pct: yellow, green_pct: green } = ndvi.value ?? {}
  if (![red, yellow, green].every(v => Number.isFinite(v) && v >= 0) || red + yellow + green <= 0) return undefined
  const total = red + yellow + green
  const p = (red / total) * 100
  const q = ((red + yellow) / total) * 100
  return `conic-gradient(#d36859 0 ${p}%, #e9b557 ${p}% ${q}%, #4ba777 ${q}% 100%)`
})
const display = (value, digits = 0) => {
  if (!Number.isFinite(value)) return '—'
  const rounded = Number(value.toFixed(digits))
  return (Object.is(rounded, -0) ? 0 : rounded).toFixed(digits)
}
const weatherIcon = day => (day.condition?.includes('雨') ? Umbrella : day.condition === '晴' ? Sunny : PartlyCloudy)

const hasRisk = computed(() => (pestCount.value ?? 0) > 0 || (iotCount.value ?? 0) > 0)
const rxLink = computed(() => operationsLink(props.field.id, props.prescription?.id
  ? { tab:'studio', prescriptionId:props.prescription.id }
  : { tab:'studio', create:1 }))
const alertLink = computed(() => '#/patrol/analytics?view=alerts&fieldId=' + props.field.id + '&status=open')

const quickTools = computed(() => {
  const id = props.field?.id
  if (!id) return []
  return [
    { label: '处方工作室', href: operationsLink(id, { tab:'studio' }), icon: DataBoard },
    { label: '病虫害防控', href: pestLink.value, icon: FirstAidKit, badge: pestCount.value || 0 },
    { label: '无人机巡田', href: `#/patrol/missions?fieldId=${id}`, icon: Aim },
    { label: '设备台账', href: `#/patrol/devices?fieldId=${id}`, icon: Box },
    { label: '环境曲线', href: `#/patrol/analytics?fieldId=${id}`, icon: DataAnalysis, badge: iotCount.value || 0 },
    { label: '生长周报', href: `#/knowledge?fieldId=${id}&report=1`, icon: Document },
  ]
})

async function refresh() {
  const current = ++request
  const id = props.field?.id
  if (!id) return
  alertStats({ fieldId: id })
    .then(result => {
      if (current === request) iotCount.value = result.open
    })
    .catch(() => {
      if (current === request) iotCount.value = null
    })
  getPestOverview(id)
    .then(result => {
      if (current !== request) return
      const { stats } = result
      pestCount.value = stats.pending_count ?? stats.pending_real_count
      latestPest.value = { id: stats.latest_pending_id, name: stats.latest_pending_name, rxId: stats.latest_auto_prescription_id }
    })
    .catch(() => {
      if (current === request) pestCount.value = null
    })
  try {
    const result = await getFieldSummary(id)
    if (current === request) {
      snapshot.value = result
      unavailable.value = false
    }
  } catch {
    if (current === request) unavailable.value = true
  }
}

function diagnose() {
  const row = metrics.value
  const source = (value, time) =>
    [value === 'scenario' ? '演练情景' : value === 'simulated' ? '模拟数据' : '实测', sampleText(time)]
      .filter(Boolean)
      .join(' · ')
  const context = [
    `地块：${props.field.name}，生育期：${props.field.currentGrowthStage}`,
    row?.relativeFcPct != null
      ? `最新墒情：${display(row.relativeFcPct, 1)}% FC（${source(row.moistureSource, row.moistureAt)}）`
      : '最新墒情暂无',
    row?.soilTempC != null
      ? `最新地温：${display(row.soilTempC, 1)} °C（${source(row.soilTempSource, row.soilTempAt)}）`
      : '最新地温暂无',
    ndvi.value?.mean != null
      ? `NDVI：${display(ndvi.value.mean, 2)}（${source(row.moistureSource === 'scenario' ? 'scenario' : row.ndviSimulated ? 'simulated' : 'real', row.ndviAt)}）`
      : 'NDVI 暂无',
    `活动 IoT 告警：${iotCount.value ?? '暂无'}，待处置病虫害：${pestCount.value ?? '暂无'}`,
    days.value.length
      ? `天气摘要：${days.value.map(day => `${day.date} ${day.condition} ${display(day.lowC)}～${display(day.highC)} °C`).join('；')}`
      : '天气预报暂无',
    ...(forecast.value?.tips?.length ? [`天气提示：${forecast.value.tips.join('；')}`] : []),
  ]
  emit('copilot', {
    field: props.field,
    prompt: `请诊断此地块，优先给出现场核查和近期农事建议，区分模拟与实测。\n${context.join('\n')}`,
  })
}

watch(
  [() => props.field?.id, () => props.field?.updatedAt, () => props.field?.currentGrowthStage, () => scenarios.revision],
  ([id], [previous]) => {
    if (id !== previous) {
      moreMenu.value?.handleClose()
      storyboardOpen.value = false
      snapshot.value = null
      pestCount.value = null
      latestPest.value = null
      iotCount.value = null
      activeTab.value = 'live'
    }
    unavailable.value = false
    refresh()
  },
  { immediate: true },
)

watch(activeTab, () => {
  if (bodyEl.value) bodyEl.value.scrollTop = 0
})

onMounted(() => {
  timer = setInterval(() => {
    now.value = Date.now()
    if (!document.hidden) refresh()
  }, 30000)
})
onBeforeUnmount(() => {
  request++
  clearInterval(timer)
})

const types = {
  sow: { text: '播种', icon: '●' },
  fertilize: { text: '施肥', icon: '✚' },
  spray: { text: '打药', icon: '✦' },
  harvest: { text: '收获', icon: '◆' },
  irrigate: { text: '灌溉', icon: '◉' },
  inspect: { text: '巡检', icon: Aim },
  clearing: { text: '清棵蹲苗', icon: Crop },
  drain: { text: '清沟排涝', icon: Crop },
  growth_control: { text: '化控防旺长', icon: CircleCheck },
  foliar_calcium: { text: '追钙与叶面肥', icon: Collection },
  mulch_weed: { text: '起垄除草覆膜', icon: Box },
  drying: { text: '晾晒归仓', icon: Sunny },
}
</script>

<template>
  <aside v-if="field" class="field-detail" aria-label="地块详情">
    <header class="detail-header fd-header">
      <div class="fd-head-top">
        <h2 :title="field.name">{{ field.name }}</h2>
        <div class="fd-actions" @keydown.esc="closeMenu">
          <el-dropdown ref="moreMenu" trigger="click" :teleported="false" placement="bottom-end"
            @visible-change="menuOpen = $event" @command="moreAction">
            <button type="button" class="fd-icon" title="更多操作" aria-label="更多操作">
              <MoreFilled aria-hidden="true" /><i v-if="memory?.count" />
            </button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="memory">地块记忆 ({{ memory?.count ?? 0 }})</el-dropdown-item>
                <el-dropdown-item command="story">一季故事线</el-dropdown-item>
                <el-dropdown-item v-if="canWrite" command="edit">编辑地块档案</el-dropdown-item>
                <el-dropdown-item v-if="canDelete" command="delete" divided><span class="fd-danger">删除地块</span></el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
          <button type="button" class="fd-icon" title="关闭地块详情" aria-label="关闭地块详情" @click="$emit('close')">
            <Close aria-hidden="true" />
          </button>
        </div>
      </div>
      <div class="fd-head-meta">
        <span v-if="field.variety" :title="field.variety">{{ field.variety }}</span>
        <span v-if="areaText">{{ areaText }}</span>
        <strong v-if="stageBadgeText">{{ stageBadgeText }}</strong>
        <small v-if="sourceSummary">{{ sourceSummary }}</small>
      </div>
      <nav class="fd-tabs" role="tablist" aria-label="地块信息分区">
        <button type="button" role="tab" :aria-selected="activeTab === 'live'" :class="{ active: activeTab === 'live' }" @click="activeTab = 'live'">
          实况
        </button>
        <button type="button" role="tab" :aria-selected="activeTab === 'agronomy'" :class="{ active: activeTab === 'agronomy' }" @click="activeTab = 'agronomy'">
          农艺
        </button>
        <button type="button" role="tab" :aria-selected="activeTab === 'records'" :class="{ active: activeTab === 'records' }" @click="activeTab = 'records'">
          档案 <small class="fd-tab-count">{{ total ?? 0 }}</small>
        </button>
      </nav>
    </header>

    <!-- 中间滚动正文 -->
    <div ref="bodyEl" class="detail-body fd-body">
      <!-- ==================== 页签 1：实况 ==================== -->
      <div v-if="activeTab === 'live'" class="fd-pane" role="tabpanel">
        <div v-if="hasRisk" class="fd-banner">
          <WarningFilled aria-hidden="true" />
          <div>
            <a v-if="pestCount > 0" :href="pestLink">
              {{ latestPest?.name ? '检出「' + latestPest.name + '」（' + pestCount + ' 处）' : pestCount + ' 条待处置病虫害' }}<strong v-if="latestPest?.rxId"> · 已备方案</strong>
            </a>
            <a v-if="iotCount > 0" :href="alertLink">{{ iotCount }} 条设备告警</a>
          </div>
          <a class="fd-view" :href="pestCount > 0 ? pestLink : alertLink">查看 →</a>
        </div>
        <p v-if="unavailable" class="fd-retry" role="status">
          暂时无法读取田间读数 <button type="button" class="text-button" @click="refresh">重试</button>
        </p>
        <div class="fd-metric-grid" aria-label="核心体征">
          <div class="fd-tile" :title="moistureHint">
            <div>墒情<span v-if="moisture" :data-tone="moisture.tone">{{ {dry:'偏干',wet:'偏湿',normal:'适宜'}[moisture.tone] }}</span></div>
            <strong>{{ display(metrics?.relativeFcPct, 1) }}<small v-if="metrics?.relativeFcPct != null">%</small></strong>
          </div>
          <div class="fd-tile" :title="temperatureHint">
            <div>地温</div>
            <strong>{{ display(metrics?.soilTempC, 1) }}{{ metrics?.soilTempC != null ? '°' : '' }}</strong>
          </div>
          <a class="fd-tile" :href="'#/patrol/missions?fieldId=' + field.id + '&view=flights'"
            :title="ndvi?.mean != null ? sampleText(metrics.ndviAt) : '暂无长势数据，前往无人机巡田'">
            <div>NDVI<i v-if="ndviRing" :style="{background:ndviRing}" aria-hidden="true"></i></div>
            <strong>{{ display(ndvi?.mean, 2) }}</strong>
          </a>
        </div>
        <a class="fd-rx" :href="rxLink">
          <strong>精准处方</strong>
          <span>{{ prescription ? (prescription.mapType === 'spray' ? '变量施药' : '变量施肥') : '暂无处方' }}</span>
          <b>{{ prescription ? statuses[prescription.status] : '新建' }}</b>
          <ArrowRight aria-hidden="true" />
        </a>
        <section class="fd-weather" aria-label="未来三日作业窗">
          <div class="fd-section-head">
            <h3 :title="forecast?.cached ? '缓存预报' : ''">未来 3 日</h3>
            <div v-if="forecast" class="field-operation-tags">
              <span :data-ready="forecast.flight?.available && !forecast.flight?.risky"
                :title="forecast.flight?.reasons?.join('；') || forecast.tips?.join('；')">
                {{ forecast.flight?.risky ? '暂缓飞行' : forecast.flight?.available ? '适飞' : '适飞待核' }}
              </span>
              <span :data-ready="forecast.spray?.status === 'potential'"
                :title="forecast.spray?.reasons?.join('；') || forecast.tips?.join('；')">
                {{ forecast.spray?.status === 'avoid' ? '暂缓施药' : forecast.spray?.status === 'potential' ? '适药' : '适药待核' }}
              </span>
            </div>
          </div>
          <ul v-if="days.length" class="fd-weather-list">
            <li v-for="day in days" :key="day.date" :title="day.date + ' · ' + day.condition + ' · 最大风速 ' + display(day.maxWindKmh) + ' km/h'">
              <time :datetime="day.date">{{ dayLabel(day.date) }}</time>
              <component :is="weatherIcon(day)" role="img" :aria-label="day.condition" />
              <strong>{{ display(day.lowC) }}~{{ display(day.highC) }}°</strong>
              <small>降水 {{ day.precipitationProbabilityPct == null ? '—' : display(day.precipitationProbabilityPct) + '%' }}</small>
            </li>
          </ul>
          <p v-else class="fd-empty-note">暂无天气预报</p>
        </section>
      </div>

      <!-- ==================== 页签 2：农艺 ==================== -->
      <div v-else-if="activeTab === 'agronomy'" class="fd-pane" role="tabpanel">
        <section class="field-stage" aria-label="花生生育进度">
          <div class="field-stage-head">
            <div class="field-stage-title">
              <strong>生育进度</strong>
              <span>{{ stageBadgeText }}</span>
            </div>
            <small v-if="sourceLabels[field.growthStageSource]" class="fd-stage-src">
              {{ sourceLabels[field.growthStageSource] }}<template v-if="field.growthStageSource === 'manual'"> · 剩余 {{ field.calibrationDaysRemaining }} 天</template>
            </small>
          </div>
          <ol>
            <li v-for="(stage, index) in stages" :key="stage" :class="{ reached: index <= stageIndex }" :aria-current="index === stageIndex ? 'step' : undefined">
              <i aria-hidden="true" />{{ stage }}
            </li>
          </ol>
        </section>

        <PeanutAgronomyRadar :field-id="field.id" />

        <section class="fd-tools-section" aria-label="地块专属工具">
          <h3>地块工作台</h3>
          <nav class="fd-tool-grid">
            <a v-for="tool in quickTools" :key="tool.label" :href="tool.href" class="fd-tool-item">
              <span class="fd-tool-icon"><component :is="tool.icon" aria-hidden="true" /></span>
              <span class="fd-tool-label">{{ tool.label }}</span>
              <em v-if="tool.badge > 0" class="fd-tool-badge">{{ tool.badge }}</em>
            </a>
          </nav>
        </section>
      </div>

      <!-- ==================== 页签 3：档案 ==================== -->
      <div v-else class="fd-pane" role="tabpanel">
        <dl class="fd-profile-grid">
          <div><dt>面积</dt><dd>{{ areaText }}</dd></div>
          <div><dt>土壤</dt><dd>{{ field.soilType || '未填写' }}</dd></div>
          <div><dt>品种</dt><dd>{{ field.variety || '未填写' }}</dd></div>
          <div><dt>{{ scenarios.scenario?.active ? '档案播期' : '播种日期' }}</dt><dd>{{ field.sowDate || '未填写' }}</dd></div>
          <div v-if="field.fieldCapacityVwc != null"><dt>田间持水量</dt><dd>{{ field.fieldCapacityVwc }}% VWC</dd></div>
          <div v-if="field.varietyCycleDays != null"><dt>品种周期</dt><dd>{{ field.varietyCycleDays }} 天</dd></div>
          <div v-if="!(field.daysAfterSow < 0)"><dt>当前生育期</dt><dd>{{ field.currentGrowthStage }}</dd></div>
          <div v-if="field.daysAfterSow >= 0 && field.daysAfterSow !== null">
            <dt>{{ field.growthStageSource === 'harvest' ? '收获播后' : '播后天数' }}</dt>
            <dd>{{ field.daysAfterSow }} 天</dd>
          </div>
          <div v-if="field.ownerName?.trim()" class="is-wide"><dt>负责人</dt><dd>{{ field.ownerName }}</dd></div>
          <div v-if="field.remark?.trim()" class="is-wide"><dt>备注</dt><dd>{{ field.remark }}</dd></div>
        </dl>

        <div class="timeline-heading fd-timeline-head">
          <h3>农事记录</h3>
          <button type="button" class="text-button fd-story" @click="storyboardOpen = true">一季故事线</button>
          <button v-if="canWrite" class="text-button" type="button" @click="$emit('add-event')">＋ 记录农事</button>
        </div>
        <p v-if="error" class="inline-error" role="alert">{{ error }}</p>
        <p v-else-if="loading" class="timeline-empty" role="status">正在加载记录…</p>
        <p v-else-if="!events.length" class="timeline-empty">暂无农事记录</p>
        <ol v-else class="timeline">
          <li v-for="event in events" :key="event.id">
            <span class="timeline-icon" :class="event.eventType" aria-hidden="true">
              <component v-if="typeof types[event.eventType]?.icon === 'object'" :is="types[event.eventType].icon" />
              <template v-else>{{ types[event.eventType]?.icon }}</template>
            </span>
            <div>
              <strong>{{ types[event.eventType]?.text }}<span v-if="parseFarmRemark(event.remark).simulated" class="timeline-sim">模拟</span></strong>
              <p v-if="event.amount != null">{{ event.amount }} {{ event.unit }}</p>
              <p v-if="event.operator">{{ displayActor(event.operator) }}</p>
              <template v-if="parseFarmRemark(event.remark).nutrients.length">
                <div class="timeline-nutrients">
                  <span v-for="n in parseFarmRemark(event.remark).nutrients.filter(x => !x.muted)" :key="n.key">
                    {{ n.name }} <b>{{ n.text }}</b>
                  </span>
                </div>
                <p v-if="parseFarmRemark(event.remark).taskId || parseFarmRemark(event.remark).prescriptionId" class="timeline-meta">
                  <template v-if="parseFarmRemark(event.remark).taskId">水肥任务 #{{ parseFarmRemark(event.remark).taskId }}</template>
                  <template v-if="parseFarmRemark(event.remark).taskId && parseFarmRemark(event.remark).prescriptionId"> · </template>
                  <template v-if="parseFarmRemark(event.remark).prescriptionId">处方 #{{ parseFarmRemark(event.remark).prescriptionId }}</template>
                </p>
                <p v-if="parseFarmRemark(event.remark).extraNote">{{ parseFarmRemark(event.remark).extraNote }}</p>
              </template>
              <p v-else-if="event.remark">{{ formatFarmRemark(event.remark) }}</p>
              <div v-if="canWrite">
                <el-button link @click="$emit('edit-event', event)">编辑</el-button>
                <el-button type="danger" link @click="$emit('delete-event', event)">删除</el-button>
              </div>
            </div>
            <time :datetime="event.eventDate">{{ event.eventDate }}</time>
          </li>
        </ol>
        <el-pagination
          v-if="total > 20"
          small
          layout="prev, pager, next"
          :page-size="20"
          :total="total"
          :current-page="page + 1"
          :pager-count="5"
          @current-change="$emit('change-page', $event - 1)"
        />
      </div>
    </div>

    <footer class="fd-footer">
      <button type="button" class="fd-cta-primary" @click="diagnose">
        <MagicStick aria-hidden="true" />
        <span>Agri-Agent 会诊</span>
      </button>
    </footer>

    <FieldMemoryPopover ref="memory" headless :field-id="field.id" :field-name="field.name" />
    <SeasonStoryboardDrawer v-model="storyboardOpen" :field-id="field.id" />
  </aside>
</template>

<style scoped>
.field-detail {
  --tile: #f6faf7;
  --leaf: #196445;
  --soft: #e2f3e9;
  --amber: #844407;
  --warm: #fff2df;
  --danger: #bb352b;
  color: var(--command-ink, #183d2b);
  font-variant-numeric: tabular-nums;
}
.fd-header {
  display:flex;
  flex-direction:column;
  align-items:stretch;
  gap:7px;
  padding:12px 16px 10px !important;
}
.fd-head-top,.fd-actions,.fd-head-meta,.fd-section-head,.field-operation-tags,.fd-banner,.fd-rx {
  display:flex;
  align-items:center;
  gap:8px;
}
.fd-head-top,.fd-section-head { justify-content:space-between }
.fd-head-top h2 {
  margin:0; color:inherit; font-size:18px; font-weight:750;
  overflow:hidden; text-overflow:ellipsis; white-space:nowrap;
}
.fd-actions { flex:none; gap:4px }
.fd-icon {
  display:grid; place-items:center; position:relative; padding:0;
  width:32px; height:32px; border-radius:10px; border:0;
  color:var(--command-ink); background:var(--tile); cursor:pointer;
}
.fd-icon:hover,.fd-rx:hover,a.fd-tile:hover { background:var(--soft) }
.fd-icon svg { width:18px; height:18px }
.fd-icon i { position:absolute; top:3px; right:3px; width:6px; height:6px; border-radius:50%; background:#25aa66 }
.fd-danger { color:var(--danger) }
.fd-head-meta { gap:0; font-size:13px; white-space:nowrap; color:var(--command-muted) }
.fd-head-meta span:first-child { min-width:0; overflow:hidden; text-overflow:ellipsis }
.fd-head-meta > :not(:first-child)::before { content:'·'; margin:0 6px; color:var(--command-muted); font-weight:400 }
.fd-head-meta strong { color:var(--leaf) }
.fd-head-meta small { font-size:11px }

.fd-tabs {
  width:100%; box-sizing:border-box;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 3px;
  padding: 3px;
  margin-top: 2px;
  border-radius: 11px;
  background: var(--botanical-switch-track);
  border: 1px solid var(--botanical-switch-line);
}
.fd-tabs button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  min-height: 30px;
  padding: 4px 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--botanical-switch-ink);
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
  transition: transform 150ms ease, opacity 150ms ease;
}
.fd-tabs button[aria-selected="false"]:hover {
  background: var(--botanical-switch-hover);
}
.fd-tabs button[aria-selected="true"] {
  background: var(--botanical-switch-active);
  color: #fff;
  font-weight: 650;
  box-shadow: var(--botanical-switch-shadow);
}
.fd-tab-count {
  font-size: 11px;
  font-weight: 600;
  color: inherit;
  font-variant-numeric: tabular-nums;
}

/* ===== Body & Pane ===== */
.fd-body {
  padding: 12px 16px !important;
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
}
.fd-pane {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.fd-banner {
  background:var(--warm); color:var(--amber); padding:9px 10px;
  font-size:13px; line-height:1.45; border-radius:11px;
}
.fd-banner svg,.fd-rx svg { width:15px; height:15px; flex:none }
.fd-banner div { display:flex; flex-wrap:wrap; gap:2px 10px; overflow-wrap:anywhere }
.fd-banner a,a.fd-tile,.fd-rx { color:inherit !important; text-decoration:none }
.fd-banner strong { white-space:nowrap }
.fd-banner a:first-child { text-wrap:balance }
.fd-banner a:hover { text-decoration:underline }
.fd-banner a { font-weight:550 }
.fd-view { margin-left:auto; font-weight:700; white-space:nowrap }
.fd-retry,.fd-empty-note { margin:0; font-size:13px }
.fd-metric-grid,.fd-weather-list {
  display:grid;
  grid-template-columns:repeat(3,minmax(0,1fr));
  gap:7px;
}
.fd-tile {
  display:grid; grid-template-rows:20px 26px; gap:6px;
  padding:10px; background:var(--tile); border-radius:12px;
}
.fd-tile > div {
  display:flex; align-items:center; justify-content:space-between;
  font-weight:550; font-size:13px; color:var(--command-muted);
}
.fd-tile strong { font-size:22px; letter-spacing:-.035em; line-height:26px; white-space:nowrap }
.fd-tile small { font-size:15px; margin-left:1px }
.fd-tile i { width:16px; height:16px; border-radius:50%; mask:radial-gradient(transparent 42%,black 47%) }
.fd-tile span,.fd-rx b,.field-operation-tags span {
  border-radius:20px; font-size:12px; font-weight:600; line-height:18px;
  padding:1px 7px; color:var(--leaf); background:var(--soft); white-space:nowrap;
}
.fd-tile span { padding:0 5px; font-size:11.5px }
.fd-tile span[data-tone="dry"],.field-operation-tags span:not([data-ready="true"]) { color:var(--amber); background:var(--warm) }
.fd-tile span[data-tone="wet"] { color:#225e96; background:#dfedff }
.fd-rx {
  min-height:44px; padding:0 11px; font-size:14px;
  border-radius:12px; border:1px solid var(--command-line);
}
.fd-rx span { color:var(--command-muted); font-size:13px }
.fd-rx b { margin-left:auto }
.fd-section-head h3 { margin:0; font-size:14px; line-height:20px; color:inherit }
.field-operation-tags { gap:5px }
.fd-weather-list { margin:6px 0 0; padding:0; list-style:none }
.fd-weather-list li {
  display:grid; place-items:center; gap:2px; padding:6px 2px;
  background:var(--tile); border-radius:12px; line-height:1.2; font-size:13px;
}
.fd-weather-list time,.fd-weather-list small { font-size:11.5px; color:var(--command-muted) }
.fd-weather-list svg { width:16px; height:16px; color:var(--leaf) }
.fd-timeline-head { flex-wrap:wrap; gap:4px 8px }
.fd-story { margin-right:auto; font-size:13px }

/* ===== Agronomy Tab ===== */
.field-stage {
  margin: 0;
}
.field-stage-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 13px;
}
.field-stage-title {
  display: inline-flex;
  align-items: baseline;
  gap: 8px;
}
.field-stage-title span {
  color: var(--command-muted, #516b5e);
  font-size: 12.5px;
}
.fd-stage-src {
  display: block;
  margin-top: 3px;
  font-size: 11.5px;
  color: var(--command-muted, #667f72);
}
.field-story-button {
  color: #155e42;
  border: 1px solid #d5e6dc;
  border-radius: 999px;
  background: #eff7f2;
  font: inherit;
  font-size: 11.5px;
  font-weight: 650;
  min-height: 26px;
  cursor: pointer;
  padding: 2px 10px;
}
.field-story-button:hover {
  background: #e2f1e8;
}
.field-stage ol {
  list-style: none;
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 4px;
  padding: 0;
  margin: 8px 0 0;
}
.field-stage li {
  text-align: center;
  font-size: 11.5px;
  color: var(--command-muted, #587164);
  white-space: nowrap;
}
.field-stage i {
  display: block;
  height: 5px;
  margin-bottom: 5px;
  border-radius: 99px;
  background: var(--command-line, #dde9df);
}
.field-stage .reached i {
  background: #5cb37d;
}
.field-stage [aria-current] {
  color: var(--pine, #143326);
  font-weight: 700;
}
.field-stage [aria-current] i {
  background: #d9a447;
}

.fd-tools-section {
  padding-top: 10px;
  border-top: 1px solid var(--command-line, #e6efe9);
  display: grid;
  gap: 8px;
}
.fd-tools-section h3 {
  margin: 0;
  font-size: 12.5px;
  font-weight: 700;
  color: var(--command-ink, #234736);
}
.fd-tool-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 7px;
}
.fd-tool-item {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 5px;
  padding: 10px 6px;
  border-radius: 12px;
  background: #f6faf7;
  border: 1px solid #e4eee8;
  color: #1f4b38;
  text-decoration: none;
  font-size: 12px;
  font-weight: 600;
  transition: background 140ms ease, border-color 140ms ease, transform 140ms ease;
}
.fd-tool-item:hover {
  background: #ebf5ef;
  border-color: #bdd8c7;
  transform: translateY(-1px);
}
.fd-tool-icon {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: #e5f2ea;
  color: #155e42;
}
.fd-tool-icon svg {
  width: 15px;
  height: 15px;
}
.fd-tool-label {
  white-space: nowrap;
}
.fd-tool-badge {
  position: absolute;
  top: 6px;
  right: 6px;
  min-width: 17px;
  height: 17px;
  padding: 0 5px;
  border-radius: 99px;
  background: #d97706;
  color: #fff;
  font-style: normal;
  font-size: 10.5px;
  font-weight: 700;
  display: grid;
  place-items: center;
  font-variant-numeric: tabular-nums;
}

/* ===== Records Tab ===== */
.fd-profile-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 14px;
  margin: 0;
  padding: 12px;
  border-radius: 13px;
  background: #f6faf7;
  border: 1px solid #e4eee8;
}
.fd-profile-grid > div {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.fd-profile-grid > div.is-wide {
  grid-column: 1 / -1;
}
.fd-profile-grid dt {
  font-size: 11.5px;
  color: var(--command-muted, #627b6e);
}
.fd-profile-grid dd {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--pine, #143326);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.fd-timeline-head {
  padding-top: 4px;
}
.timeline-sim {
  margin-left: 6px;
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 0.7rem;
  font-weight: 500;
  color: var(--simulation-ink);
  background: var(--simulation-bg);
  border: 1px solid var(--simulation-line);
  vertical-align: middle;
}
.timeline-nutrients {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin: 4px 0;
}
.timeline-nutrients span {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 6px;
  border-radius: 6px;
  font-size: 0.72rem;
  background: #f2f8f4;
  border: 1px solid #dfece3;
  color: #365849;
  font-variant-numeric: tabular-nums;
}
.timeline-nutrients b {
  color: #14583c;
  font-weight: 700;
}
.timeline-meta {
  font-size: 0.74rem;
  color: var(--command-muted, #526b60);
}
.timeline-icon svg {
  width: 1em;
  height: 1em;
  vertical-align: middle;
}

/* ===== Sticky Footer CTA ===== */
.fd-footer {
  flex: none;
  position: static;
  margin: 0;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 16px 12px;
  border-top: 1px solid var(--command-line, #e3ede7);
  background: transparent;
}
.fd-cta-primary {
  flex: 1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 38px;
  padding: 6px 12px;
  border: 0;
  border-radius: 11px;
  background: #155e42;
  color: #ffffff;
  font: inherit;
  font-size: 13px;
  font-weight: 650;
  white-space: nowrap;
  cursor: pointer;
  transition: background 140ms ease, transform 140ms ease;
}
.fd-cta-primary svg {
  width: 15px;
  height: 15px;
  flex: none;
}
.fd-cta-primary:hover {
  background: #124f37;
}
.fd-cta-primary:active {
  transform: scale(0.98);
}
:global(.command-map.is-dark .field-detail) {
  --tile:#203f32; --leaf:#b6edc8; --soft:#28513e;
  --amber:#ffd89f; --warm:#493721; --danger:#ff9d92;
  --el-bg-color-overlay:#183529;
  --el-border-color-light:#365747;
  --el-border-color-lighter:#365747;
  --el-dropdown-menuItem-hover-fill:#28513e;
  --el-dropdown-menuItem-hover-color:#dcfae5;
}
:global(.command-map.is-dark .fd-tile span[data-tone="wet"]) { background:#224761; color:#cdeaff }
:global(.command-map.is-dark .fd-profile-grid),
:global(.command-map.is-dark .fd-tool-item) {
  background:var(--tile); color:var(--command-ink); border-color:var(--command-line)
}
:global(.command-map.is-dark .fd-tool-icon) { background:var(--soft); color:var(--leaf) }
:global(.command-map.is-dark .fd-tabs) { background:#102a1f; border-color:var(--command-line); --botanical-switch-ink:#ccead6 }
@media (max-width:760px) {
  .fd-header,.fd-body { padding:9px 12px !important }
  .fd-header { gap:4px }
  .fd-tile { padding:8px 6px }
  .fd-tile strong { font-size:20px }
  .fd-metric-grid,.fd-weather-list { gap:5px }
  .fd-footer { padding:8px 12px max(8px, env(safe-area-inset-bottom)) }
  .fd-pane { gap:8px }
  .fd-head-meta { font-size:12px }
  .fd-banner { font-size:12px; gap:5px; padding:7px 8px }
}
@media (pointer:coarse) {
  .fd-icon { width:40px; height:40px }
  .fd-tabs button,.fd-cta-primary { min-height:40px }
  .fd-actions :deep(.el-dropdown-menu__item) { min-height:40px }
}
@media (prefers-reduced-motion:reduce) {
  .fd-tabs button,.fd-tool-item,.fd-cta-primary { transition:none }
}
</style>
