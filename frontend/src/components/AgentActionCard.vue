<script setup>
import { computed, ref, watch } from 'vue'
import { ElSelect, ElOption } from 'element-plus'
import { Delete } from '@element-plus/icons-vue'
import { approveAgentAction, rejectAgentAction } from '../api/agent'
import { useAuthStore } from '../stores/auth'
import { metrics, units, operators } from './watchdogLabels'
import { memoryTypes } from './memoryTypes'

const props = defineProps({ action:{ type:Object, required:true }, saved:Boolean, targetField:String, locked:Boolean })
const emit = defineEmits(['updated'])
const auth = useAuthStore()
const titles = { IRRIGATION_TASK:'水肥任务', PRESCRIPTION_DRAFT:'变量处方草稿', FARM_EVENT_BATCH:'农事入账', VETOED_BLOCKED:'农艺安全红线', WATCHDOG_CREATE:'启用主动哨兵', MEMORY_SAVE:'保存地块记忆' }
const links = { IRRIGATION_TASK:'前往水肥控制', PRESCRIPTION_DRAFT:'前往处方工作室', FARM_EVENT_BATCH:'查看农事档案', WATCHDOG_CREATE:'查看监测地块', MEMORY_SAVE:'查看地块档案' }
const confirmLabels = { MEMORY_SAVE:'确认记住', WATCHDOG_CREATE:'确认启用哨兵', IRRIGATION_TASK:'审批并派发' }
const types = { SOW:'播种', FERTILIZE:'施肥', SPRAY:'施药', HARVEST:'采收', IRRIGATE:'灌溉', INSPECT:'巡田', CLEARING:'清田', DRAIN:'排涝', GROWTH_CONTROL:'控旺', FOLIAR_CALCIUM:'叶面补钙', MULCH_WEED:'覆膜除草', DRYING:'晾晒' }
const writable = computed(() => !auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
const pending = computed(() => props.action.status === 'PENDING')
const busy = ref(false), confirm = ref(false), error = ref('')
const disabled = computed(() => !writable.value || busy.value || !props.saved || props.locked)
const draft = ref()
const quota = ref()
watch(() => props.action, action => {
  draft.value = JSON.parse(JSON.stringify(action.finalPayload ?? action.proposedPayload))
  if (action.actionType==='IRRIGATION_TASK') quota.value = Number.isFinite(draft.value.waterM3PerMu)
    ? draft.value.waterM3PerMu.toFixed(2) : ''
  confirm.value = false
}, { immediate:true })
const status = computed(() => ({
  PENDING:'待确认', REJECTED:'已驳回', VETOED_BLOCKED:'已拦截', FAILED:'执行失败',
  EXECUTED:props.action.receipt?.decision === 'MODIFIED_APPROVED' ? '已修改执行' : '已执行',
})[props.action.status])
const capacity = computed(() => {
  const d = draft.value
  if (d.maxFlowLMin && d.durationMin) return Math.floor(d.maxFlowLMin * d.zoneIds.length * d.durationMin / 10) / 100
})
const depth = computed(() => draft.value.waterM3PerMu * 1.5)
function changeWater(event) {
  const d = draft.value
  quota.value = event.target.value
  const value = event.target.valueAsNumber
  d.waterM3PerMu = Number.isFinite(value) ? value : null
  const total = Math.round((value * d.treatedAreaMu + Number.EPSILON) * 100) / 100
  d.totalWaterM3 = Number.isFinite(total) ? total : null
  if (d.fertilizer && d.totalWaterM3 > 0) d.fertilizer.concentrationPct = Math.ceil(d.fertilizer.calciumNitrateKg * 100000 / d.totalWaterM3) / 1000000
}
const warning = computed(() => {
  if (props.action.actionType !== 'IRRIGATION_TASK') return
  const d = draft.value
  if (!d.deviceId) return '未匹配在线控制器，暂不可派发'
  if (!(d.totalWaterM3>0)) return '请填写有效灌水量'
  if (d.totalWaterM3 > capacity.value) return '超过当前时长的流量上限，请减量或延长时长'
  if (d.fertilizer?.concentrationPct > d.maxConcentrationPct) return '超过安全浓度，请增加水量'
})
async function decide(approve,confirmed=false) {
  if (!pending.value || disabled.value) return
  if (approve && props.action.safetyLevel === 'L3') {
    if (warning.value) return
    if (!confirmed || !confirm.value) { confirm.value = true; return }
  }
  busy.value = true
  error.value = ''
  try {
    const payload = confirm.value ? { ...draft.value, acknowledgeWarnings:true } : draft.value
    const result = approve ? await approveAgentAction(props.action.id,payload)
      : await rejectAgentAction(props.action.id,'用户在会话中驳回')
    emit('updated',result)
  } catch (e) {
    error.value = e.response?.data?.msg ?? e.response?.data?.message ?? e.message
  } finally {
    confirm.value = busy.value = false
  }
}
</script>

<template>
  <form class="action" :class="{ blocked:action.actionType==='VETOED_BLOCKED' }" @submit.prevent="decide(true,$event.submitter?.value==='confirm')">
    <header><strong>{{ titles[action.actionType] }}</strong><span :class="action.safetyLevel">{{ action.safetyLevel }}</span><small>{{ status }}</small></header>
    <b v-if="targetField">{{ targetField }}</b>
    <template v-if="action.actionType==='VETOED_BLOCKED'">
      <b>已触农学安全红线，禁止直接派发</b><div>{{ action.vetoReason }}</div>
    </template>
    <fieldset v-else :disabled="!pending || disabled || confirm">
      <template v-if="action.actionType==='MEMORY_SAVE'">
        <label>标题<input required maxlength="120" v-model.trim="draft.title"></label>
        <label>分类
          <el-select v-model="draft.memoryType" :disabled="!pending || disabled" :teleported="false" class="botanical-select">
            <el-option v-for="(label,type) in memoryTypes" :key="type" :value="type" :label="label" />
          </el-select>
        </label>
        <label>内容<textarea required rows="3" v-model.trim="draft.content" /></label>
      </template>
      <template v-if="action.actionType==='WATCHDOG_CREATE'">
        <label>哨兵名称<input required maxlength="120" v-model.trim="draft.name"></label>
        <label>{{ draft.growthStageFilter ? draft.growthStageFilter+' · ' : '' }}{{ metrics[draft.metric] }}{{ operators[draft.operator] }} ({{ units[draft.metric] }})
          <input type="number" required step="any" v-model.number="draft.threshold"
            :min="draft.metric==='soil_temp_c'?undefined:0" :max="draft.metric==='aflatoxin_score'?100:undefined">
        </label>
        <div v-if="draft.requireDryWeather12h">同时要求未来 12 小时无雨</div>
        <div>触发后起草{{ draft.proposedActionLabel }}待审批单</div>
        <small>同一情景冷却 {{ draft.cooldownHours }} 小时，未经审批不会执行作业。</small>
      </template>
      <template v-if="action.actionType==='IRRIGATION_TASK'">
        <b v-if="draft.deviceId">控制器 #{{ draft.deviceId }} · 阀区 {{ draft.zoneIds.join('、') }}</b>
        <div class="pair">
          <label>灌水定额 (m³/亩)<input type="number" required step="0.01" min="0.01" :value="quota" @input="changeWater"></label>
          <label>作业时长 (min)<input type="number" required min="1" max="240" v-model.number="draft.durationMin"></label>
          <span v-if="draft.totalWaterM3>0">总水量 <b>{{ draft.totalWaterM3.toFixed(2) }} m³</b></span>
          <span v-if="depth>0">等效降雨 <b>{{ depth.toFixed(2) }} mm</b> · {{ depth<3?'轻滴':depth<=12?'常规补墒':'深层透灌' }}</span>
          <span v-if="capacity">本次上限 {{ capacity.toFixed(2) }} m³</span>
          <span v-if="draft.fertilizer">浓度上限 {{ draft.maxConcentrationPct }}%</span>
          <template v-if="draft.fertilizer && draft.totalWaterM3>0">
            <span>{{ draft.fertilizer.name }} {{ draft.fertilizer.calciumNitrateKg }} kg</span>
            <span>当前浓度 {{ draft.fertilizer.concentrationPct.toFixed(2) }}%</span>
          </template>
        </div>
        <small v-if="Number.isFinite(draft.waterM3PerMu) && draft.waterM3PerMu !== Number(draft.waterM3PerMu.toFixed(2))">定额为约数，本次按总水量派发。</small>
        <small>{{ draft.advisory }}</small>
        <aside v-if="pending && warning">{{ warning }}</aside>
      </template>
      <template v-if="action.actionType==='PRESCRIPTION_DRAFT'">
        <label>处方标题<input required maxlength="160" v-model.trim="draft.title"></label>
        <div class="pair">
          <label>作业类型
            <el-select v-model="draft.mapType" :disabled="!pending || disabled" :teleported="false" class="botanical-select">
              <el-option value="fertilize" label="施肥"/><el-option value="spray" label="植保"/>
            </el-select>
          </label>
          <label>目标亩产 (kg/亩)<input type="number" required min="200" max="600" v-model.number="draft.targetYieldKgMu"></label>
        </div>
      </template>
      <section v-for="(event,i) in draft.events" :key="i">
        <header><b>{{ types[event.eventType] }}</b><time>{{ event.eventDate }}</time>
          <button v-if="pending && writable" type="button" aria-label="删除农事" :disabled="draft.events.length===1" @click="draft.events.splice(i,1)"><Delete /></button>
        </header>
        <div v-if="event.productName || event.dosageText">{{ event.productName }} {{ event.dosageText }}</div>
        <div class="pair costs">
          <label>总花费 (元)<input type="number" min="0" step="0.01" placeholder="未填" :value="event.totalCostYuan" @input="event.totalCostYuan=$event.target.value===''?null:$event.target.valueAsNumber"></label>
          <label>备注<input v-model="event.remark" placeholder="未填"></label>
        </div>
        <aside v-if="pending && event.safetyIntervalDays">入账后将自动记录 {{ event.safetyIntervalDays }} 天安全间隔期记忆，实际以产品标签为准</aside>
      </section>
    </fieldset>
    <Transition name="agent-fade" mode="out-in">
      <div v-if="action.status==='EXECUTED'" class="receipt">
        已真实写入系统 <a :href="action.receipt.deepLink">{{ links[action.actionType] }} →</a>
        <div v-if="action.receipt.memoryHint">{{ action.receipt.memoryHint }}</div>
      </div>
      <footer v-else-if="pending && confirm">
        确认向{{ targetField || '地块' }}下发此水肥任务？
        <button type="button" :disabled="busy" @click="confirm=false">取消</button>
        <button class="primary" type="submit" value="confirm" :disabled="disabled">确认派发</button>
      </footer>
      <footer v-else-if="pending">
        <small v-if="!writable">只读账号仅支持查看推演</small>
        <small v-else-if="!saved">会话保存后可审批</small>
        <button type="button" :disabled="disabled" @click="decide(false)">驳回</button>
        <button type="submit" class="primary" :disabled="disabled || !!warning">{{ confirmLabels[action.actionType] ?? '确认写入' }}</button>
      </footer>
    </Transition>
    <div v-if="error || action.receipt?.errorMessage" role="alert">{{ error || action.receipt.errorMessage }}</div>
  </form>
</template>

<style scoped>
.action { margin:14px 0; background:white; border:1px solid #dce8e0; border-radius:16px; padding:14px; color:#385648; font-size:13px; line-height:1.65; font-variant-numeric:tabular-nums; overflow-wrap:anywhere }
header,footer { display:flex; align-items:center; gap:8px }
header { margin-bottom:8px }
strong { font-size:15px; color:#155e42 }
header span,aside,.receipt { border-radius:9px; padding:4px 9px; color:#155e42; background:#edf6ef }
header span { padding:0 7px; font-size:12px }
aside,.L3,footer:has([value=confirm]) { color:#b86b11; background:#fff7e9 }
aside,.receipt,footer { margin-top:10px; padding:9px }
.blocked,.blocked strong,.blocked span,[role=alert] { background:#fdf3f2; color:#b43a35 }
header small,header button,footer button:first-of-type { margin-left:auto }
header small { padding:2px 8px; border-radius:12px; background:#f6f9f6 }
.blocked header small { color:#b43a35; background:white }
small { color:#607568; font-size:12px }
fieldset { padding:0; margin:0; border:0; min-width:0 }
section+section,footer { border-top:1px solid #dce8e0; margin-top:12px; padding:12px 0 0 }
footer { flex-wrap:wrap }
.pair { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:8px; margin:8px 0 }
.costs { grid-template-columns:30% minmax(0,1fr) }
input,textarea { display:block; color:#203d31; font:inherit; font-variant-numeric:tabular-nums; border:1px solid #dce8e0; width:100%; height:34px; background:#f6f9f6; border-radius:9px; padding:5px 8px; box-sizing:border-box }
textarea { height:auto; min-height:70px; padding:7px 8px; resize:none; line-height:1.55 }
input:disabled,textarea:disabled { background:transparent; border-color:transparent; padding:0 }
button { color:#155e42; border:1px solid #dce8e0; border-radius:10px; background:white; min-height:34px; padding:0 12px; cursor:pointer; transition:transform .16s }
button:enabled:hover { transform:scale(1.03) }
button:disabled { opacity:.5; cursor:default }
button.primary { background:#155e42; color:white }
svg { width:15px; vertical-align:middle }
a { color:inherit; font-weight:600; margin-left:10px }
@media(max-width:760px) {
  button,input,:deep(.el-select__wrapper) { min-height:44px }
  input,textarea,:deep(.el-select__wrapper) { font-size:16px }
  a { display:inline-flex; align-items:center; min-height:44px }
}
</style>
