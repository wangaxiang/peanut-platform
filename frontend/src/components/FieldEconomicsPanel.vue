<script setup>
import AgentValueAuditStrip from './AgentValueAuditStrip.vue'
import { computed, reactive, ref, watch } from 'vue'
import { EditPen } from '@element-plus/icons-vue'
import { ElDialog, ElInputNumber } from 'element-plus'
import { getFieldEconomics, getFieldYieldEvaluation, updateFieldEconomicsProfile } from '../api/fields'
import { formatWaterFeel } from '../api/irrigation'
import { errorMessage } from '../api/prescriptions'
import { useScenarioStore } from '../stores/scenario'
import FieldYieldEvaluationCard from './FieldYieldEvaluationCard.vue'
import LedgerChart from './LedgerChart.vue'

const props = defineProps({ fieldId:Number, days:Number, revision:Number, writable:Boolean, activity:Object, hasSimulated:Boolean })
const scenarios = useScenarioStore()
const report=ref(null), yieldEval=ref(null), error=ref(''), saving=ref(false), open=ref(false), editError=ref(''), refresh=ref(0)
const methodsOpen = ref(false)
const form=reactive({})
const fields=[
  ['waterYuanPerM3','水电综合单价','元/m³'],
  ['fertilizerYuanPerKgPure','纯养分单价','元/kg'],
  ['pesticideYuanPerMu','单次施药成本','元/亩'],
  ['baseFarmingYuanPerMu','基础农事成本','元/亩'],
  ['targetYieldKgPerMu','潜力基准干果亩产','kg/亩'],
  ['peanutPriceYuanPerKg','基准干果收购价','元/kg'],
]
const money=new Intl.NumberFormat('zh-CN',{style:'currency',currency:'CNY',currencyDisplay:'narrowSymbol'})
const float=new Intl.NumberFormat('zh-CN',{maximumFractionDigits:2})
const num1=new Intl.NumberFormat('zh-CN',{maximumFractionDigits:1})
const yuan = value => money.format(value)
const volume=new Intl.NumberFormat('zh-CN',{minimumFractionDigits:2,maximumFractionDigits:2})
const waterFeel=computed(()=>formatWaterFeel(report.value?.totals.totalWaterM3,report.value?.totals.totalAreaMu))
const valid=computed(()=>fields.every(([key])=>Number.isFinite(form[key]) && form[key]>=(key==='targetYieldKgPerMu'?0.01:0)))
const palette={base:'#528268',fertilizer:'#90a370',pesticide:'#c3a05d',water:'#77a9bd'}
const costItems = computed(() => (report.value?.breakdown ?? []).filter(row => Number(row.totalYuan) > 0))
const ringOption = computed(() => {
  const items = costItems.value
  return colors => ({
    tooltip: { trigger:'item', formatter:({ data }) => `${data.name}\n${float.format(data.share)}% · ${yuan(data.perMu)} /亩` },
    series: [{ type:'pie', radius:['56%','78%'], label:{ show:false }, labelLine:{ show:false },
      itemStyle:{ borderColor:colors.paper, borderWidth:2 },
      data:items.map(row => ({ name:row.label, value:Number(row.totalYuan), perMu:row.perMuYuan,
        share:row.sharePct, itemStyle:{ color:palette[row.key] } })) }],
  })
})

const netProfit = computed(() => yieldEval.value
  ? yieldEval.value.dynamicRevenuePerMu - report.value.perMu.totalInputPerMu
  : report.value.perMu.expectedNetProfitPerMu)
const price = computed(() => yieldEval.value?.qualityPricing?.effectivePriceYuanPerKg ?? report.value?.profile?.peanutPriceYuanPerKg)
const completed = computed(() => props.activity ? props.activity.executedCount + props.activity.irrigationExecutedCount : null)
const gradeTone = computed(() => ({ C:'warn', D:'danger' })[yieldEval.value?.healthGrade])

