<script setup>
import { computed, ref, watch } from 'vue'
import { ArrowDown, ArrowRight } from '@element-plus/icons-vue'
import { getAgronomyRadar } from '../api/agronomyRadar'
import { useScenarioStore } from '../stores/scenario'

const props = defineProps({ fieldId: Number })
const store = useScenarioStore()
const report = ref(null)
const current = ref('')
const failed = ref(false)
const fungusLabels = { inactive:'未到监测期', low:'低风险', medium:'中风险', high:'高风险' }
const growthLabels = { inactive:'资料待补', not_due:'未到窗口', window_open:'黄金窗口', drought_hold:'干旱禁控', rain_wait:'雨后复核控旺', passed:'窗口已过' }
const harvestLabels = { early:'持续生长', approaching:'临近成熟', optimal:'起收晴窗', urgent_before_rain:'雨前抢收', harvested:'已收获', unknown:'日期待补' }
const cards = computed(() => {
  if (!report.value) return []
  const { aflatoxin, growthControl, harvestWindow } = report.value
  return [
    { key:'aflatoxin', title:'黄曲霉风险', label:fungusLabels[aflatoxin.level], tone:{ medium:'warn', high:'high', low:'ok' }[aflatoxin.level], item:aflatoxin },
    { key:'growthControl', title:'控旺窗口', label:growthLabels[growthControl.status],
      tone:{ window_open:'ok', drought_hold:'warn', rain_wait:'warn' }[growthControl.status], item:growthControl },
    { key:'harvestWindow', title:'最佳收获', label:harvestLabels[harvestWindow.status],
      tone:{ urgent_before_rain:'high', optimal:'ok', approaching:'warn' }[harvestWindow.status], item:harvestWindow },
  ]
})
const detail = computed(() => cards.value.find(card => card.key === current.value))
watch([() => props.fieldId, () => store.revision], async ([id], previous, cleanup) => {
  if (previous?.[0] !== id) { current.value = ''; report.value = null }
  failed.value = false
  if (!id) return
  const controller = new AbortController()
  cleanup(() => controller.abort())
  try { const result = await getAgronomyRadar(id, controller.signal); if (!controller.signal.aborted) report.value = result }
  catch { if (!controller.signal.aborted) { report.value = null; failed.value = true } }
}, { immediate: true })
</script>

<template>
  <section class="ag-radar" aria-label="花生农艺雷达">
    <header><h3>花生农艺雷达</h3><small v-if="report?.scenario.active" class="ag-scene">演练情景</small></header>
    <template v-if="report">
      <div class="ag-priority" :data-tone="report.priorityAction.level">
        <div><small>7 天首要建议</small><strong>{{ report.priorityAction.title }}</strong></div>
        <a v-if="report.priorityAction.ctaRoute" :href="report.priorityAction.ctaRoute">{{ report.priorityAction.ctaLabel }} <ArrowRight aria-hidden="true" /></a>
        <p>{{ report.priorityAction.summary }}</p>
      </div>
      <div class="ag-radar-grid">
        <button v-for="card in cards" :key="card.key" type="button" :data-tone="card.tone"
          :aria-expanded="card.key === current" aria-controls="ag-radar-factors"
          @click="current = current === card.key ? '' : card.key">
          <span>{{ card.title }}</span><strong>{{ card.label }}</strong>
          <small v-if="card.key === 'harvestWindow' && card.item.progressPct > 0">成熟进度 {{ card.item.progressPct }}%</small>
          <ArrowDown aria-hidden="true" />
        </button>
      </div>
      <Transition name="ag-reveal" mode="out-in">
        <section v-if="detail" :key="detail.key" id="ag-radar-factors">
          <strong>{{ detail.item.headline }}</strong>
          <dl v-if="detail.item.factors.length">
            <div v-for="factor in detail.item.factors" :key="factor.label">
              <dt>{{ factor.label }}</dt><dd :data-tone="factor.level">{{ factor.value }}</dd>
            </div>
          </dl>
          <dl v-if="detail.item.estimatedStartDate">
            <div><dt>窗口开始</dt><dd>{{ detail.item.estimatedStartDate }}</dd></div>
            <div><dt>窗口结束</dt><dd>{{ detail.item.estimatedEndDate }}</dd></div>
          </dl>
          <p>{{ detail.item.advice }}</p>
          <p v-if="detail.item.recommendedAgents?.length">参考药剂：{{ detail.item.recommendedAgents.join('、') }}</p>
        </section>
      </Transition>
    </template>
    <p v-else class="ag-muted" role="status">{{ failed ? '暂未取得农艺雷达数据' : '正在汇总农艺条件' }}</p>
  </section>
</template>

