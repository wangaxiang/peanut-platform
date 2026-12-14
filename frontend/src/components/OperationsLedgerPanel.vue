<script setup>
import { computed, ref, watch } from 'vue'
import { ArrowRight, Coin, DataAnalysis, Finished, Location, Plus, Refresh } from '@element-plus/icons-vue'
import { errorMessage, getOperationsLedger, number, statuses } from '../api/prescriptions'
import { displayActor, estimateSolubleFertilizers, formatFarmRemark, formatWaterFeel, parseFarmRemark } from '../api/irrigation'
import { tableTime } from '../composables/tableTime'
import { useScenarioStore } from '../stores/scenario'
import FieldEconomicsPanel from './FieldEconomicsPanel.vue'
const props = defineProps({ fieldId:Number, fieldChoices:{type:Array,default:()=>[]}, canCreate:Boolean, writable:Boolean })
const emit = defineEmits(['open','start'])
const type = ref(''), days = ref(180), revision = ref(0)
const scenarios = useScenarioStore()
const ledger = ref(null), loading = ref(false), error = ref(''), event = ref(null), eventRow = ref(null), eventOpen = ref(false)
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
const rowWaterFeel = row => row.mapType === 'irrigation' ? formatWaterFeel(row.actualWaterM3, fieldAreaById.value.get(row.fieldId)) : null
function openEvent(row) {
  event.value = row.farmEvent
  eventRow.value = row
  eventOpen.value = true
}
watch([()=>props.fieldId,type,days,revision,()=>scenarios.revision],async ([fieldId,mapType,days],_,cleanup)=>{
  const request=new AbortController()
  cleanup(()=>request.abort())
  error.value=''
  ledger.value=null
  loading.value=true
  try { ledger.value=await getOperationsLedger({fieldId:fieldId || undefined,mapType:mapType || undefined,days},request.signal) }
  catch (cause){ if(!request.signal.aborted) error.value=await errorMessage(cause) }
  finally { if(!request.signal.aborted) loading.value=false }
},{immediate:true})
const kpis = computed(()=>ledger.value?.kpis || {})
const savingsRates = computed(()=>[
  ['节肥', kpis.value.averageFertilizerSavingPct],
  ['减药', kpis.value.averagePesticideSavingPct],
])
const maxArea = computed(()=>Math.max(1,...(ledger.value?.byField || []).map(row=>row.areaMu)))
const maxCost = computed(()=>Math.max(1,...(ledger.value?.byField || []).map(row=>Math.abs(row.estimatedSavingYuan))))
const irrigationOnly = computed(() => type.value === 'irrigation')
const waterPrimary = computed(() => kpis.value.areaMu === 0 && kpis.value.totalWaterM3 > 0)
const recordedFarmEvents = computed(() => ledger.value?.timeline.filter(row => row.mapType === 'irrigation' && row.farmEvent).length ?? 0)
const maxWater = computed(() => Math.max(1,...(ledger.value?.byField || []).map(row => row.totalWaterM3)))
const reviewLink = id => '#/pest?fieldId='+id
</script>