watch([()=>props.fieldId,()=>props.days,()=>props.revision,()=>scenarios.revision,refresh],async ([fieldId,days],previous,cleanup)=>{
  const request=new AbortController()
  cleanup(()=>request.abort())
  if (fieldId!==previous?.[0] || days!==previous?.[1]) {
    report.value=null
    yieldEval.value=null
    open.value=false
    methodsOpen.value=false
  }
  error.value=''
  try {
    const [econRes, evalRes] = await Promise.all([
      getFieldEconomics({fieldId,days},request.signal),
      fieldId ? getFieldYieldEvaluation(fieldId,request.signal).catch(()=>null) : Promise.resolve(null),
    ])
    if (!request.signal.aborted) {
      report.value=econRes
      yieldEval.value=evalRes
    }
  } catch(cause) {
    const message = await errorMessage(cause)
    if (!request.signal.aborted) error.value=message
  }
},{immediate:true})

function edit() {
  Object.assign(form,report.value.profile)
  editError.value=''
  open.value=true
}
async function save() {
  if (!props.writable || !valid.value || saving.value) return
  const id=props.fieldId
  saving.value=true
  editError.value=''
  try {
    await updateFieldEconomicsProfile(id,{...form})
    if (id===props.fieldId) { open.value=false; refresh.value++ }
  } catch(cause) {
    if (id===props.fieldId) editError.value=await errorMessage(cause)
  } finally { saving.value=false }
}
function onCalibrated(updated) {
  yieldEval.value = updated
}
</script>


