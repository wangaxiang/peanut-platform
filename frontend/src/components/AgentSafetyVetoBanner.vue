<script setup>
import { WarningFilled } from '@element-plus/icons-vue'
defineProps({ safety: { type: Object, required: true } })
</script>

<template>
  <aside class="agent-veto" role="alert">
    <strong><WarningFilled />农艺安全红线已拦截</strong>
    <p>{{ safety.reasons.join('；') }}</p>
    <p v-if="safety.sevenDayAvoidableLossYuanPerMu > 0" :title="safety.lossBasis">若继续观望或盲目灌溉，按观望情形估算，7 日内预计风险损失约
      <b>{{ safety.sevenDayAvoidableLossYuanPerMu.toFixed(2) }} 元/亩</b>。改采下方替代方案有望挽回损失。
    </p>
    <p>替代方案 · {{ safety.alternative }}</p>
  </aside>
</template>
<style scoped>
.agent-veto { background:#fdf3f2; border:1px solid #efd0cd; border-left:3.5px solid #b43a35; border-radius:14px; padding:16px; color:#86332f; font-size:13px; line-height:1.75 }
b { color:#b43a35; font-size:15px; white-space:nowrap }
p:last-child { border-top:1px solid #efd0cd; padding-top:9px; font-weight:600 }
strong { display:flex; gap:7px; align-items:center; color:#b43a35; font-size:15px }
svg { width:18px }
p { margin:9px 0 0 }
</style>
