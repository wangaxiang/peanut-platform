<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElButton, ElPagination } from 'element-plus'
import {
  Aim, ArrowRight, Box, CircleCheck, Close, Collection, Crop, DataAnalysis,
  DataBoard, Delete, Document, EditPen, FirstAidKit, MagicStick, PartlyCloudy,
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
  if (scenarios.scenario?.active) return '演练'
  const m = metrics.value
  if (!m) return ''
  const samples = [
    [m.relativeFcPct, m.moistureSource, m.moistureAt],
    [m.soilTempC, m.soilTempSource, m.soilTempAt],
    [ndvi.value?.mean, m.ndviSimulated ? 'simulated' : 'real', m.ndviAt]
  ].filter(([value]) => value != null)
  const tags = new Set(samples.map(([,source]) => sourceTag(source) || (source === 'real' ? '实测' : '')).filter(Boolean))
  if (samples.some(([, ,time]) => time && isStaleSample(time, now.value))) tags.add('有过期读数')
  return [...tags].join(' · ')
})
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
const weatherIcon = day => (day.condition.includes('雨') ? Umbrella : day.condition === '晴' ? Sunny : PartlyCloudy)

const hasRisk = computed(() => (pestCount.value ?? 0) > 0 || (iotCount.value ?? 0) > 0)
const moistureCaution = computed(() => moisture.value && (moisture.value.tone === 'dry' || moisture.value.tone === 'wet'))
const bannerTone = computed(() => {
  if (hasRisk.value) return 'warn'
  if (moistureCaution.value) return 'notice'
  return 'calm'
})