<template>
  <section class="field-economics" aria-label="经营账本">
    <p v-if="error" class="ps-error" role="alert">{{ error }}</p>
    <p v-else-if="!report" class="ledger-muted" role="status">正在汇总亩均投入…</p>
    <p v-else-if="!report.byField.length" class="ledger-muted">暂无可核算的地块。</p>
    <template v-else>
      <div class="economics-analysis">
      <section class="ledger-card economics-hero" aria-labelledby="ledger-profit-title">
        <div class="economics-hero-head">
          <h2 id="ledger-profit-title">预计亩均毛利</h2>
          <div class="economics-tools">
            <button type="button" class="ledger-link" @click="methodsOpen = true">估产与核算详情</button>
            <button v-if="writable && fieldId && report.profile" type="button" class="ledger-link economics-edit" @click="edit"><EditPen aria-hidden="true" />调单价</button>
          </div>
        </div>
        <div class="economics-profit">
          <strong>{{ yuan(netProfit) }} <small>/亩</small></strong>
          <div class="economics-tags">
            <span v-if="yieldEval" class="economics-growth" :data-tone="gradeTone">
              长势 {{ yieldEval.healthGrade }} 级 · 预计亩产 {{ num1.format(yieldEval.estimatedYieldKgPerMu) }} kg/亩
            </span>
            <span v-if="hasSimulated || report.hasSimulatedData || yieldEval?.hasSimulatedData" class="ledger-simulation">含模拟数据</span>
          </div>
        </div>
        <dl class="economics-secondary">
          <div><dt>本季亩均投入</dt><dd>{{ yuan(report.perMu.totalInputPerMu) }} <small>/亩</small></dd></div>
          <div><dt>精准作业完工</dt><dd>{{ completed == null ? '—' : num1.format(completed) }} <small v-if="completed != null">单</small></dd></div>
        </dl>
      </section>

        <section class="ledger-card economics-cost" aria-labelledby="ledger-cost-title">
          <header class="ledger-heading">
            <h3 id="ledger-cost-title">亩均成本构成</h3>
          </header>
          <div v-if="costItems.length" class="economics-cost-content">
            <div class="economics-ring">
              <LedgerChart class="economics-ring-chart" :option="ringOption" label="亩均成本构成环形图" />
              <div class="economics-ring-label"><span>亩均投入</span><strong>{{ yuan(report.perMu.totalInputPerMu) }}</strong></div>
            </div>
            <dl class="economics-cost-list">
              <div v-for="row in costItems" :key="row.key">
                <dt><i :style="{ background:palette[row.key] }" aria-hidden="true" />{{ row.label }} <small>{{ float.format(row.sharePct) }}%</small></dt>
                <dd>{{ yuan(row.perMuYuan) }} <small>/亩</small></dd>
              </div>
            </dl>
          </div>
          <p v-else class="ledger-chart-empty">当前统计时段尚未发生投入成本。</p>
        </section>
      </div>
      <el-dialog append-to-body v-model="methodsOpen" title="估产与核算详情" width="min(92vw, 880px)" align-center class="ledger-detail-dialog">
        <FieldYieldEvaluationCard :key="fieldId" :evaluation="yieldEval" :field-selected="!!fieldId"
          :target-yield-kg-per-mu="report.profile?.targetYieldKgPerMu" :writable="writable" @calibrated="onCalibrated" />
          <AgentValueAuditStrip :field-id="fieldId" :revision="revision" />
        <div class="ledger-methods">
          <table class="ps-table">
            <thead><tr><th scope="col">每亩核算</th><th v-if="yieldEval" scope="col">动态估算</th><th scope="col">静态目标预算</th></tr></thead>
            <tbody>
              <tr><th scope="row">预计产值</th><td v-if="yieldEval">{{ yuan(yieldEval.dynamicRevenuePerMu) }}</td><td>{{ yuan(report.perMu.expectedRevenuePerMu) }}</td></tr>
              <tr><th scope="row">预计毛利</th><td v-if="yieldEval">{{ yuan(netProfit) }}</td><td>{{ yuan(report.perMu.expectedNetProfitPerMu) }}</td></tr>
              <tr v-if="report.profile"><th scope="row">估算单价</th><td v-if="yieldEval">{{ yuan(price) }}/kg</td><td>{{ yuan(report.profile.peanutPriceYuanPerKg) }}/kg</td></tr>
            </tbody>
          </table>
          <ul>
            <li v-for="note in report.notes" :key="note">{{ note }}</li>
            <li v-if="yieldEval">动态产值采用 Peanut-SCYR v2 的分阶段估产与品质分级价；静态预算采用目标亩产与参考收购价。</li>
            <li>作业与投入按近 {{ days }} 天汇总，动态估产采用本季数据。</li>
            <li>{{ fieldId ? '全田' : '全部地块' }}投入合计 {{ yuan(report.totals.totalInputYuan) }}。</li>
            <li v-if="report.perMu.precisionSavingPerMu > 0">估算精准作业节本 {{ yuan(report.perMu.precisionSavingPerMu) }}/亩。</li>
            <li v-if="activity">完工处方 {{ activity.executedCount }} 单，水肥作业 {{ activity.irrigationExecutedCount }} 次。</li>
            <li v-if="waterFeel">实灌 {{ volume.format(report.totals.totalWaterM3) }} m³ · {{ waterFeel.fullText }}</li>
            <li v-if="activity?.rainSkipCount > 0">避灌 {{ activity.rainSkipCount }} 次，估算节水 {{ volume.format(activity.rainSkipSavedWaterM3) }} m³。</li>
          </ul>
          <table v-if="!fieldId && report.byField.length >= 2" class="ps-table">
            <thead><tr><th scope="col">地块</th><th scope="col">亩均投入</th><th scope="col">预计亩均毛利</th></tr></thead>
            <tbody><tr v-for="row in report.byField" :key="row.fieldId"><th scope="row">{{ row.fieldName }}</th>
              <td>{{ yuan(row.perMu.totalInputPerMu) }}</td><td>{{ yuan(row.perMu.expectedNetProfitPerMu) }}</td></tr></tbody>
          </table>
        </div>
      </el-dialog>
    </template>
    <el-dialog append-to-body v-model="open" title="调单价与基准" width="min(92vw, 600px)" align-center
      :close-on-click-modal="!saving" :close-on-press-escape="!saving" :show-close="!saving" class="ledger-detail-dialog">
      <form class="economics-form" @submit.prevent="save">
        <div v-for="[key,label,unit] in fields" :key="key">
          <label :for="'econ-'+key">{{ label }}</label><small>{{ unit }}</small>
          <el-input-number :id="'econ-'+key" v-model="form[key]" :min="key==='targetYieldKgPerMu'?0.01:0"
            :max="999999.99" :precision="2" :step="0.1" :controls="false" :disabled="saving" />
        </div>
        <p>潜力基准干果亩产是理想水肥下的理论上限，动态模型会在此基础上按环境与病虫害实况进行修正；基础农事成本可设为零以查看变动作业成本。</p>
        <p v-if="editError" class="ps-error" role="alert">{{ editError }}</p>
      </form>
      <template #footer>
        <div class="economics-dialog-actions">
          <el-button :disabled="saving" @click="Object.assign(form, report.defaultProfile)">恢复默认参考价</el-button>
          <el-button :disabled="saving" @click="open=false">取消</el-button>
          <el-button type="primary" :loading="saving" :disabled="!valid" @click="save">保存参数</el-button>
        </div>
      </template>
    </el-dialog>
  </section>
</template>
