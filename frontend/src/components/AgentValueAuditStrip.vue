<script setup>
import { computed, ref, watch } from 'vue'
import { getAgentValueAudit } from '../api/agent'
import { useAgentSpatial } from '../stores/agentSpatial'
import AgentRecordDialog from './AgentRecordDialog.vue'

const props = defineProps({ fieldId:Number, revision:Number })
const spatial = useAgentSpatial()
const dialog = ref(), audit = ref(), error = ref('')
const status = { PENDING:'待确认', EXECUTED:'已执行', REJECTED:'已驳回', VETOED_BLOCKED:'红线拦截', FAILED:'执行失败', APPROVED:'已采纳', MODIFIED_APPROVED:'微调采纳' }
const metrics = computed(() => {
  const { counts, impact } = audit.value
  return [
    ['采纳执行',counts.executedCount,'次'], ['高危拦截',counts.vetoBlockedCount,'次'],
    ['主动哨兵',counts.watchdogTriggeredCount,'次'], ['累计预估挽回',impact.cumulativeEstimatedSavedYuanPerMu,'元/亩'],
    ['节水估算',impact.estimatedWaterSavedPct,'%'],
  ]
})
watch([()=>props.fieldId,()=>props.revision,()=>spatial.contextRevision],async ([id],prev,cleanup) => {
  if (id!==prev?.[0]) {
    audit.value = undefined
    dialog.value?.close()
  }
  let current = true
  cleanup(() => { current=false })
  error.value = ''
  try {
    const data = await getAgentValueAudit(id)
    if (current) audit.value = data
  } catch (e) { if (current) error.value = e.response?.data?.msg ?? e.message }
},{immediate:true})
</script>

<template>
  <section class="value-strip" aria-label="季末价值审计">
    <div class="audit-label"><strong>Agent 价值审计</strong><small v-if="audit">{{ audit.scope }}</small></div>
    <small v-if="error" role="alert">{{ error }}</small>
    <template v-else-if="audit">
      <template v-if="audit.counts.totalProposals || audit.counts.watchdogTriggeredCount">
        <div v-for="[label,value,unit] in metrics" :key="label">
          <small>{{ label }}</small>
          <b v-if="value">{{ unit==='%'?value.toFixed(1):value.toLocaleString('zh-CN',{maximumFractionDigits:2}) }} {{ unit }}</b>
          <span v-else class="muted">—</span>
        </div>
        <button @click="dialog.show()">查看介入明细</button>
      </template>
      <small v-else class="guide">在 Agri-Agent 审批执行或触发红线拦截后，此处将自动生成季末价值审计</small>
    </template>
  </section>
  <AgentRecordDialog ref="dialog" title="季末介入明细" style="width:min(640px,94vw)">
    <template v-if="audit">
      <small>{{ audit.scope }} · 最近 15 条。挽回产值为模型预估，未计作实收。{{ audit.impact.waterBasis }}。</small>
      <article v-for="entry in audit.timeline" :key="entry.id" class="intervention">
        <div class="record-line">
          <span class="tag" :class="{blocked:entry.status==='VETOED_BLOCKED'}">{{ entry.status==='EXECUTED'?status[entry.decision] ?? status.EXECUTED:status[entry.status] }}</span>
          <strong>{{ entry.title }}</strong>
          <small>{{ entry.fieldName }} · {{ entry.scenarioKey==='live'?'实况':'演练' }}</small>
          <small>{{ new Date(entry.executedAt ?? entry.createdAt).toLocaleString('zh-CN') }}</small>
        </div>
        <p v-if="entry.vetoReason">{{ entry.vetoReason }}</p>
        <p v-if="entry.reflectionSummary">{{ entry.reflectionSummary }}</p>
        <p v-else-if="entry.expectedGainYuanPerMu">方案预估挽回 {{ entry.expectedGainYuanPerMu.toFixed(2) }} 元/亩</p>
        <a v-if="entry.deepLink" :href="entry.deepLink" @click="dialog.close()">查看关联记录 →</a>
      </article>
    </template>
  </AgentRecordDialog>
</template>

<style scoped>
.value-strip { display:flex; gap:12px; align-items:center; flex-wrap:wrap; margin-block:14px; background:#f6f9f6; padding:16px; border-radius:14px; border:1px solid #dce8e0; color:#155e42; font-size:14px; font-variant-numeric:tabular-nums }
.value-strip>div { display:grid; gap:5px; flex:1 0 auto }
.value-strip b { font-size:16px }
.value-strip small { color:#62796d; font-size:12px }
.muted { color:#7a8982 }
.value-strip button { border:1px solid #dce8e0; background:#fff; padding:8px 12px; color:#155e42; cursor:pointer; border-radius:18px }
.intervention { position:relative; margin-left:6px; padding:12px 0 12px 17px; border-left:1px solid #dce8e0; border-top:none; margin-top:0 }
.intervention::before { content:''; position:absolute; top:23px; left:-4px; background:#155e42; width:7px; height:7px; border-radius:50% }
.intervention .blocked { background:#fdf3f2; color:#b43a35 }
.intervention a { display:inline-flex; align-items:center; min-height:26px; color:#155e42 }
@media(max-width:760px),(pointer:coarse){.value-strip button,.intervention a { min-height:44px }.value-strip>div { flex-basis:42% }.value-strip .audit-label { flex-basis:100% }}
@media(prefers-reduced-motion:no-preference){.value-strip { animation:agent-in 180ms ease }.value-strip button { transition:transform 150ms }.value-strip button:active { transform:scale(.97) }}
</style>
