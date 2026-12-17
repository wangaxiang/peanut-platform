<script setup>
import { computed, ref, watch } from 'vue'
import { ArrowRight, Plus, Refresh } from '@element-plus/icons-vue'
import { errorMessage, getOperationsLedger, number, statuses } from '../api/prescriptions'
import { displayActor, estimateSolubleFertilizers, formatFarmRemark, formatWaterFeel, parseFarmRemark } from '../api/irrigation'
import { tableTime } from '../composables/tableTime'
import { useScenarioStore } from '../stores/scenario'
import FieldEconomicsPanel from './FieldEconomicsPanel.vue'
const props = defineProps({ fieldId:Number, fieldChoices:{type:Array,default:()=>[]}, canCreate:Boolean, writable:Boolean })
const emit = defineEmits(['open','start','copilot'])
const type = ref(''), days = ref(180), revision = ref(0)
const view = ref('overview')
const scenarios = useScenarioStore()
const ledger = ref(null), loading = ref(false), error = ref(''), event = ref(null), eventRow = ref(null), eventOpen = ref(false)
const activity = ref(null)
const fieldAreaById = computed(() => new Map(props.fieldChoices.map(f => [f.id, Number(f.areaMu)])))
const parsedEvent = computed(() => parseFarmRemark(event.value?.remark))
const eventWaterFeel = computed(() => {
  if (!event.value || event.value.unit !== 'm³') return null
  return formatWaterFeel(event.value.amount, fieldAreaById.value.get(eventRow.value?.fieldId))
})
const eventSolubleMix = computed(() => {
  if (!parsedEvent.value.nutrientValues) return { items: [], totalKg: 0, commercialConcPct: null }
  return estimateSolubleFertilizers(parsedEvent.value.nutrientValues, event.value?.unit === 'm³' ? event.value.amount : 0)
})
const simulated = row => row.isSimulated || row.actualSummary?.simulated
const hasSimulated = ref(false)
const rowWaterPerMu = row => {
  const area = fieldAreaById.value.get(row.fieldId)
  return row.actualWaterM3 != null && area > 0 ? number(row.actualWaterM3 / area, 2) + ' m³' : null
}
const rowType = { irrigation: '水肥灌溉', spray: '变量施药', fertilize: '变量施肥' }
function openEvent(row) {
  event.value = row.farmEvent
  eventRow.value = row
  eventOpen.value = true
}
function refreshAgentContext(action) {
  if (['IRRIGATION_TASK','PRESCRIPTION_DRAFT','FARM_EVENT_BATCH'].includes(action?.actionType)) revision.value++
}
defineExpose({refreshAgentContext})

function reviewBenefits() {
  const totals = props.fieldId && activity.value
  const context = totals ? ' 本地块台账' + (hasSimulated.value ? '（含模拟数据）' : '') +
    '显示完工处方 ' + totals.executedCount + ' 单，水肥作业 ' + totals.irrigationExecutedCount + ' 次。' : ''
  emit('copilot',{fieldId:props.fieldId,sendNow:true,
    prompt:'请复盘近' + days.value + '天的作业效益，测算继续观察和采取干预的产量、投入与净回报，区分实际记录和预测，缺少的数据请说明，不用建单。' + context})
}

