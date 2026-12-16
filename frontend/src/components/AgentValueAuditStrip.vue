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
const currency = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY', maximumFractionDigits: 2 })
const summary = computed(() => {
  const { counts, impact } = audit.value
  const parts = []
  if (counts.executedCount > 0) parts.push(`采纳执行 ${counts.executedCount} 次`)
  if (counts.vetoBlockedCount > 0) parts.push(`拦截高危 ${counts.vetoBlockedCount} 次`)
  if (impact.cumulativeEstimatedSavedYuanPerMu > 0) parts.push(`预估挽回 ${currency.format(impact.cumulativeEstimatedSavedYuanPerMu)}/亩`)
  if (!parts.length && counts.watchdogTriggeredCount > 0) parts.push(`主动哨兵 ${counts.watchdogTriggeredCount} 次`)
  return parts.length ? parts.join(' · ') : counts.totalProposals > 0 ? '暂无已执行或拦截记录' : '暂无介入记录'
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
  <div class="ledger-audit-line" aria-label="Agri-Agent 审计摘要">
    <small v-if="error" class="ps-error" role="alert">{{ error }}</small>
    <template v-else-if="audit">
      <small><strong>Agri-Agent 辅助</strong> · {{ summary }}</small>
      <button type="button" class="ledger-link" aria-haspopup="dialog" @click="dialog?.show()">查看介入明细</button>
    </template>
    <small v-else role="status">正在汇总 Agri-Agent 介入记录…</small>
  </div>
  <AgentRecordDialog ref="dialog" title="季末介入明细">
    <template v-if="audit">
      <div class="ledger-audit-body">
        <dl class="ledger-audit-metrics">
          <div v-for="[label,value,unit] in metrics" :key="label">
            <dt>{{ label }}</dt>
            <dd v-if="value">{{ value.toLocaleString('zh-CN', { maximumFractionDigits: unit === '%' ? 1 : 2 }) }} <small>{{ unit }}</small></dd>
            <dd v-else class="quiet">—</dd>
          </div>
        </dl>
        <h4>最近介入</h4>
        <small>{{ audit.scope }} · 最近 15 条。挽回产值为模型预估，未计作实收。{{ audit.impact.waterBasis }}。</small>
        <p v-if="!audit.timeline.length">暂无介入记录。</p>
        <article v-for="entry in audit.timeline.slice(0, 15)" :key="entry.id" class="ledger-intervention">
          <div class="record-line">
            <span class="tag" :class="{danger:entry.status==='VETOED_BLOCKED'}">{{ entry.status==='EXECUTED'?status[entry.decision] ?? status.EXECUTED:status[entry.status] }}</span>
            <strong>{{ entry.title }}</strong>
            <small>{{ entry.fieldName }} · {{ entry.scenarioKey==='live'?'实况':'演练' }}</small>
            <small>{{ new Date(entry.executedAt ?? entry.createdAt).toLocaleString('zh-CN') }}</small>
          </div>
          <p v-if="entry.vetoReason">{{ entry.vetoReason }}</p>
          <p v-if="entry.reflectionSummary">{{ entry.reflectionSummary }}</p>
          <p v-else-if="entry.expectedGainYuanPerMu">方案预估挽回 {{ entry.expectedGainYuanPerMu.toFixed(2) }} 元/亩</p>
          <a v-if="entry.deepLink" :href="entry.deepLink" @click="dialog.close()">查看关联记录 →</a>
        </article>
      </div>
    </template>
  </AgentRecordDialog>
</template>
