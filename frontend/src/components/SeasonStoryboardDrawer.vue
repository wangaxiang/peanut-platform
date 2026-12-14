<script setup>
import { computed, ref, watch } from 'vue'
import { ArrowRight, Check, Clock } from '@element-plus/icons-vue'
import { ElDrawer } from 'element-plus'
import { getFieldStoryboard } from '../api/fields'
import { estimateSolubleFertilizers, formatFertilizerChips, formatWaterFeel } from '../api/irrigation'
import { useScenarioStore } from '../stores/scenario'

const open = defineModel({ type:Boolean })
const props = defineProps({ fieldId:Number })
const scenarios = useScenarioStore()
const story = ref(null), failed = ref(false)
const expanded = ref({})
const previewCount = 3
const summary = computed(() => story.value?.summary)
const waterFeel = computed(() => formatWaterFeel(summary.value?.totalWaterM3, summary.value?.areaMu))
const totalPestCount = computed(() => story.value?.stages?.reduce((sum, stage) => sum + (stage.counts?.pestCount || 0), 0) ?? 0)
const pendingPestCount = computed(() => Math.max(0, totalPestCount.value - (summary.value?.totalPestHandled || 0)))
const decimal = new Intl.NumberFormat('zh-CN', { minimumFractionDigits:2, maximumFractionDigits:2 })
const categories = { irrigation:'水肥', prescription:'处方', pest:'植保', farm:'农事', flight:'巡田', agent_veto:'安全' }
const phases = { completed:'已完成', current:'进行中', upcoming:'未到阶段' }
const units = event => formatWaterFeel(event.waterM3, summary.value.areaMu)
const nutrients = event => formatFertilizerChips(event.actualNutrients).filter(row => !row.muted)
const mix = event => estimateSolubleFertilizers(event.actualNutrients, event.waterM3)

watch([open, () => props.fieldId, () => scenarios.revision], async ([visible, id], previous, cleanup) => {
  if (!visible || !id) return
  if (!previous?.[0] || previous[1] !== id) { story.value = null; expanded.value = {} }
  const pending = new AbortController()
  cleanup(() => pending.abort())
  failed.value = false
  try {
    const result = await getFieldStoryboard(id, pending.signal)
    if (!pending.signal.aborted) story.value = result
  } catch {
    if (!pending.signal.aborted) { story.value = null; failed.value = true }
  }
}, { immediate:true })
</script>