watch([()=>props.fieldId,type,days,revision,()=>scenarios.revision],async ([fieldId,mapType,days,reload,scene],previous,cleanup)=>{
  const request=new AbortController()
  cleanup(()=>request.abort())
  error.value=''
  const scopeChanged=fieldId!==previous?.[0] || days!==previous?.[2] || scene!==previous?.[4]
  if (scopeChanged || mapType!==previous?.[1]) ledger.value=null
  if (scopeChanged) {
    activity.value=null
    hasSimulated.value=false
  }
  loading.value=true
  try {
    const scope = { fieldId, days }
    const all = getOperationsLedger(scope, request.signal)
    const filtered = mapType ? getOperationsLedger({ ...scope, mapType }, request.signal) : all
    const [data, totals] = await Promise.all([filtered, all])
    if (!request.signal.aborted) {
      ledger.value = data
      activity.value = totals.kpis
      hasSimulated.value = totals.timeline.some(simulated)
    }
  }
  catch (cause) {
    const message = await errorMessage(cause)
    if (!request.signal.aborted) error.value=message
  }
  finally { if(!request.signal.aborted) loading.value=false }
},{immediate:true})
const maxArea = computed(()=>Math.max(1,...(ledger.value?.byField || []).map(row=>row.areaMu)))
const maxCost = computed(()=>Math.max(1,...(ledger.value?.byField || []).map(row=>Math.abs(row.estimatedSavingYuan))))
const irrigationOnly = computed(() => type.value === 'irrigation')
const maxWater = computed(() => Math.max(1,...(ledger.value?.byField || []).map(row => row.totalWaterM3)))
const reviewLink = id => '#/pest?fieldId='+id
</script>


