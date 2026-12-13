<script setup>
import { computed } from 'vue'
const props = defineProps({ plan: { type:Object, required:true } })
defineEmits(['focus'])
const states = { SCHEDULED:'优先执行', PARTIAL:'半田降级', DEFERRED:'暂缓观察' }
const number = value => value.toLocaleString('zh-CN',{ maximumFractionDigits:2 })
const resources = computed(() => [
  { label:'预算', used:props.plan.usedBudgetYuan, limit:props.plan.totalBudgetYuan, unit:'元' },
  { label:'水泵', used:props.plan.usedPumpHours, limit:props.plan.maxPumpHours, unit:'h' },
].filter(row => row.limit != null || row.used > 0))
</script>

<template>
  <section class="fleet">
    <header><strong>全基地优先作业排程</strong><b>总挽回 ¥{{ number(plan.totalRescuedYuan) }}</b></header>
    <div class="resources">
      <div v-for="row in resources" :key="row.label">
        <small>{{ row.label }}{{ row.limit == null ? '用量' : '上限' }} <b v-if="row.limit != null">{{ number(row.limit) }} {{ row.unit }}</b></small>
        <span>已用 {{ number(row.used) }} {{ row.unit }}</span>
        <progress v-if="row.limit > 0" :aria-label="row.label" :max="row.limit" :value="row.used" />
      </div>
    </div>
    <button v-for="item in plan.items" :key="item.fieldId" :class="item.status" @click="$emit('focus',item)">
      <i>{{ item.status==='DEFERRED' ? '—' : item.priority }}</i>
      <span>
        <strong>{{ item.fieldName }}</strong> <small>{{ item.growthStage }}</small>
        <span v-if="item.actionLabel!==states[item.status]">{{ item.actionLabel }}</span>
        <em>{{ states[item.status] }}</em>
      </span>
      <span v-if="item.status!=='DEFERRED'" class="amounts">
        <span>投入 ¥{{ number(item.allocatedBudgetYuan) }}</span>
        <b>挽回 +¥{{ number(item.rescuedYuan) }}</b>
        <small v-if="item.roi > 0">ROI {{ item.roi.toFixed(1) }}:1</small>
      </span>
      <small v-if="item.status!=='SCHEDULED'">{{ item.reason }}</small>
    </button>
    <small v-if="plan.scopeFieldCount===1">当前登记 1 块田，新增更多地块后自动启用跨田运筹排序</small>
  </section>
</template>

<style scoped>
.fleet { border:1px solid #dce8e0; background:#fff; padding:15px; border-radius:16px; font-size:13px; line-height:1.65; font-variant-numeric:tabular-nums; color:#254b39 }
header,.resources { display:flex; flex-wrap:wrap; align-items:center; justify-content:space-between; gap:8px }
header strong { font-size:15px }
header b,em { background:#eaf5ee; color:#155e42; border-radius:16px; font:inherit; padding:3px 9px }
.resources>div { flex:1; min-width:115px; display:grid; gap:4px; padding:10px; border-radius:12px; margin-top:10px; background:#f6f9f6 }
progress { width:100%; height:4px; border:0; accent-color:#155e42; border-radius:4px; overflow:hidden }
progress::-webkit-progress-bar { background:#dce8e0 }
progress::-webkit-progress-value { background:#155e42 }
button { width:100%; text-align:left; cursor:pointer; display:grid; grid-template-columns:auto minmax(0,1fr) auto; gap:6px 9px; align-items:start; background:white; border:0; border-bottom:1px solid #dce8e0; font:inherit; color:inherit; padding:13px 0; overflow-wrap:anywhere }
button:hover { background:#f6f9f6 }
button>small { grid-column:2/-1 }
span span,.fleet>small { display:block; margin-block:4px }
i { display:grid; place-items:center; font-style:normal; border-radius:50%; width:25px; height:25px; background:#eaf5ee; color:#155e42 }
button:first-of-type:not(.DEFERRED) i { color:white; background:#155e42 }
.amounts { display:grid; text-align:right; color:#155e42 }
.amounts span { margin:0 }
small,em { font-size:12px }
small { color:#65786e }
.PARTIAL em { color:#b86b11; background:#fff6e8 }
.DEFERRED i,.DEFERRED em { color:#7a8982; background:#f1f4f2 }
</style>