const quickTools = computed(() => {
  const id = props.field?.id
  if (!id) return []
  return [
    { label: '处方工作室', href: operationsLink(id), icon: DataBoard },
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
    <!-- 顶部身份栏：地块名绝对主角 + 副标题身份证 + 记忆入口 -->
    <header class="detail-header fd-header">
      <div class="fd-head-top">
        <h2 :title="field.name">{{ field.name }}</h2>
        <div class="detail-actions">
          <button v-if="canWrite" class="icon-button" type="button" title="编辑档案" aria-label="编辑档案" @click="$emit('edit')">
            <EditPen aria-hidden="true" />
          </button>
          <button v-if="canDelete" class="icon-button detail-delete" type="button" title="删除地块" aria-label="删除地块" @click="$emit('delete')">
            <Delete aria-hidden="true" />
          </button>
          <button class="icon-button" type="button" title="关闭地块详情" aria-label="关闭地块详情" @click="$emit('close')">
            <Close aria-hidden="true" />
          </button>
        </div>
      </div>
      <div class="fd-head-meta">
        <div class="fd-identity">
          <span v-if="sourceSummary" class="fd-source-chip">{{ sourceSummary }}</span>
          <span v-if="stageBadgeText" class="fd-stage-pill">{{ stageBadgeText }}</span>
          <span class="fd-sub">{{ areaText }}<template v-if="field.variety"> · {{ field.variety }}</template></span>
        </div>
        <FieldMemoryPopover :field-id="field.id" :field-name="field.name" />
      </div>
      <nav class="fd-tabs" role="tablist" aria-label="地块信息分区">
        <button type="button" role="tab" :aria-selected="activeTab === 'live'" :class="{ active: activeTab === 'live' }" @click="activeTab = 'live'">
          实况
        </button>
        <button type="button" role="tab" :aria-selected="activeTab === 'agronomy'" :class="{ active: activeTab === 'agronomy' }" @click="activeTab = 'agronomy'">
          农艺
        </button>
        <button type="button" role="tab" :aria-selected="activeTab === 'records'" :class="{ active: activeTab === 'records' }" @click="activeTab = 'records'">
          档案<small v-if="total" class="fd-tab-count">{{ total }}</small>
        </button>
      </nav>
    </header>

    <!-- 中间滚动正文 -->
    <div ref="bodyEl" class="detail-body fd-body">
      <!-- ==================== 页签 1：实况 ==================== -->
      <div v-if="activeTab === 'live'" class="fd-pane" role="tabpanel">
        <!-- 重点前置：田间警报/状态横幅 -->
        <div class="fd-banner" :data-tone="bannerTone">
          <template v-if="hasRisk">
            <WarningFilled class="fd-banner-icon" aria-hidden="true" />
            <div class="fd-banner-links">
              <a v-if="pestCount > 0" :href="pestLink">
                <strong v-if="latestPest?.name">检出「{{ latestPest.name }}」（{{ pestCount }} 处）</strong>
                <strong v-else>{{ pestCount }} 条待处置病虫害</strong>
                <span v-if="latestPest?.rxId" class="fd-pest-plan">管家已备好方案</span>
              </a>
              <span v-if="pestCount > 0 && iotCount > 0" class="fd-dot-sep">·</span>
              <a v-if="iotCount > 0" :href="`#/patrol/analytics?view=alerts&fieldId=${field.id}&status=open`">
                <strong>{{ iotCount }}</strong> 条 IoT 告警
              </a>
            </div>
            <a class="fd-banner-cta" :href="pestCount > 0 ? pestLink : `#/patrol/analytics?view=alerts&fieldId=${field.id}&status=open`">
              {{ pestCount > 0 ? '看病斑与方案' : '去核查' }} <ArrowRight aria-hidden="true" />
            </a>
          </template>
          <template v-else-if="moistureCaution">
            <span class="fd-status-dot" :data-tone="moisture.tone" aria-hidden="true" />
            <span class="fd-banner-text">当前墒情{{ moisture.label }}（{{ display(metrics.relativeFcPct, 1) }}% FC），建议关注水肥调节</span>
          </template>
          <template v-else>
            <span class="fd-status-dot calm" aria-hidden="true" />
            <span class="fd-banner-text">田间实况平稳 · 暂无未处置病虫害与设备告警</span>
          </template>
        </div>

        <p v-if="unavailable" class="fd-retry" role="status">
          暂时无法读取田间读数 <button type="button" class="text-button" @click="refresh">重试</button>
        </p>

        <!-- 去套娃：2×2 等高体征瓷砖 -->
        <div class="fd-metric-grid" aria-label="核心体征">
          <!-- 1. 实时墒情 -->
          <section class="fd-tile">
            <div class="fd-tile-head">
              <span>实时墒情</span>
              <span v-if="moisture" class="soil-status" :data-tone="moisture.tone">{{ moisture.label }}</span>
            </div>
            <div class="fd-tile-val" :title="metrics?.relativeFcPct != null ? sampleText(metrics.moistureAt) : ''">
              <template v-if="metrics?.relativeFcPct != null">
                <strong>{{ display(metrics.relativeFcPct, 1) }}</strong><small>% FC</small>
              </template>
              <span v-else class="fd-muted-val">—</span>
            </div>
            <div class="fd-tile-foot">
              <span v-if="moisture">适宜 {{ moisture.min }}–{{ moisture.max }}%</span>
            </div>
          </section>

          <!-- 2. 土壤温度 -->
          <section class="fd-tile">
            <div class="fd-tile-head">
              <span>土壤温度</span>
            </div>
            <div class="fd-tile-val" :title="metrics?.soilTempC != null ? sampleText(metrics.soilTempAt) : ''">
              <template v-if="metrics?.soilTempC != null">
                <strong>{{ display(metrics.soilTempC, 1) }}</strong><small>°C</small>
              </template>
              <span v-else class="fd-muted-val">—</span>
            </div>
          </section>

          <!-- 3. 冠层 NDVI -->
          <section class="fd-tile">
            <div class="fd-tile-head">
              <span>冠层 NDVI</span>
              <span
                v-if="ndviRing"
                class="field-ndvi-ring"
                :style="{ background: ndviRing }"
                role="img"
                :aria-label="`胁迫 ${ndvi.red_pct}% · 中等 ${ndvi.yellow_pct}% · 良好 ${ndvi.green_pct}%`"
              />
            </div>
            <div class="fd-tile-val" :title="ndvi?.mean != null ? sampleText(metrics.ndviAt) : undefined">
              <strong v-if="ndvi?.mean != null">{{ display(ndvi.mean, 2) }}</strong>
              <span v-else class="fd-muted-val">—</span>
            </div>
            <div class="fd-tile-foot">
              <a v-if="ndvi?.mean == null" class="fd-tile-link" :href="`#/patrol/missions?fieldId=${field.id}`">
                发起巡田采样 <ArrowRight aria-hidden="true" />
              </a>
            </div>
          </section>

          <!-- 4. 最新精准处方 -->
          <section class="fd-tile">
            <div class="fd-tile-head">
              <span>精准处方</span>
              <span v-if="prescription" class="fd-rx-badge">{{ statuses[prescription.status] }}</span>
            </div>
            <div class="fd-tile-val is-text">
              <strong v-if="prescription">{{ prescription.mapType === 'spray' ? '变量施药' : '变量施肥' }}</strong>
              <span v-else class="fd-muted-val">—</span>
            </div>
            <div class="fd-tile-foot">
              <a class="fd-tile-link" :href="operationsLink(field.id)">
                {{ prescription ? '进入处方工作室' : '去生成变量处方' }} <ArrowRight aria-hidden="true" />
              </a>
            </div>
          </section>
        </div>

        <!-- 无套娃分隔线：未来 3 日作业窗 -->
        <section class="fd-weather" aria-label="未来三日作业窗">
          <div class="fd-section-head">
            <h3>未来 3 日作业窗<small v-if="forecast?.cached"> · 缓存</small></h3>
            <div v-if="forecast" class="field-operation-tags">
              <span :data-ready="forecast.flight?.available && !forecast.flight?.risky" :title="forecast.flight?.reasons.join('；')">
                {{ forecast.flight?.risky ? '暂缓飞防' : forecast.flight?.available ? '适飞' : '适飞待核' }}
              </span>
              <span :data-ready="forecast.spray?.status === 'potential'" :title="forecast.spray?.reasons.join('；')">
                {{ forecast.spray?.status === 'avoid' ? '暂缓施药' : forecast.spray?.status === 'potential' ? '适药' : '适药待核' }}
              </span>
            </div>
          </div>
          <ul v-if="days.length" class="fd-weather-list">
            <li v-for="day in days" :key="day.date">
              <time :datetime="day.date">{{ day.date === today ? '今日' : day.date.slice(5) }}</time>
              <span class="fd-w-cond"><component :is="weatherIcon(day)" aria-hidden="true" />{{ day.condition }}</span>
              <span class="fd-w-temp">{{ display(day.lowC) }} / {{ display(day.highC) }}°C</span>
              <small class="fd-w-rain" :title="`降水量 ${display(day.precipitationMm, 1)} mm · 最大风速 ${display(day.maxWindKmh)} km/h`">
                降水 {{ day.precipitationProbabilityPct == null ? '—' : `${display(day.precipitationProbabilityPct)}%` }}
              </small>
            </li>
          </ul>
          <p v-else class="fd-empty-note">天气预报暂无</p>
          <p v-if="forecast?.tips?.length" class="fd-weather-tip" :title="forecast.tips.join('；')">
            {{ forecast.tips[0].split(/[。；]/)[0] }}
          </p>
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

    <!-- 吸底主操作栏：突出 Agri-Agent 核心主行动 + 一季故事线 -->
    <footer class="fd-footer">
      <button type="button" class="fd-cta-primary" @click="diagnose">
        <MagicStick aria-hidden="true" />
        <span>Agri-Agent 会诊</span>
      </button>
      <button type="button" class="fd-cta-secondary" @click="storyboardOpen = true">
        一季故事线
      </button>
    </footer>

    <SeasonStoryboardDrawer v-model="storyboardOpen" :field-id="field.id" />
  </aside>
</template>

<style scoped>
/* ===== Header ===== */
.fd-header {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 14px 16px 10px !important;
  border-bottom: 1px solid var(--command-line, #e3ede7);
  background: transparent;
}
.fd-head-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.fd-head-top h2 {
  margin: 0;
  font-size: 1.125rem;
  font-weight: 750;
  letter-spacing: -0.02em;
  line-height: 1.25;
  color: var(--pine, #143326);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.detail-actions {
  display: flex;
  flex: none;
  align-items: center;
  gap: 4px;
}
.detail-actions .icon-button {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  padding: 0;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--command-muted, #526d60);
  cursor: pointer;
  transition: background 140ms ease, color 140ms ease;
}
.detail-actions .icon-button:hover {
  background: #edf5f0;
  color: #155e42;
}
.detail-actions .icon-button svg {
  width: 15px;
  height: 15px;
}
.detail-actions .detail-delete {
  color: #a44a42;
}
.detail-actions .detail-delete:hover {
  background: #fdf0ee;
  color: #9e2f26;
}
.fd-head-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: nowrap;
}
.fd-head-meta :deep(.memory-pill) {
  flex: none;
  white-space: nowrap;
}
.fd-identity {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.fd-stage-pill {
  flex: none;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 650;
  background: #e8f4ed;
  color: #155e42;
}
.fd-sub {
  font-size: 12.5px;
  color: var(--command-muted, #567063);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* ===== Segmented Tabs ===== */
.fd-tabs {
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
  padding: 12px 16px calc(28px + env(safe-area-inset-bottom, 0px)) !important;
  scroll-padding-bottom: 28px;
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

/* ===== Priority Status Banner ===== */
.fd-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 11px;
  border-radius: 12px;
  font-size: 12.5px;
  line-height: 1.4;
  border: 1px solid transparent;
}
.fd-banner[data-tone='warn'] {
  background: #fff7eb;
  border-color: #f1dcc0;
  color: #7c4910;
}
.fd-banner[data-tone='notice'] {
  background: #f2f8ff;
  border-color: #d6e6f7;
  color: #264d73;
}
.fd-banner[data-tone='calm'] {
  background: #f2f9f4;
  border-color: #dcebe1;
  color: #215940;
}
.fd-banner-icon {
  width: 15px;
  height: 15px;
  flex: none;
  color: #c27012;
}
.fd-status-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex: none;
  background: #1a7a53;
}
.fd-status-dot[data-tone='dry'] { background: #c27012; }
.fd-status-dot[data-tone='wet'] { background: #2c6da8; }
.fd-banner-links {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  min-width: 0;
  flex: 1;
}
.fd-banner-links a {
  color: inherit;
  text-decoration: none;
  font-variant-numeric: tabular-nums;
}
.fd-banner-links a:hover {
  text-decoration: underline;
}
.fd-banner-links strong {
  font-weight: 750;
}
.fd-pest-plan {
  display: inline-block;
  padding: 2px 7px;
  border-radius: 12px;
  background: #ddf3e5;
  color: #18573b;
  font-weight: 600;
  white-space: nowrap;
}
.fd-dot-sep {
  opacity: 0.5;
}
.fd-banner-cta {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 2px;
  color: #9e560a;
  font-weight: 700;
  font-size: 12px;
  text-decoration: none;
  white-space: nowrap;
}
.fd-banner-cta svg {
  width: 12px;
  height: 12px;
}
.fd-banner-cta:hover {
  text-decoration: underline;
}
.fd-banner-text {
  flex: 1;
  min-width: 0;
}
.fd-retry {
  margin: 0;
  font-size: 12.5px;
  color: var(--command-muted, #556f62);
}

/* ===== 2×2 Metric Tiles (No nested boxes!) ===== */
.fd-metric-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.fd-tile {
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 6px;
  min-height: 92px;
  padding: 10px 12px;
  border-radius: 13px;
  background: #f6faf7;
  border: 1px solid #e4eee8;
  min-width: 0;
}
.fd-tile-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--command-muted, #587265);
}
.fd-tile-head > span:first-child {
  white-space: nowrap;
}
.fd-tile-head .soil-status {
  flex: none;
  white-space: nowrap;
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 650;
  line-height: 1.4;
}
.fd-rx-badge {
  flex: none;
  white-space: nowrap;
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  background: #e7f4ec;
  color: #155e42;
}
.fd-source-chip {
  flex: none;
  white-space: nowrap;
  padding: 1px 5px;
  border-radius: 6px;
  font-size: 10.5px;
  background: #e9f1ec;
  color: #4f6b5d;
}
.fd-tile-val {
  display: flex;
  align-items: baseline;
  gap: 3px;
  min-height: 28px;
  font-variant-numeric: tabular-nums;
  color: var(--pine, #143326);
}
.fd-tile-val strong {
  font-size: 24px;
  color: var(--command-ink, inherit);
  font-weight: 750;
  letter-spacing: -0.025em;
  line-height: 1.15;
}
.fd-tile-val.is-text strong {
  font-size: 17px;
  letter-spacing: -0.01em;
}
.fd-tile-val small {
  font-size: 12px;
  font-weight: 600;
  color: var(--command-muted, #567063);
}
.fd-muted-val {
  font-size: 20px;
  font-weight: 600;
  color: #9ab0a4;
  line-height: 1.15;
}
.fd-tile-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  font-size: 11.5px;
  color: var(--command-muted, #627c6e);
  min-width: 0;
}
.fd-tile-foot > span:first-child {
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.fd-tile-link {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  color: #155e42;
  font-weight: 650;
  font-size: 11.5px;
  text-decoration: none;
}
.fd-tile-link svg {
  width: 11px;
  height: 11px;
}
.fd-tile-link:hover {
  text-decoration: underline;
}
.field-ndvi-ring {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  flex: none;
  mask: radial-gradient(transparent 46%, #000 50%);
}

/* ===== 3-Day Weather Section (Clean Divider, Zero Nested Box) ===== */
.fd-weather {
  padding-top: 12px;
  border-top: 1px solid var(--command-line, #e6efe9);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.fd-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.fd-section-head h3 {
  margin: 0;
  font-size: 12.5px;
  font-weight: 700;
  color: var(--command-ink, #234736);
}
.fd-section-head h3 small {
  font-weight: 400;
  color: var(--command-muted, #688073);
}
.field-operation-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  font-size: 11px;
}
.field-operation-tags span {
  padding: 2px 7px;
  border-radius: 999px;
  background: #fbf0dc;
  color: #7c4d12;
  font-weight: 600;
}
.field-operation-tags [data-ready='true'] {
  background: #e6f4ec;
  color: #155e42;
}
.fd-weather-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
}
.fd-weather-list li {
  display: grid;
  grid-template-columns: 3.4em minmax(0, 1fr) auto auto;
  align-items: center;
  gap: 8px;
  padding: 6px 2px;
  border-bottom: 1px solid #edf4ef;
  white-space: nowrap;
}
.fd-weather-list li:last-child {
  border-bottom: 0;
}
.fd-weather-list time {
  color: var(--command-muted, #597265);
  font-weight: 500;
}
.fd-w-cond {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--command-ink, #234736);
  overflow: hidden;
  text-overflow: ellipsis;
}
.fd-w-cond svg {
  width: 14px;
  height: 14px;
  flex: none;
  color: #4f7865;
}
.fd-w-temp {
  font-weight: 650;
  color: var(--pine, #143326);
}
.fd-w-rain {
  font-size: 11.5px;
  color: var(--command-muted, #627b6e);
}
.fd-weather-tip {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  margin: 0;
  padding: 7px 10px;
  border-radius: 9px;
  background: #f7faf8;
  color: var(--command-muted, #526c5f);
  font-size: 11.5px;
  line-height: 1.45;
}
.fd-empty-note {
  margin: 0;
  font-size: 12px;
  color: var(--command-muted, #6a8276);
}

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
.fd-cta-secondary {
  flex: none;
  min-height: 38px;
  padding: 6px 12px;
  border: 1px solid #d5e5dc;
  border-radius: 11px;
  background: #f6faf7;
  color: #155e42;
  font: inherit;
  font-size: 12.5px;
  font-weight: 650;
  cursor: pointer;
  white-space: nowrap;
  transition: background 140ms ease, border-color 140ms ease, transform 140ms ease;
}
.fd-cta-secondary:hover {
  background: #eaf4ee;
  border-color: #b7d5c3;
}
.fd-cta-secondary:active {
  transform: scale(0.98);
}

/* ===== Dark Map Theme Support ===== */
:global(.command-map.is-dark .fd-tabs) {
  color-scheme: dark;
}
:global(.command-map.is-dark) .fd-stage-pill,
:global(.command-map.is-dark) .fd-rx-badge {
  background: #1f4836;
  color: #b5f0c9;
}
:global(.command-map.is-dark) .fd-tile,
:global(.command-map.is-dark) .fd-tool-item,
:global(.command-map.is-dark) .fd-profile-grid,
:global(.command-map.is-dark) .fd-weather-tip {
  background: #163327;
  border-color: rgba(110, 231, 183, 0.16);
}
:global(.command-map.is-dark) .fd-source-chip {
  background: #214937;
  color: #b9dec6;
}
:global(.command-map.is-dark) .fd-tile-link,
:global(.command-map.is-dark) .fd-tool-item {
  color: #b7f0ca;
}
:global(.command-map.is-dark) .fd-tool-icon {
  background: #224d3a;
  color: #a4ebbd;
}
:global(.command-map.is-dark) .fd-weather-list li {
  border-color: rgba(110, 231, 183, 0.12);
}
:global(.command-map.is-dark) .fd-banner[data-tone='warn'] {
  background: #3d2c19;
  border-color: #6b4e27;
  color: #ffe0b2;
}
:global(.command-map.is-dark) .fd-banner[data-tone='calm'] {
  background: #173829;
  border-color: rgba(110, 231, 183, 0.22);
  color: #c2f0d2;
}
:global(.command-map.is-dark) .fd-banner-cta {
  color: #ffd38e;
}
:global(.command-map.is-dark) .fd-cta-secondary {
  background: #1a3d2e;
  border-color: rgba(110, 231, 183, 0.24);
  color: #ccf4da;
}
:global(.command-map.is-dark) .detail-actions .icon-button:hover {
  background: #214a37;
  color: #ebfbef;
}

@media (pointer: coarse) {
  .detail-actions .icon-button { width: 40px; height: 40px; }
  .fd-tabs button, .fd-cta-primary, .fd-cta-secondary, .field-story-button { min-height: 44px; }
}
@media (prefers-reduced-motion: reduce) {
  .fd-tabs button, .fd-tool-item, .fd-cta-primary, .fd-cta-secondary, .detail-actions .icon-button { transition: none; }
}
</style>
