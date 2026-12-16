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

const props = defineProps({ fieldId:Number, fieldName:String, days:Number, revision:Number, writable:Boolean, activity:Object, rainSkips:Object, hasSimulated:Boolean })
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
const palette={base:'#789781',fertilizer:'#9bb588',pesticide:'#c7ab70',water:'#80afb5'}

const netProfit = computed(() => yieldEval.value
  ? yieldEval.value.dynamicRevenuePerMu - report.value.perMu.totalInputPerMu
  : report.value.perMu.expectedNetProfitPerMu)
const price = computed(() => yieldEval.value?.qualityPricing.effectivePriceYuanPerKg ?? report.value?.profile?.peanutPriceYuanPerKg)
const completed = computed(() => props.activity ? props.activity.executedCount + props.activity.irrigationExecutedCount : null)

watch([()=>props.fieldId,()=>props.days,()=>props.revision,()=>scenarios.revision,refresh],async ([fieldId,days],previous,cleanup)=>{
  const request=new AbortController()
  cleanup(()=>request.abort())
  if (fieldId!==previous?.[0] || days!==previous?.[1]) { report.value=null; yieldEval.value=null }
  if (fieldId!==previous?.[0] || days!==previous?.[1]) { open.value=false; methodsOpen.value=false }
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
    if (!request.signal.aborted) error.value=await errorMessage(cause)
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
    <header class="ledger-heading economics-heading">
      <h2>经营账本</h2>
      <div class="economics-tools">
        <span class="ledger-muted">{{ fieldName || (fieldId ? '当前地块' : '全部授权地块') }} · 近 {{ days }} 天</span>
        <span v-if="hasSimulated || report?.hasSimulatedData || yieldEval?.hasSimulatedData" class="ledger-simulation">含模拟数据</span>
        <el-button v-if="writable && fieldId && report?.profile" :icon="EditPen" @click="edit">调单价与基准</el-button>
      </div>
    </header>
    <p v-if="error" class="ps-error" role="alert">{{ error }}</p>
    <p v-else-if="!report" class="ledger-muted" role="status">正在汇总亩均投入…</p>
    <p v-else-if="!report.byField.length" class="ledger-muted">暂无可核算的地块。</p>
    <template v-else>
      <div class="economics-kpis">
        <article class="ledger-card">
          <span>本季亩均投入</span>
          <strong :class="{ quiet: !report.perMu.totalInputPerMu }">{{ yuan(report.perMu.totalInputPerMu) }} <small>/亩</small></strong>
          <small>{{ fieldId ? '全田' : '全部地块' }}合计 {{ yuan(report.totals.totalInputYuan) }}</small>
        </article>
        <article class="ledger-card">
          <span>{{ yieldEval ? '动态预计亩产' : '预计亩产值' }}</span>
          <strong v-if="yieldEval">{{ num1.format(yieldEval.estimatedYieldKgPerMu) }} <small>kg/亩</small></strong>
          <strong v-else>{{ yuan(report.perMu.expectedRevenuePerMu) }} <small>/亩</small></strong>
          <small v-if="yieldEval">长势 {{ yieldEval.healthGrade }} 级 · {{ yieldEval.healthScore }} 分</small>
          <small v-else>按目标亩产与参考收购价估算</small>
        </article>
        <article class="ledger-card economics-profit">
          <span>预计亩均毛利</span>
          <strong :class="{ quiet: !netProfit }">{{ yuan(netProfit) }} <small>/亩</small></strong>
          <small>
            <template v-if="price != null">按 {{ yuan(price) }}/kg</template><template v-else>按预计产值减投入</template>
            <template v-if="yieldEval?.recoveredYuanPerMu > 0"> · 含管理挽回 {{ yuan(yieldEval.recoveredYuanPerMu) }}/亩</template>
            <template v-else-if="report.perMu.precisionSavingPerMu > 0"> · 含作业节本 {{ yuan(report.perMu.precisionSavingPerMu) }}/亩</template>
          </small>
        </article>
        <article class="ledger-card">
          <span>精准作业汇总</span>
          <strong :class="{ quiet: !completed }">{{ completed == null ? '—' : num1.format(completed) }} <small v-if="completed != null">单</small></strong>
          <small v-if="activity">
            处方 {{ activity.executedCount }} 单 · 水肥 {{ activity.irrigationExecutedCount }} 次 · 用水 {{ volume.format(activity.totalWaterM3) }} m³
            <template v-if="rainSkips?.rainSkipCount > 0"> · 避灌 {{ rainSkips.rainSkipCount }} 次（节水 {{ volume.format(rainSkips.rainSkipSavedWaterM3) }} m³）</template>
          </small>
        </article>
      </div>

      <div class="economics-analysis" :class="{ 'has-growth': fieldId && yieldEval }">
        <FieldYieldEvaluationCard v-if="fieldId && yieldEval" :key="fieldId" :evaluation="yieldEval"
          :target-yield-kg-per-mu="report.profile?.targetYieldKgPerMu" :writable="writable" @calibrated="onCalibrated" />
        <section class="ledger-card economics-cost" aria-labelledby="ledger-cost-title">
          <header class="ledger-heading">
            <h3 id="ledger-cost-title">亩均成本构成</h3>
            <button type="button" class="ledger-link" @click="methodsOpen = true">核算口径</button>
          </header>
          <div v-if="report.totals.totalInputYuan > 0" class="economics-stack" aria-hidden="true">
            <span v-for="row in report.breakdown.filter(item => item.totalYuan > 0)" :key="row.key"
              :style="{ background:palette[row.key], flexGrow:row.totalYuan }" />
          </div>
          <dl class="economics-cost-list">
            <div v-for="row in report.breakdown" :key="row.key" :class="{ quiet: !row.totalYuan }">
              <dt><i :style="{ background:palette[row.key] }" aria-hidden="true" />{{ row.label }} <small v-if="row.totalYuan > 0">{{ float.format(row.sharePct) }}%</small></dt>
              <dd>{{ yuan(row.perMuYuan) }} <small>/亩</small></dd>
            </div>
          </dl>
          <AgentValueAuditStrip :field-id="fieldId" :revision="revision" />
        </section>
      </div>
      <el-dialog v-model="methodsOpen" title="核算口径" width="min(92vw, 640px)" align-center class="ledger-detail-dialog">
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
            <li v-if="waterFeel">实灌 {{ volume.format(report.totals.totalWaterM3) }} m³ · {{ waterFeel.fullText }}</li>
          </ul>
          <table v-if="!fieldId && report.byField.length >= 2" class="ps-table">
            <thead><tr><th scope="col">地块</th><th scope="col">亩均投入</th><th scope="col">预计亩均毛利</th></tr></thead>
            <tbody><tr v-for="row in report.byField" :key="row.fieldId"><th scope="row">{{ row.fieldName }}</th>
              <td>{{ yuan(row.perMu.totalInputPerMu) }}</td><td>{{ yuan(row.perMu.expectedNetProfitPerMu) }}</td></tr></tbody>
          </table>
        </div>
      </el-dialog>
    </template>
    <el-dialog v-model="open" title="调单价与基准" width="min(92vw, 600px)" align-center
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
