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

const props = defineProps({ fieldId:Number, days:Number, revision:Number, writable:Boolean })
const scenarios = useScenarioStore()
const report=ref(null), yieldEval=ref(null), error=ref(''), saving=ref(false), open=ref(false), editError=ref(''), refresh=ref(0)
const yieldMode=ref('dynamic')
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

const usingDynamic = computed(() => Boolean(props.fieldId && yieldEval.value && yieldMode.value === 'dynamic'))
const displayRevenuePerMu = computed(() => {
  if (usingDynamic.value) return Number(yieldEval.value.dynamicRevenuePerMu)
  return Number(report.value?.perMu?.expectedRevenuePerMu ?? 0)
})
const displayNetProfitPerMu = computed(() => {
  if (!report.value) return 0
  if (usingDynamic.value) {
    return Number((displayRevenuePerMu.value - Number(report.value.perMu.totalInputPerMu)).toFixed(2))
  }
  return Number(report.value.perMu.expectedNetProfitPerMu)
})
const revenueDeltaVsStatic = computed(() => {
  if (!usingDynamic.value || !report.value) return 0
  return Number((displayRevenuePerMu.value - Number(report.value.perMu.expectedRevenuePerMu)).toFixed(2))
})

watch([()=>props.fieldId,()=>props.days,()=>props.revision,()=>scenarios.revision,refresh],async ([fieldId,days],previous,cleanup)=>{
  const request=new AbortController()
  cleanup(()=>request.abort())
  if (fieldId!==previous?.[0] || days!==previous?.[1]) { report.value=null; yieldEval.value=null }
  if (fieldId!==previous?.[0]) open.value=false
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
  if (!valid.value || saving.value) return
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
  <section class="ps-card field-economics" aria-label="亩均投入与收益账本">
    <header class="economics-header">
      <div>
        <h2>亩均投入与收益账本</h2>
        <span v-if="report?.hasSimulatedData || yieldEval?.hasSimulatedData" class="economics-demo">含模拟实绩</span>
        <span v-if="yieldEval?.scenarioActive" class="economics-scenario">演练 · {{ yieldEval.scenarioName }}</span>
      </div>
      <div class="economics-tools">
        <div v-if="fieldId && yieldEval" class="economics-mode" role="group" aria-label="收益核算口径">
          <button type="button" :aria-pressed="yieldMode==='dynamic'" @click="yieldMode='dynamic'">动态模型估产</button>
          <button type="button" :aria-pressed="yieldMode==='static'" @click="yieldMode='static'">静态目标预算</button>
        </div>
        <el-button v-if="writable && fieldId && report?.profile" :icon="EditPen" @click="edit">调整本地单价与亩产</el-button>
      </div>
    </header>
    <p v-if="error" class="ps-error" role="alert">{{ error }}</p>
    <p v-else-if="!report" class="ps-muted" role="status">正在汇总亩均投入…</p>
    <p v-else-if="!report.byField.length" class="ps-muted">暂无可核算的地块。</p>
    <template v-else>
      <div class="economics-grid economics-kpis">
        <article><small>本季亩均投入</small><strong>{{ yuan(report.perMu.totalInputPerMu) }}<small>/亩</small></strong>
          <small>{{ fieldId ? '全田' : '全部地块' }}合计 {{ yuan(report.totals.totalInputYuan) }}</small></article>
        <article :class="{ quiet:!report.perMu.precisionSavingPerMu && !(usingDynamic && Number(yieldEval?.recoveredYuanPerMu) > 0) }">
          <small>精准作业亩均节本</small>
          <strong>{{ yuan(report.perMu.precisionSavingPerMu) }}<small>/亩</small></strong>
          <small v-if="usingDynamic && Number(yieldEval?.recoveredYuanPerMu) > 0">另估算精准田管挽回 {{ yuan(yieldEval.recoveredYuanPerMu) }}/亩</small>
          <small v-else>含节肥减药与降雨避灌</small>
        </article>
        <article>
          <small>{{ usingDynamic ? '预计亩产值（动态）' : '预计亩产值（目标）' }}</small>
          <strong>{{ yuan(displayRevenuePerMu) }}<small>/亩</small></strong>
          <small v-if="usingDynamic">{{ num1.format(yieldEval.estimatedYieldKgPerMu) }} kg/亩 × {{ yuan(yieldEval.qualityPricing.effectivePriceYuanPerKg) }}/kg</small>
          <small v-else-if="report.profile">{{ float.format(report.profile.targetYieldKgPerMu) }} kg/亩 × {{ yuan(report.profile.peanutPriceYuanPerKg) }}/kg</small>
          <small v-else>按各地块目标亩产和参考收购价加权</small>
        </article>
        <article class="economics-profit">
          <small>{{ usingDynamic ? '预计亩均毛利（动态）' : '预计亩均毛利（目标）' }}</small>
          <strong>{{ yuan(displayNetProfitPerMu) }}<small>/亩</small></strong>
          <small v-if="usingDynamic && revenueDeltaVsStatic < -1">较潜力基准少 {{ yuan(-revenueDeltaVsStatic) }}/亩（见下方归因）</small>
          <small v-else-if="usingDynamic && revenueDeltaVsStatic > 1">较潜力基准多 {{ yuan(revenueDeltaVsStatic) }}/亩</small>
          <small v-else-if="report.perMu.precisionSavingPerMu>0">较粗放管理每亩多 {{ yuan(report.perMu.precisionSavingPerMu) }}</small>
          <small v-else>按预计产值减去已归集投入</small>
        </article>
      </div>

      <AgentValueAuditStrip :field-id="fieldId" :revision="revision" />
      <FieldYieldEvaluationCard v-if="fieldId && yieldEval" :evaluation="yieldEval" :writable="writable" @calibrated="onCalibrated" />

      <div class="economics-breakdown-box">
        <div class="economics-cost-heading"><h3>成本构成</h3><small v-if="waterFeel">实灌 {{ volume.format(report.totals.totalWaterM3) }} m³ · {{ waterFeel.fullText }}</small></div>
        <div v-if="report.totals.totalInputYuan>0" class="economics-stack" aria-label="成本构成占比">
          <span v-for="row in report.breakdown.filter(item=>item.totalYuan>0)" :key="row.key"
            :title="row.label+' '+float.format(row.sharePct)+'%'" :style="{ background:palette[row.key], flexGrow:row.totalYuan }" />
        </div>
        <dl class="economics-cost-strip">
          <div v-for="row in report.breakdown" :key="row.key" :class="{ quiet:!row.totalYuan }">
            <dt><i :style="{background:palette[row.key]}" />{{ row.label }}<span v-if="row.totalYuan>0" class="economics-share">{{ float.format(row.sharePct) }}%</span></dt>
            <dd><strong>{{ yuan(row.perMuYuan) }}</strong><small>/亩</small></dd>
          </div>
        </dl>
      </div>
      <details class="economics-notes">
        <summary>核算口径</summary>
        <ul>
          <li v-for="note in report.notes" :key="note">{{ note }}</li>
          <li v-if="fieldId && yieldEval">动态估产基于 Peanut-SCYR v2 模型（分生育期产量构成递推 + 复合逆境耦合 + 1D 遥感同化 + 品质分级折价），可一键切换对比静态目标预算。</li>
        </ul>
        <table v-if="!fieldId && report.byField.length>1">
          <thead><tr><th>地块</th><th>亩均投入</th><th>预计亩均毛利</th></tr></thead>
          <tbody><tr v-for="row in report.byField" :key="row.fieldId"><th scope="row">{{ row.fieldName }}</th>
            <td>{{ yuan(row.perMu.totalInputPerMu) }}</td><td>{{ yuan(row.perMu.expectedNetProfitPerMu) }}</td></tr></tbody>
        </table>
      </details>
    </template>
    <el-dialog v-model="open" title="调整本地单价与亩产" width="min(92vw, 600px)" align-center append-to-body
      :close-on-click-modal="!saving" :close-on-press-escape="!saving" :show-close="!saving" class="field-economics-dialog">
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

<style scoped>
.field-economics { padding:18px 20px; }
.field-economics,.economics-form { font-variant-numeric:tabular-nums; }
.economics-header,.economics-header>div,.economics-cost-heading,.economics-tools { display:flex; flex-wrap:wrap; align-items:center; gap:8px; }
.economics-header { justify-content:space-between; margin-bottom:13px; }
.economics-header h2,.economics-cost-heading h3 { margin:0; }
.economics-header h2 { font-size:1.02rem; }
.economics-demo { padding:2px 8px; border:1px solid #e8e2cd; border-radius:999px; background:#faf7ec; color:#665d43; font-size:.72rem; }
.economics-scenario { padding:2px 8px; border:1px solid #e3cf9a; border-radius:999px; background:#fbf3db; color:#755511; font-size:.72rem; font-weight:650; }
.economics-mode { display:inline-flex; padding:2px; border-radius:999px; background:#edf3ef; border:1px solid #d9e7de; }
.economics-mode button { border:0; background:transparent; color:#4b675a; padding:4px 10px; border-radius:999px; font:inherit; font-size:.76rem; font-weight:650; cursor:pointer; }
.economics-mode button[aria-pressed="true"] { background:#fff; color:#14563b; box-shadow:0 1px 3px rgba(16,54,38,.08); }
.economics-grid { display:grid; grid-template-columns:repeat(4,minmax(0,1fr)); gap:10px; }
.economics-grid article { display:grid; align-content:start; gap:5px; border:1px solid #e0eae3; border-radius:12px; padding:12px 14px; background:#f8faf8; }
.economics-grid strong { color:#1c4d39; font-size:clamp(1.06rem,1.65vw,1.38rem); overflow-wrap:anywhere; letter-spacing:-.01em; }
.economics-grid small,.economics-cost-heading small,.economics-notes { color:#52695c; font-size:.76rem; }
.economics-grid strong small { margin-left:3px; font-weight:500; font-size:.75rem; white-space:nowrap; }
.economics-kpis .economics-profit { border-color:#b9d5c2; background:linear-gradient(135deg,#f4fbf6,#e9f6ee); }
.economics-kpis .economics-profit strong { color:#154f36; }
.economics-grid .quiet strong { color:#6c7f76; }
.economics-breakdown-box { margin-top:12px; padding:12px 14px; border-radius:12px; background:#f7faf8; border:1px solid #e4ede7; }
.economics-cost-heading { justify-content:space-between; margin:0 0 8px; }
.economics-cost-heading h3 { font-size:.84rem; color:#2b4b3d; }
.economics-stack { display:flex; overflow:hidden; border-radius:999px; height:8px; margin-bottom:11px; gap:2px; background:#e8efe9; }
.economics-stack span { flex-basis:0; min-width:3px; border-radius:999px; }
.economics-cost-strip { margin:0; display:grid; grid-template-columns:repeat(4,minmax(0,1fr)); gap:8px 0; }
.economics-cost-strip > div { display:grid; gap:3px; padding:0 12px; border-left:1px solid #dfeae2; }
.economics-cost-strip > div:first-child { padding-left:0; border-left:0; }
.economics-cost-strip dt { display:flex; align-items:center; gap:5px; font-size:.76rem; color:#4f685c; }
.economics-cost-strip i { display:inline-block; width:8px; height:8px; border-radius:2px; flex:none; }
.economics-share { margin-left:auto; color:#647b70; font-size:.73rem; }
.economics-cost-strip dd { margin:0; display:flex; align-items:baseline; gap:2px; color:#1f4f3c; }
.economics-cost-strip dd strong { font-size:.98rem; font-weight:720; }
.economics-cost-strip dd small { font-size:.72rem; color:#5a7065; }
.economics-cost-strip .quiet i { opacity:.35; }
.economics-cost-strip .quiet dd strong { color:#7a8d84; }
.economics-notes { margin-top:10px; }
.economics-notes summary { cursor:pointer; min-height:24px; display:list-item; align-content:center; }
.economics-notes ul { padding-left:20px; margin:5px 0; }
.economics-notes th,.economics-notes td { padding:3px 8px; text-align:left; }
.economics-form { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; }
.economics-form > div { display:grid; gap:4px; color:#2c493b; }
.economics-form > div small,.economics-form > p { font-size:.8rem; color:#567064; }
.economics-form > p { grid-column:1/-1; margin:0; }
.economics-form :deep(.el-input-number) { width:100%; }
.economics-dialog-actions { display:flex; justify-content:flex-end; gap:8px; flex-wrap:wrap; }
.economics-dialog-actions :deep(.el-button) { margin:0; }
.economics-dialog-actions :deep(.el-button:first-child) { margin-inline-end:auto; }
:global(.el-dialog.field-economics-dialog) { --el-dialog-padding-primary:24px; border-radius:18px; }
:global(.field-economics-dialog .el-dialog__header) { border-bottom:1px solid #e0e9e2; }
:global(.field-economics-dialog .el-dialog__footer) { border-top:1px solid #e0e9e2; }
@media(max-width:720px) {
  .economics-grid { grid-template-columns:repeat(2,minmax(0,1fr)); }
  .economics-cost-strip { grid-template-columns:repeat(2,minmax(0,1fr)); gap:10px 12px; }
  .economics-cost-strip > div { padding:0; border-left:0; }
}
@media(pointer:coarse) {
  .economics-header :deep(.el-button),.economics-dialog-actions :deep(.el-button),.economics-form :deep(.el-input__wrapper) { min-height:44px; }
  .economics-form :deep(input) { font-size:16px; }
}
@media (prefers-reduced-motion:reduce) {
  :global(.dialog-fade-enter-active:has(.field-economics-dialog)), :global(.dialog-fade-leave-active:has(.field-economics-dialog)),
  :global(.dialog-fade-enter-active .field-economics-dialog), :global(.dialog-fade-leave-active .field-economics-dialog) { transition:none!important; animation:none!important; }
}
</style>
