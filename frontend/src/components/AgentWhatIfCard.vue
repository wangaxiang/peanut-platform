<script setup>
import { computed } from 'vue'
import { formatWaterFeel } from '../api/irrigation'
const props = defineProps({ comparison:Object, preview:Object, fieldId:Number, budget:Number, blocked:Boolean })
const metrics = [
  ['yieldKgPerMu','预计产量','kg/亩'], ['priceYuanPerKg','分级均价','元/kg'],
  ['savedYuanPerMu','7 日可挽回损失','元/亩'], ['costYuanPerMu','投入成本','元/亩'], ['marginalRoi','边际 ROI',':1'],
]
const recommendation = computed(() => props.comparison.whatIf.recommended)
const observing = computed(() => recommendation.value.action === 'OBSERVE' ||
  (recommendation.value.label === '继续观察' && !(recommendation.value.costYuanPerMu > 0) && !(recommendation.value.savedYuanPerMu > 0)))
const comparisonOptions = computed(() => {
  const options = props.comparison.options
  if (!observing.value) return options
  const interventions = options.filter(o => o.action && o.action !== 'OBSERVE' && !o.action.startsWith('REVIEW_') && o.feasible !== false)
  return interventions.length ? options.filter(o => o.action === 'OBSERVE' || interventions.includes(o)) : []
})
const water = computed(() => props.preview?.waterM3PerTreatedMu > 0 && formatWaterFeel(props.preview.waterM3PerTreatedMu,1))
const decimal = n => n > 0 ? n.toFixed(2) : '—'
</script>
<template>
  <section class="forecast">
    <header>7 日损益推演 <small v-if="budget != null">预算 {{ budget }} 元/亩</small></header>
    <div v-if="observing" class="observe-summary">
      <strong>{{ blocked || comparison.whatIf.atRiskYuanPerMu > 0 ? '推荐继续观察（无需新增投入）' : '当前农情平稳 · 推荐继续观察（无需新增投入）' }}</strong>
      <dl>
        <div v-for="[metric,label,unit] in metrics.slice(0,2).filter(([key]) => Number.isFinite(recommendation[key]))" :key="metric">
          <dt>{{ label }}</dt><dd>{{ recommendation[metric].toFixed(2) }} {{ unit }}</dd>
        </div>
      </dl>
    </div>
    <div v-else class="pair">
      <section v-for="key in ['observe','recommended']" :key="key" :class="key">
        <strong>{{ key === 'observe' ? '继续观察' : '推荐协同方案' }}</strong>
        <small class="action">{{ key === 'observe' ? '不新增投入' : comparison.whatIf.recommended.label }}</small>
        <div v-for="[metric,label,unit] in metrics" :key="metric">
          <small>{{ label }}</small>
          <b v-if="comparison.whatIf[key][metric] > 0">{{ comparison.whatIf[key][metric].toFixed(metric === 'marginalRoi' ? 1 : 2) }}<em :class="{ ratio:unit === ':1' }">{{ unit }}</em></b>
          <span v-else>—</span>
        </div>
      </section>
    </div>
    <table v-if="comparisonOptions.length">
      <thead><tr><th>方案</th><th>投入<small>元/亩</small></th><th>止损<small>元/亩</small></th><th>ROI</th></tr></thead>
      <tbody><tr v-for="o in comparisonOptions" :key="o.action + o.coverage" :class="{ best:o.recommended, over:!o.withinBudget }">
        <td>{{ o.label }} <mark v-if="o.recommended">推荐</mark><mark v-else-if="!o.withinBudget">超预算</mark></td>
        <td>{{ decimal(o.costYuanPerMu) }}</td><td>{{ decimal(o.savedYuanPerMu) }}</td>
        <td>{{ o.marginalRoi > 0 ? o.marginalRoi.toFixed(1) + ':1' : '—' }}</td>
      </tr></tbody>
    </table>
    <footer v-if="!observing && preview && preview.action !== 'OBSERVE'">
      <strong>拟定作业参数预览</strong>
      <a :href="'#/operations?tab=' + (water ? 'irrigation' : 'studio') + '&fieldId=' + fieldId">前往精准作业 →</a>
      <p>{{ comparison.whatIf.recommended.label }} · {{ preview.advisory }}</p>
      <div v-if="water" class="water">
        <span>亩均 {{ decimal(preview.waterM3PerTreatedMu) }} m³/亩</span>
        <span>总量 {{ decimal(preview.totalWaterM3) }} m³</span>
        <span>{{ water.feel }} {{ water.depthMm.toFixed(1) }} mm</span>
        <span v-if="preview.calciumNitrateKg > 0">水溶硝酸钙 {{ decimal(preview.calciumNitrateKg) }} kg</span>
        <span v-if="preview.solutionPct > 0">肥液浓度 {{ preview.solutionPct.toFixed(3) }}%</span>
      </div>
    </footer>
  </section>