<template>
  <section class="ps-ledger" aria-label="作业台账与效益">
    <div class="ps-card ps-ledger-filter">
      <div class="ps-inline bp-filterbar ps-ledger-controls">
        <el-select v-model="type" class="botanical-select" aria-label="台账作业类型" placeholder="全部作业类型" :empty-values="[null, undefined]"><el-option value="" label="全部作业类型" /><el-option value="fertilize" label="变量施肥" /><el-option value="spray" label="变量施药" /><el-option value="irrigation" label="水肥灌溉" /></el-select>
        <el-select v-model="days" class="botanical-select" aria-label="统计时段"><el-option :value="30" label="近 30 天" /><el-option :value="90" label="近 90 天" /><el-option :value="180" label="近 180 天" /></el-select>
      </div>
      <div class="ps-inline ps-ledger-filter-tools">
        <small class="ps-muted">{{ fieldId ? '当前地块' : '全部授权地块' }} · {{ days }} 天汇总</small>
        <el-button :icon="Refresh" :disabled="loading" @click="revision++">刷新</el-button>
      </div>
    </div>
    <FieldEconomicsPanel :field-id="fieldId" :days="days" :revision="revision" :writable="writable" />
    <div v-if="error" class="ps-card ps-error" role="alert">{{ error }}</div>
    <p v-if="loading" class="ps-card ps-muted" role="status">正在汇总作业台账…</p>
    <section v-if="ledger && kpis.executedCount===0 && !(kpis.irrigationExecutedCount > 0) && !kpis.rainSkipCount && !ledger.timeline.length" class="ps-card ps-placeholder ps-ledger-empty">
      <Finished aria-hidden="true" /><h2>所选时段暂无执行记录</h2>
      <p>确认并完成处方或水肥灌溉作业后，可在这里查看作业记录和节本节水效益。</p>
      <el-button v-if="canCreate" type="primary" :icon="Plus" @click="emit('start', irrigationOnly ? 'irrigation' : 'studio')">{{ irrigationOnly ? '前往水肥一体控制' : '前往变量处方工作室' }}</el-button>
    </section>
    <template v-else-if="ledger">
      <div v-if="irrigationOnly" class="ps-kpis ps-ledger-kpis">
        <article class="ps-card ps-kpi"><Finished /><span>累计水肥作业</span><strong>{{ number(kpis.irrigationExecutedCount,0) }} <small>次</small></strong><small>所选时段已完工</small></article>
        <article class="ps-card ps-kpi"><Location /><span>累计灌溉用水</span><strong>{{ number(kpis.totalWaterM3,2) }} <small>m³</small></strong><small>按控制器实测回执统计</small></article>
        <article class="ps-card ps-kpi"><DataAnalysis /><span>降雨智能避灌</span><strong :class="{ 'is-muted': !kpis.rainSkipCount }">{{ number(kpis.rainSkipCount,0) }} <small>次</small></strong><small>预计节水 {{ number(kpis.rainSkipSavedWaterM3,2) }} m³</small></article>
        <article class="ps-card ps-kpi" :class="{ 'ps-kpi-green': recordedFarmEvents > 0 }"><Coin /><span>已回写农事记录</span><strong :class="{ 'is-muted': !recordedFarmEvents }">{{ number(recordedFarmEvents,0) }} <small>条</small></strong><small>关联到已完工水肥作业</small></article>
      </div>
      <div v-else class="ps-kpis ps-ledger-kpis">
        <article class="ps-card ps-kpi"><Finished /><span>累计精准作业</span><strong>{{ number(kpis.executedCount + kpis.irrigationExecutedCount,0) }} <small>单</small></strong><small>处方 {{ kpis.executedCount }} 单<span v-if="kpis.irrigationExecutedCount"> · 水肥 {{ kpis.irrigationExecutedCount }} 次</span></small></article>
        <article class="ps-card ps-kpi"><Location /><span>{{ waterPrimary ? '累计灌溉用水' : '处方覆盖亩次' }}</span>
          <strong v-if="waterPrimary">{{ number(kpis.totalWaterM3,2) }} <small>m³</small></strong>
          <strong v-else>{{ number(kpis.areaMu) }} <small>亩次</small></strong>
          <small v-if="waterPrimary">按控制器实测回执统计</small>
          <small v-else-if="kpis.totalWaterM3 > 0">灌溉用水 {{ number(kpis.totalWaterM3,2) }} m³</small>
        </article>
        <article class="ps-card ps-kpi"><DataAnalysis /><span>平均节肥／减药率</span>
          <dl v-if="savingsRates.some(([,value])=>Number.isFinite(value))" class="ps-savings-rates">
            <div v-for="[label,value] in savingsRates" :key="label"><dt>{{ label }}</dt><dd>{{ Number.isFinite(value) ? number(value)+'%' : '暂无' }}</dd></div>
          </dl>
          <strong v-else class="is-muted">暂无</strong>
        </article>
        <article class="ps-card ps-kpi" :class="{ 'ps-kpi-green': kpis.estimatedSavingYuan > 0 }"><Coin /><span>累计估算节约</span><strong :class="{ 'is-muted': !kpis.estimatedSavingYuan }">¥{{ number(kpis.estimatedSavingYuan,0) }}</strong><small v-if="kpis.pendingEfficacyReviewCount">{{ kpis.pendingEfficacyReviewCount }} 单待复查防效</small><small v-else-if="!kpis.estimatedSavingYuan">暂无处方节本记录</small></article>
      </div>
      <section class="ps-card ps-section">
        <h2>地块作业对比</h2>
        <div v-if="ledger.byField.length" class="ps-bar-list">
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
        <p v-else class="ps-muted">所选时段暂无可对比的作业</p>
      </section>
      <section class="ps-card ps-section">
        <h2>执行记录</h2>
        <div v-if="ledger.timeline.length" class="ps-table-scroll">
          <table class="ps-table ps-ledger-table">
            <thead><tr><th>作业／地块</th><th>执行状态</th><th>作业时间</th><th>面积／用水</th><th>估算节约／来源</th><th>关联与复查</th></tr></thead>
            <tbody><tr v-for="row in ledger.timeline" :key="(row.mapType || 'rx') + '-' + row.id">
              <td><button type="button" class="ps-text-button" @click="emit('open',row)">{{ row.title || (row.mapType==='irrigation'?'水肥任务 #':'处方 #')+row.id }} <ArrowRight /></button><small>{{ row.fieldName }} · {{ row.mapType==='irrigation'?'水肥灌溉':row.mapType==='spray'?'施药':'施肥' }}</small></td>
              <td><span class="ps-status" :data-status="row.status">{{ statuses[row.status] || row.status }}</span><span v-if="row.isSimulated || row.actualSummary?.simulated" class="ps-sim">模拟执行</span></td>
              <td><time v-if="row.executedAt || row.confirmedAt" :datetime="row.executedAt || row.confirmedAt">{{ tableTime(row.executedAt || row.confirmedAt) }}</time><span v-else>—</span></td>
              <td>
                <template v-if="row.mapType === 'irrigation'">
                  <span>{{ row.actualWaterM3 == null ? '未上报' : number(row.actualWaterM3, 2) + ' m³' }}</span>
                  <small v-if="rowWaterFeel(row)">{{ rowWaterFeel(row).shortText }}</small>
                </template>
                <template v-else>{{ number(row.actualSummary?.coverageMu ?? row.summary?.total_area_mu) }} 亩</template>
              </td>
              <td><template v-if="row.mapType === 'irrigation'">{{ row.prescriptionId ? '处方 #' + row.prescriptionId : '—' }}</template><template v-else>¥{{ number(row.summary?.estimated_saving_yuan,0) }}</template></td>
              <td><button v-if="row.farmEvent" type="button" class="ps-text-button" @click="openEvent(row)">查看农事记录</button>
                <template v-if="row.mapType==='spray' && row.status==='executed'">
                  <a class="ps-text-button" :href="reviewLink(row.fieldId)">去病虫害页复查防效</a><small v-if="row.efficacyReviewMessage" class="ps-review">{{ row.efficacyReviewMessage }}</small>
                </template>
              </td>
            </tr></tbody>
          </table>
        </div>
        <p v-else class="ps-muted">暂无符合筛选条件的执行记录</p>
      </section>
    </template>
    <el-dialog v-model="eventOpen" title="关联农事记录" width="min(92vw, 620px)" align-center class="ps-dialog">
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
  </section>
</template>