<template>
  <section class="ps-ledger" aria-label="作业台账与效益">
    <header class="ledger-toolbar">
      <div class="ledger-views" role="group" aria-label="作业台账视图">
        <button type="button" :aria-pressed="view === 'overview'" @click="view = 'overview'">经营与长势总览</button>
        <button type="button" :aria-pressed="view === 'detail'" @click="view = 'detail'">
          作业执行明细 <span v-if="ledger" class="ledger-view-count">{{ ledger.timeline.length }}</span>
        </button>
      </div>
      <div class="ledger-period">
        <el-select v-model="days" class="botanical-select" aria-label="统计时段">
          <el-option :value="30" label="近 30 天" /><el-option :value="90" label="近 90 天" /><el-option :value="180" label="近 180 天" />
        </el-select>
        <el-button type="primary" plain :disabled="loading" @click="reviewBenefits">让管家复盘效益</el-button>
        <el-button :icon="Refresh" :disabled="loading" @click="revision++">刷新</el-button>
      </div>
    </header>
    <FieldEconomicsPanel v-if="view === 'overview'" :field-id="fieldId" :days="days" :revision="revision" :writable="writable"
      :activity="activity" :has-simulated="hasSimulated" />

    <template v-else>
    <section class="ledger-card ledger-records" aria-labelledby="ledger-records-title">
      <header class="ledger-heading">
        <h2 id="ledger-records-title">执行记录</h2>
        <div class="ledger-filters">
          <el-select v-model="type" class="botanical-select" aria-label="台账作业类型" :empty-values="[null, undefined]">
            <el-option value="" label="全部作业类型" /><el-option value="fertilize" label="变量施肥" />
            <el-option value="spray" label="变量施药" /><el-option value="irrigation" label="水肥灌溉" />
          </el-select>
        </div>
      </header>
      <p v-if="error" class="ps-error" role="alert">{{ error }}</p>
      <p v-else-if="loading" class="ledger-muted" role="status">正在汇总作业台账…</p>
      <table v-else-if="ledger?.timeline.length" class="ps-table ps-ledger-table" role="table" aria-labelledby="ledger-records-title">
        <thead role="rowgroup"><tr role="row">
          <th scope="col" role="columnheader">作业项目</th><th scope="col" role="columnheader">状态</th>
          <th scope="col" role="columnheader">作业时间</th><th scope="col" role="columnheader">作业实绩</th><th scope="col" role="columnheader">操作</th>
        </tr></thead>
        <tbody role="rowgroup">
          <tr v-for="row in ledger.timeline" :key="(row.mapType || 'rx') + '-' + row.id" role="row">
            <td role="cell">
              <button type="button" class="ledger-link ledger-project" @click="emit('open', row)">
                {{ row.title || (row.mapType === 'irrigation' ? '水肥任务 #' : '处方 #') + row.id }} <ArrowRight aria-hidden="true" />
              </button>
              <small>{{ row.fieldName }} · {{ rowType[row.mapType] }}</small>
              <small v-if="row.mapType === 'irrigation' && row.prescriptionId">关联处方 #{{ row.prescriptionId }}</small>
            </td>
            <td role="cell" data-label="状态">
              <span class="ps-status" :data-status="row.status">{{ statuses[row.status] || row.status }}</span>
              <small v-if="simulated(row)" class="ledger-row-sim">模拟</small>
            </td>
            <td role="cell" data-label="作业时间">
              <time v-if="row.executedAt || row.confirmedAt" :datetime="row.executedAt || row.confirmedAt">{{ tableTime(row.executedAt || row.confirmedAt) }}</time>
              <span v-else>—</span>
            </td>
            <td role="cell" data-label="作业实绩">
              <template v-if="row.mapType === 'irrigation'">
                <span>{{ row.actualWaterM3 == null ? '未上报' : number(row.actualWaterM3, 2) + ' m³' }}</span>
                <small v-if="rowWaterPerMu(row)">亩均 {{ rowWaterPerMu(row) }}</small>
              </template>
              <template v-else>
                <span v-if="(row.actualSummary?.coverageMu ?? row.summary?.total_area_mu) != null">{{ number(row.actualSummary?.coverageMu ?? row.summary.total_area_mu) }} 亩</span>
                <span v-else>—</span>
                <small v-if="row.summary?.estimated_saving_yuan > 0">省 ¥{{ number(row.summary.estimated_saving_yuan, 2) }}</small>
              </template>
            </td>
            <td role="cell">
              <div class="ledger-row-actions">
                <button v-if="row.farmEvent" type="button" class="ledger-link" @click="openEvent(row)">农事记录</button>
                <a v-if="row.mapType === 'spray' && row.status === 'executed'" class="ledger-link" :href="reviewLink(row.fieldId)">复查防效</a>
                <span v-else-if="!row.farmEvent">—</span>
                <small v-if="row.mapType === 'spray' && row.status === 'executed' && row.efficacyReviewMessage">{{ row.efficacyReviewMessage }}</small>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else class="ledger-empty">
        <p class="ledger-muted">暂无符合筛选条件的执行记录</p>
        <el-button v-if="canCreate" :icon="Plus" @click="emit('start', irrigationOnly ? 'irrigation' : 'studio')">
          {{ irrigationOnly ? '前往水肥一体控制' : '前往变量处方工作室' }}
        </el-button>
      </div>
    </section>
    <section v-if="!fieldId && ledger?.byField.length >= 2" class="ledger-card ps-section">
      <h2>地块作业对比</h2>
      <div class="ps-bar-list">
        <div v-for="g in ledger.byField" :key="g.fieldId" class="ps-bar-row" :class="{ 'ps-bar-row-water': g.irrigationExecutedCount }">
          <div><strong>{{ g.fieldName }}</strong>
            <small v-if="g.executedCount || g.executingCount">{{ g.executedCount }} 单处方完工 · {{ g.executingCount }} 单执行中</small>
            <small v-if="g.irrigationExecutedCount">水肥完工 {{ g.irrigationExecutedCount }} 次</small>
          </div>
          <div v-if="g.executedCount || g.executingCount"><span>覆盖 {{ number(g.areaMu) }} 亩次</span><div class="ps-bar-track"><i :style="{transform:'scaleX('+g.areaMu/maxArea+')'}"></i></div></div>
          <div v-if="g.executedCount || g.executingCount"><span>估算节约 ¥{{ number(g.estimatedSavingYuan,0) }}</span><div class="ps-bar-track ps-bar-cost"><i :class="{'ps-negative':g.estimatedSavingYuan<0}" :style="{transform:'scaleX('+Math.abs(g.estimatedSavingYuan)/maxCost+')'}"></i></div></div>
          <div v-if="g.irrigationExecutedCount" class="ps-water-usage"><span>累计用水 {{ number(g.totalWaterM3,2) }} m³</span><div class="ps-bar-track ps-bar-water"><i :style="{transform:'scaleX('+g.totalWaterM3/maxWater+')'}"></i></div></div>
        </div>
      </div>
    </section>
    <el-dialog v-model="eventOpen" title="关联农事记录" width="min(92vw, 620px)" align-center class="ps-dialog ledger-detail-dialog">
      <div v-if="event" class="ps-event-modal">
        <div v-if="eventRow" class="ps-event-context">
          <span><strong>{{ eventRow.fieldName }}</strong> · {{ eventRow.title || (eventRow.mapType === 'irrigation' ? '水肥灌溉' : eventRow.mapType === 'spray' ? '变量施药' : '变量施肥') }}</span>
          <div class="ps-inline">
            <span class="ps-type-tag">{{ eventRow.mapType === 'irrigation' ? '水肥灌溉' : eventRow.mapType === 'spray' ? '变量施药' : '变量施肥' }}</span>
            <span v-if="eventRow.isSimulated || eventRow.actualSummary?.simulated" class="ps-sim">模拟执行</span>
          </div>
        </div>
        <dl class="ps-event-grid">
          <div class="ps-event-tile"><dt>记录编号</dt><dd>#{{ event.id }}</dd></div>
          <div class="ps-event-tile"><dt>作业日期</dt><dd>{{ event.eventDate }}</dd></div>
          <div class="ps-event-tile"><dt>作业人</dt><dd>{{ displayActor(event.operator) }}</dd></div>
          <div class="ps-event-tile is-highlight">
            <dt>实际用量</dt>
            <dd>{{ event.amount == null ? '未记录' : `${number(Number(event.amount), 2)} ${event.unit || ''}`.trim() }}</dd>
            <small v-if="eventWaterFeel" class="ps-tile-sub">{{ eventWaterFeel.fullText }}</small>
          </div>
        </dl>
        <div v-if="parsedEvent.nutrients.length" class="ps-event-nutrients">
          <div class="ps-event-nutrients-head">
            <span>{{ parsedEvent.fertilizerLabel || '肥料实绩' }}（纯养分）</span>
            <div class="ps-inline">
              <span v-if="parsedEvent.taskId" class="ps-type-tag">水肥任务 #{{ parsedEvent.taskId }}</span>
              <span v-if="parsedEvent.prescriptionId" class="ps-type-tag">关联处方 #{{ parsedEvent.prescriptionId }}</span>
            </div>
          </div>
          <dl class="ps-nutrient-cols">
            <div v-for="n in parsedEvent.nutrients" :key="n.key" class="ps-nutrient-cell" :class="{ 'is-muted': n.muted }">
              <dt>{{ n.name }} <small>{{ n.formula }}</small></dt>
              <dd>{{ n.text }}</dd>
            </div>
          </dl>
          <div v-if="eventSolubleMix.items.length" class="ps-soluble-ref">
            <div class="ps-soluble-head">
              <span>折合泵房常用水溶肥参考（防堵滴头）</span>
              <small v-if="eventSolubleMix.commercialConcPct != null">合计 {{ eventSolubleMix.totalText }} · 实配浓度约 {{ number(eventSolubleMix.commercialConcPct, 2) }}%</small>
            </div>
            <div class="ps-soluble-chips">
              <span v-for="item in eventSolubleMix.items" :key="item.key" class="ps-soluble-chip" :title="item.grade">
                {{ item.name }} <strong>{{ item.text }}</strong>
              </span>
            </div>
          </div>
        </div>
        <dl v-if="parsedEvent.extraNote || !parsedEvent.nutrients.length" class="ps-event-remark">
          <dt>{{ parsedEvent.nutrients.length ? '补充备注' : '作业备注' }}</dt>
          <dd>{{ parsedEvent.nutrients.length ? parsedEvent.extraNote : formatFarmRemark(event.remark) }}</dd>
        </dl>
      </div>
      <template #footer>
        <div class="ps-event-footer">
          <a v-if="eventRow?.fieldId" class="ps-text-button" :href="`#/fields?fieldId=${eventRow.fieldId}`" @click="eventOpen = false">
            前往地块查看农事档案 <ArrowRight aria-hidden="true" />
          </a>
          <span v-else></span>
          <el-button type="primary" @click="eventOpen = false">关闭</el-button>
        </div>
      </template>
    </el-dialog>
    </template>
  </section>
</template>