</template>
<style scoped>
.forecast { background:white; border:1px solid #dce8e0; border-radius:15px; padding:14px; color:#224435; font-size:13px }
header { display:flex; align-items:center; justify-content:space-between; font-weight:600; font-size:15px }
small { color:#60776b; font-size:12px; font-weight:400 }
.observe-summary { margin-top:10px; padding:9px 11px; border:1px solid #cce5d4; border-radius:10px; background:#edf7f0; color:#155e42; }
.observe-summary dl,.observe-summary dl div { display:flex; flex-wrap:wrap; align-items:baseline; gap:4px 12px; }
.observe-summary dl { margin:4px 0 0; gap:3px 16px; }
.observe-summary dl:empty { display:none; }
.observe-summary dt { font-size:.75rem; }
.observe-summary dd { margin:0; font-weight:650; font-variant-numeric:tabular-nums; }
:global(.is-dark .forecast .observe-summary) { background:#203e31; border-color:#315342; color:#b2f2c8; }
.pair { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:9px; margin:12px 0 }
.pair section { padding:12px; background:#f6f9f6; border-radius:11px; border:1px solid #e6ede8 }
.pair .recommended { background:#edf7f0; border-color:#cce5d4; color:#155e42 }
.pair div { display:flex; align-items:baseline; justify-content:space-between; flex-wrap:wrap; gap:2px; margin-top:10px }
em { font-style:normal; font-size:11px; font-weight:400; margin-left:3px }
.ratio { margin-left:0; font:inherit }
.action { display:block; margin-top:4px; line-height:1.5 }
.pair section { display:grid; grid-template-rows:subgrid; grid-row:span 7 }
.pair { row-gap:0 }
span,.over { color:#7a8982 }
table { border-collapse:collapse; width:100%; font-size:12px }
th,td { padding:8px 3px; text-align:right; border-top:1px solid #e5eee7; white-space:nowrap }
th { color:#64776c; font-weight:400 }
th small { display:block; font-size:10px }
tr > :first-child { text-align:left; white-space:normal; width:47%; line-height:1.6 }
.best { color:#155e42; font-weight:600 }
mark { font-size:11px; background:#e4f3e8; color:inherit; border-radius:5px; padding:2px 4px; white-space:nowrap }
.over mark { background:#f1f3f2 }
footer { border-top:1px solid #dce8e0; padding-top:12px; margin-top:7px; line-height:1.6 }
footer a { float:right; color:#155e42; font-size:12px; min-height:24px }
p { margin:6px 0 }
.water { display:flex; flex-wrap:wrap; gap:5px; margin-bottom:7px }
.water span { padding:3px 6px; background:#f6f9f6; color:#395c49; font-size:12px; border-radius:6px }
@media(max-width:490px){.pair div { flex-direction:column }.forecast,.pair section { padding:10px } footer a { min-height:44px; display:flex; align-items:center }}
</style>
