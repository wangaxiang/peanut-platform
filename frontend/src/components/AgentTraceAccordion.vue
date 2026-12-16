<script setup>
import { computed, ref } from 'vue'
import { ArrowDown, Connection } from '@element-plus/icons-vue'
const props = defineProps({ trace: { type:Object, required:true } })
const open = ref(false)
const elapsed = computed(() => props.trace.expertSteps.reduce((sum,s) => sum + s.durationMs, 0))
function chips(step) {
  const m = step.metrics
  switch (step.agentKey) {
    case 'scout': return [
      m.soil.relativeFcPct != null && m.moistureLabel + '墒情 ' + m.soil.relativeFcPct.toFixed(1) + '% FC',
      m.soil.soilTempC != null && '地温 ' + m.soil.soilTempC.toFixed(1) + ' °C',
      m.air && '气温 ' + m.air.value.toFixed(1) + ' °C',
      m.rainProbability48hPct != null && '48h 降雨概率 ' + m.rainProbability48hPct.toFixed(0) + '%',
      m.rain48hMm > 0 && '降水 ' + m.rain48hMm.toFixed(1) + ' mm',
      m.untreatedPests > 0 && '待处理病虫害 ' + m.untreatedPests + ' 条',
      m.ndvi.hiddenStressDetected && '发现隐性胁迫', m.soil.moistureStale && '墒情已过期',
    ]
    case 'agronomist': {
      const hits = m.ragHitCount || props.trace.ragPassages?.length
      return [hits > 0 && '命中 ' + hits + ' 篇农技文献',
      m.radar.aflatoxin.score > 0 && '黄曲霉风险 ' + m.radar.aflatoxin.score + ' 分',
      m.radar.growthControl.headline, m.radar.harvestWindow.headline, ...step.flags.filter(f => f.includes('检索'))]
    }
    case 'operations': {
      const p = m.proposedActionPreview
      if (p.action === 'TIMELY_HARVEST') return ['择晴起收窗口']
      if (p.action === 'IRRIGATION_AND_CALCIUM') return [
        p.controllers.total > 0 && '控制器 ' + p.controllers.total + ' 台',
        p.controllers.online > 0 ? '在线 ' + p.controllers.online + ' 台' : '无在线控制器',
        p.waterM3PerTreatedMu > 0 && '灌水定额 ' + p.waterM3PerTreatedMu + ' m³/亩']
      if (p.action !== 'SPRAY_AND_GROWTH_CONTROL') return []
      return [
        p.sprayWindow.windKmh != null && '风速 ' + p.sprayWindow.windKmh.toFixed(1) + ' km/h',
        ...p.sprayWindow.reasons]
    }
    case 'economist': return [m.atRiskYuanPerMu > 0 && '7 日风险 ' + m.atRiskYuanPerMu.toFixed(2) + ' 元/亩']
    default: return []
  }
}
</script>
<template>
  <section class="trace">
    <button type="button" :aria-expanded="open" @click="open = !open">
      <Connection />{{ trace.expertSteps.length === 1 ? trace.expertSteps[0].agentName : trace.expertSteps.length + ' 位专家协同' }}
      <span v-if="trace.safetyVeto" class="blocked">已拦截高危指令</span>
      <span v-else-if="trace.conflicts?.length">仲裁 {{ trace.conflicts.length }} 项冲突</span>
      <small>{{ elapsed }} ms</small><ArrowDown class="arrow" />
    </button>
    <Transition name="agent-fade">
      <div v-if="open" class="detail">
        <section v-for="s in trace.expertSteps" :key="s.agentKey" :class="s.status">
          <strong>{{ s.agentName }}</strong><small>{{ s.role }}</small>
          <p>{{ s.summary }}</p>
          <span v-for="chip in chips(s).filter(Boolean)" :key="chip">{{ chip }}</span>
        </section>
        <aside v-for="c in (trace.conflicts ?? [])" :key="c.topic">
          <strong>{{ c.topic }}</strong><p>{{ c.tension }}</p>仲裁 · {{ c.resolution }}
        </aside>
      </div>
    </Transition>
  </section>
</template>
<style scoped>
.trace { background:white; border:1px solid #dce8e0; border-radius:14px; font-size:13px; color:#274839 }
button { display:flex; align-items:center; gap:8px; width:100%; padding:0 12px; min-height:44px; background:none; border:0; font:inherit; color:#155e42; cursor:pointer }
svg { width:16px; flex:none }
button small { margin-left:auto }
.blocked { background:#fdf3f2; color:#b43a35; padding:3px 7px; font-size:12px; border-radius:8px }
@media(max-width:380px){button { gap:4px; padding-inline:6px } button small { display:none } .arrow { margin-left:auto }}
small { color:#627b6e; margin-left:8px }
[aria-expanded=true] .arrow { transform:rotate(180deg) }
.detail { padding:4px 15px 12px 22px; line-height:1.6 }
.detail section { position:relative; padding:0 0 14px 14px; border-left:1px solid #dce8e0 }
.detail section::before { position:absolute; content:''; left:-4px; top:7px; width:7px; height:7px; border-radius:50%; background:#498464 }
.detail .warn::before { background:#b86b11 }
.detail .veto::before { background:#b43a35 }
p { margin:4px 0 }
.detail span { display:inline-block; padding:2px 7px; background:#f1f6f2; margin:3px 4px 0 0; border-radius:8px; font-size:12px }
aside { border-left:3px solid #b86b11; background:#fff9ee; padding:9px 12px; margin-top:8px; color:#77501e }
@media(prefers-reduced-motion:no-preference){.arrow { transition:transform .18s }}
</style>