<template>
  <el-drawer v-model="open" title="一季故事线" size="min(100vw, 680px)" append-to=".bp-content"
    :modal="false" modal-penetrable :close-on-click-modal="false" :lock-scroll="false" destroy-on-close class="season-drawer">
    <div class="season-body">
      <p v-if="!story" role="status">{{ failed ? '暂时无法读取种植履历，请重新打开。' : '正在汇总季内记录…' }}</p>
      <template v-else>
        <div class="season-heading">
          <strong>{{ summary.fieldName }}</strong>
          <span><template v-if="summary.variety">{{ summary.variety }} · </template>{{ summary.varietyCycleDays }} 天参考周期</span>
          <small v-if="summary.scenario.active" class="season-demo">演练情景</small>
          <small v-if="summary.sowDate">{{ summary.scenario.active ? '档案播期' : '播种日期' }} {{ summary.sowDate }}</small>
        </div>
        <p v-if="summary.scenario.active" class="season-muted">阶段进度随演练切换，里程碑来自地块档案。</p>
        <p v-else-if="!summary.sowDate" class="season-muted">填写播种日期后可按季归档作业。</p>
        <div class="season-metrics">
          <div><small>当前生育期</small><strong>{{ summary.currentStage }}</strong>
            <small v-if="summary.progressPct != null">成熟进度 {{ summary.progressPct }}%</small></div>
          <div><small>本季累计用水</small><strong :class="{quiet:!summary.totalWaterM3}">{{ summary.totalWaterM3 ? decimal.format(summary.totalWaterM3)+' m³' : '暂无实绩' }}</strong>
            <small v-if="waterFeel" :title="waterFeel.fullText">{{ waterFeel.shortText }}</small></div>
          <div><small>精准处方</small><strong :class="{quiet:!summary.totalPrescriptions}">{{ summary.totalPrescriptions ? summary.totalPrescriptions+' 次' : '暂无记录' }}</strong>
            <small v-if="summary.totalFarmEvents">独立农事 {{ summary.totalFarmEvents }} 次</small></div>
          <div><small>病虫害处置</small>
            <strong :class="{quiet:!totalPestCount}">{{ totalPestCount ? summary.totalPestHandled+' / '+totalPestCount+' 条' : '暂无记录' }}</strong>
            <small v-if="pendingPestCount">{{ pendingPestCount }} 条待处置<template v-if="summary.totalFlights"> · 巡田 {{ summary.totalFlights }} 次</template></small>
            <small v-else-if="totalPestCount">已全部闭环<template v-if="summary.totalFlights"> · 巡田 {{ summary.totalFlights }} 次</template></small>
            <small v-else-if="summary.totalFlights">巡田航次 {{ summary.totalFlights }} 次</small>
          </div>
        </div>
        <ol class="season-stages">
          <li v-for="stage in story.stages" :key="stage.code" :data-stage="stage.status"
              :aria-current="stage.status==='current'?'step':undefined">
            <span class="season-dot"><Check v-if="stage.status==='completed'" aria-hidden="true" />
              <Clock v-else-if="stage.status==='current'" aria-hidden="true" /></span>
            <div class="season-stage">
              <div class="season-stage-heading">
                <h3>{{ stage.name }}</h3>
                <small>{{ stage.dayRange }}</small>
                <small v-if="stage.events.length" class="season-count">{{ stage.events.length }} 条记录</small>
                <span>{{ phases[stage.status] }}</span>
              </div>
              <p>{{ stage.agronomyFocus }}</p>
              <p v-if="!stage.events.length" class="season-muted">本阶段暂无记录</p>
              <article v-for="(event, index) in stage.events.slice(0, expanded[stage.code] ? stage.events.length : previewCount)" :key="index" class="season-event">
                <div class="season-stage-heading"><time :datetime="event.date">{{ event.date }}</time>
                  <small class="season-cat">{{ categories[event.category] }}</small><strong>{{ event.title }}</strong>
                  <small v-if="event.agentBadge" class="agent-badge" :class="{veto:event.category==='agent_veto'}">{{ event.agentBadge }}</small>
                  <small v-if="event.simulated" class="season-demo">模拟实绩</small>
                  <a :href="event.route" @click="open=false">查看 <ArrowRight aria-hidden="true" /></a></div>
                <p>{{ event.detail }}</p>
                <p v-if="units(event)">{{ units(event).fullText }}</p>
                <template v-if="nutrients(event).length">
                  <div class="season-chip-row">
                    <small class="season-chip-label">纯养分</small>
                    <div class="season-chips"><span v-for="item in nutrients(event)" :key="item.key">{{ item.label }} <strong>{{ item.text }}</strong></span></div>
                  </div>
                  <div v-if="mix(event).items.length" class="season-chip-row" aria-label="水溶肥参考称料">
                    <small class="season-chip-label">参考称料</small>
                    <div class="season-chips is-mix"><span v-for="item in mix(event).items" :key="item.key">{{ item.name }} <strong>{{ item.text }}</strong></span></div>
                  </div>
                  <small class="season-footnote">称料为折算参考<template v-if="mix(event).commercialConcPct != null">，折算盐浓度约 {{ mix(event).commercialConcPct }}%</template>，以产品标签和实际配液测值为准。</small>
                </template>
              </article>
              <button v-if="stage.events.length > previewCount" type="button" class="season-more"
                :aria-expanded="!!expanded[stage.code]" @click="expanded[stage.code]=!expanded[stage.code]">
                {{ expanded[stage.code] ? '收起记录' : '查看全部 '+stage.events.length+' 条记录' }}
              </button>
            </div>
          </li>
        </ol>
      </template>
    </div>
  </el-drawer>
</template>