<style scoped>
.ag-radar { display:grid; gap:8px; margin:0 0 12px; color:#1e3e31; font-variant-numeric:tabular-nums; }
.ag-radar header { display:flex; gap:8px; align-items:center; }
.ag-radar h3 { font-size:.9rem; margin:0; }
.ag-scene { background:#f9f2df; border:1px solid #e5daba; color:#685628; border-radius:999px; padding:2px 7px; }
.ag-priority { display:grid; grid-template-columns:minmax(0,1fr) auto; align-items:center; gap:4px 8px; padding:8px; border-radius:10px; background:#eff5ef; border:1px solid #deebe1; }
.ag-priority div { display:grid; gap:1px; }
.ag-priority div > small { color:#4d6557; }
.ag-priority strong { font-size:.82rem; }
.ag-priority a { display:inline-flex; align-items:center; gap:2px; min-height:28px; font-size:.72rem; color:#1b6446; font-weight:650; }
.ag-priority svg,.ag-radar-grid svg { width:12px; height:12px; flex:none; }
.ag-priority p { grid-column:1/-1; }
.ag-radar p { margin:0; color:#4d6256; font-size:.75rem; line-height:1.45; }
.ag-radar-grid { display:grid; grid-template-columns:repeat(3,minmax(0,1fr)); gap:5px; }
.ag-radar-grid button { display:grid; justify-items:start; align-content:start; gap:4px; min-height:63px; padding:6px; font:inherit; text-align:left; cursor:pointer; color:inherit; border:1px solid #dce8e0; border-radius:9px; background:#f7faf7; }
.ag-radar-grid button > span,.ag-radar-grid button > small { font-size:.67rem; color:#4d6558; }
.ag-radar-grid button > strong { font-size:.73rem; }
.ag-radar-grid button:hover,.ag-radar-grid button[aria-expanded=true] { border-color:#90b7a3; }
.ag-radar-grid button[data-tone=high],.ag-priority[data-tone=high] { background:#fdf0ed; border-color:#ead1c9; }
.ag-radar-grid button[data-tone=high] strong,.ag-priority[data-tone=high] strong,dd[data-tone=high] { color:#9a4338; }
.ag-radar-grid button[data-tone=warn],.ag-priority[data-tone=warn] { background:#faf5e7; border-color:#eddfb6; }
.ag-radar-grid button[data-tone=warn] strong,dd[data-tone=warn] { color:#775923; }
.ag-radar-grid button[data-tone=ok] strong { color:#2f7050; }
#ag-radar-factors { display:grid; gap:6px; border:1px solid #dce8e0; border-radius:9px; padding:9px; font-size:.77rem; }
#ag-radar-factors dl { margin:0; }
#ag-radar-factors dl > div { display:flex; justify-content:space-between; align-items:start; gap:8px; padding:3px 0; }
#ag-radar-factors dd { margin:0; text-align:right; }
.command-map.is-dark .ag-radar { color:#e7f7ec; }
.command-map.is-dark .ag-radar :is(p,.ag-priority small,.ag-radar-grid button > span,.ag-radar-grid button > small,#ag-radar-factors dt) {
  color:#a8ccb6;
}
.command-map.is-dark .ag-priority,
.command-map.is-dark .ag-radar-grid button,
.command-map.is-dark #ag-radar-factors {
  background:#163327; border-color:#426652;
}
.command-map.is-dark .ag-priority a { color:#a9edbf; }
.command-map.is-dark .ag-radar-grid button:is(:hover,[aria-expanded=true]) { border-color:#a8ccb6; }
.command-map.is-dark :is(.ag-priority,.ag-radar-grid button)[data-tone=high] { background:#462b28; border-color:#a96860; }
.command-map.is-dark :is(.ag-priority,.ag-radar-grid button)[data-tone=warn] { background:#403219; border-color:#9c8350; }
.command-map.is-dark :is(.ag-priority,.ag-radar-grid button)[data-tone=ok] { background:#1d4733; border-color:#528b6d; }
.command-map.is-dark .ag-radar :is([data-tone=high] strong,dd[data-tone=high]) { color:#ffd1c8; }
.command-map.is-dark .ag-radar :is([data-tone=warn] strong,dd[data-tone=warn]) { color:#ffe3a6; }
.command-map.is-dark .ag-radar :is([data-tone=ok] strong,dd[data-tone=ok]) { color:#b8edc9; }
@media(pointer:coarse) { .ag-priority a { min-height:44px; } }
@media(prefers-reduced-motion:no-preference) {
  .ag-reveal-enter-active,.ag-reveal-leave-active { transition:opacity 140ms ease; }
  .ag-reveal-enter-from,.ag-reveal-leave-to { opacity:0; }
  .ag-radar-grid button { transition:border-color 140ms ease, background-color 140ms ease; }
}
</style>