<style scoped>
.agent-badge { padding:3px 8px; border-radius:14px; font-size:12px; color:#155e42; background:#edf6ef }
.agent-badge.veto { color:#b43a35; background:#fdf3f2 }
.season-body { color:#223e32; font-variant-numeric:tabular-nums; }
.season-heading,.season-stage-heading,.season-chips { display:flex; align-items:center; gap:8px; flex-wrap:wrap; }
.season-heading { margin-bottom:12px; }
.season-heading > strong { font-size:1.12rem; }
.season-heading small,.season-heading span,.season-body small,.season-muted { color:#607569; }
.season-demo { border:1px solid #e8dfc1; background:#faf7eb; border-radius:999px; padding:2px 7px; }
.season-metrics { display:grid; grid-template-columns:repeat(4,minmax(0,1fr)); gap:7px; }
.season-metrics > div { display:flex; flex-direction:column; gap:4px; padding:9px 10px; border-radius:10px; background:#f4f8f4; }
.season-metrics small { font-size:.73rem; line-height:1.35; }
.season-metrics strong { font-size:1rem; }
.season-metrics .quiet { color:#647970; font-size:.85rem; }
.season-stages { list-style:none; padding:0; margin:17px 0 0; }
.season-stages > li { display:grid; grid-template-columns:22px minmax(0,1fr); align-items:start; gap:9px; position:relative; padding-bottom:8px; }
.season-stages > li:not(:last-child)::before { content:''; position:absolute; left:10px; top:9px; height:100%; border-left:1px solid #dae6dc; }
.season-dot { z-index:1; margin-top:10px; color:#628073; background:#eef3ef; border:1px solid #dce7de; border-radius:50%; height:21px; width:21px; display:grid; place-items:center; }
.season-dot svg,.season-stage a svg { width:13px; height:13px; }
[data-stage=completed] .season-dot,[data-stage=current] .season-dot { color:#176045; background:#e3f0e8; }
.season-stage { border:1px solid #e5ebe6; border-radius:10px; padding:8px 10px; }
[data-stage=current] .season-stage { border-color:#75a98b; background:#f4faf5; }
[data-stage=upcoming] .season-stage { color:#557063; }
.season-stage h3,.season-stage p { margin:0; }
.season-stage h3 { font-size:.98rem; }
.season-stage p,.season-stage-heading span { font-size:.8rem; }
.season-stage-heading span,.season-stage a { margin-inline-start:auto; }
.season-stage a { min-height:26px; display:inline-flex; align-items:center; color:#1a6346; font-size:.8rem; }
.season-more { min-height:26px; padding:2px 0; background:transparent; border:0; color:#1a6346; font:inherit; font-size:.8rem; cursor:pointer; }
.season-more:hover { text-decoration:underline; }
@media (prefers-reduced-motion:no-preference) { .season-more { transition:transform 120ms ease; } .season-more:active { transform:scale(.98); } }
@media (pointer:coarse) { .season-more { min-height:44px; } }
.season-event { border-top:1px solid #e4ece6; padding-top:7px; margin-top:7px; font-size:.8rem; display:grid; gap:4px; }
.season-event p + p { color:#52675d; }
.season-count { padding:1px 6px; border-radius:999px; background:#eaf2ec; color:#3d6352; font-size:.72rem; }
.season-cat { padding:1px 6px; border-radius:6px; background:#edf4ee; color:#355c4a; font-size:.72rem; font-weight:600; }
.season-chip-row { display:flex; align-items:flex-start; gap:6px; margin-top:2px; }
.season-chip-label { flex:none; min-width:48px; padding-top:3px; font-size:.73rem; color:#5a7166; }
.season-chips { gap:5px; }
.season-chips span { display:inline-flex; align-items:center; gap:4px; background:#eef5ef; border:1px solid #dceae0; border-radius:6px; padding:2px 7px; color:#2b4f3f; font-size:.76rem; }
.season-chips span strong { color:#14583c; font-weight:700; }
.season-chips.is-mix span { background:#fff; border-color:#d8e6dc; }
.season-footnote { display:block; font-size:.73rem; line-height:1.45; }
:global(.el-drawer.season-drawer) {
  --season-top:calc(var(--command-top-height,65px) + var(--mobile-nav-height,0px));
  top:var(--season-top);
  height:calc(100% - var(--season-top));
  border-radius:14px 0 0 0;
}
:global(.season-drawer .el-drawer__header) { border-bottom:1px solid #dbe7df; margin-bottom:0; padding-bottom:16px; }
:global(.season-drawer .el-drawer__body) { padding:18px 24px; }
@media(max-width:590px) { .season-metrics { grid-template-columns:repeat(2,minmax(0,1fr)); } .season-stage a { min-height:44px; } }
@media (prefers-reduced-motion:reduce) {
  :global(.el-drawer-fade-enter-active:has(.season-drawer)), :global(.el-drawer-fade-leave-active:has(.season-drawer)),
  :global(.el-drawer-fade-enter-active .season-drawer), :global(.el-drawer-fade-leave-active .season-drawer) { transition:none!important; animation:none!important; }
}
</style>
