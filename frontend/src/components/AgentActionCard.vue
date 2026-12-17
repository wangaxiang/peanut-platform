<script setup>
import { computed, ref, watch } from 'vue'
import { ElSelect, ElOption } from 'element-plus'
import { Delete, Warning } from '@element-plus/icons-vue'
import { approveAgentAction, rejectAgentAction } from '../api/agent'
import { decodeBlobError } from '../api/blobError'
import { getReportPdf } from '../api/knowledge'
import { getAlert } from '../api/iot'
import { getPestDetail, severity } from '../api/pest'
import { pestNames } from '../api/prescriptions'
import { useAuthStore } from '../stores/auth'
import { metrics, units, operators } from './watchdogLabels'
import { memoryTypes } from './memoryTypes'

const props = defineProps({ action:{ type:Object, required:true }, saved:Boolean, targetField:String, locked:Boolean })
const emit = defineEmits(['updated','follow-up','busy','edited'])
const auth = useAuthStore()
const titles = { ALERT_RESOLVE:'处置告警', PEST_REVIEW:'病虫害复核', IRRIGATION_TASK:'水肥任务', PRESCRIPTION_DRAFT:'变量处方草稿', FARM_EVENT_BATCH:'农事入账', VETOED_BLOCKED:'农艺安全红线', WATCHDOG_CREATE:'启用主动哨兵', MEMORY_SAVE:'保存地块记忆', PATROL_MISSION:'无人机巡田任务', GROWTH_REPORT:'农情长势报告 (PDF)' }
const links = { ALERT_RESOLVE:'查看告警', PEST_REVIEW:'查看检出', IRRIGATION_TASK:'前往水肥控制', PRESCRIPTION_DRAFT:'前往处方工作室', FARM_EVENT_BATCH:'查看农事档案', WATCHDOG_CREATE:'查看监测地块', MEMORY_SAVE:'查看地块档案', PATROL_MISSION:'前往无人机巡田', GROWTH_REPORT:'查看 / 下载 PDF' }
const confirmLabels = { MEMORY_SAVE:'确认写入', FARM_EVENT_BATCH:'确认写入' }
const types = { SOW:'播种', FERTILIZE:'施肥', SPRAY:'施药', HARVEST:'采收', IRRIGATE:'灌溉', INSPECT:'巡田', CLEARING:'清田', DRAIN:'排涝', GROWTH_CONTROL:'控旺', FOLIAR_CALCIUM:'叶面补钙', MULCH_WEED:'覆膜除草', DRYING:'晾晒' }
const writable = computed(() => !auth.enabled || ['ADMIN','OPERATOR'].includes(auth.user?.role))
const pending = computed(() => props.action.status === 'PENDING')
const busy = ref(false), confirm = ref(false), error = ref('')
const disabled = computed(() => !writable.value || busy.value || !props.saved || props.locked)
const draft = ref()
const quota = ref()
const subject = ref('')
const baseline = ref('')
watch(draft, value => emit('edited',JSON.stringify(value)!==baseline.value), {deep:true})
watch(() => props.action, async (action,_,cleanup) => {
  const p = action.finalPayload ?? action.proposedPayload
  subject.value = ''
  let active = true
  cleanup(() => { active = false })
  try {
    if (action.actionType === 'ALERT_RESOLVE') {
      const { alert } = await getAlert(p.alertId)
      if (active && alert?.fieldId === action.fieldId) subject.value = alert.title
    } else if (action.actionType === 'PEST_REVIEW') {
      const { detection } = await getPestDetail(p.detectionId)
      if (!active || detection?.fieldId !== action.fieldId) return
      const names = [...new Set((detection.detections || []).map(d=>d.name).filter(Boolean))]
      subject.value = [detection.expertPestName || names.join('、'),severity[detection.severity],
        detection.simulated ? '演示样本' : ''].filter(Boolean).join(' · ')
    }
  } catch { if (active) subject.value = '详情暂不可用，请先核对原记录' }
}, { immediate:true })
const patrol = computed(() => props.action.actionType === 'PATROL_MISSION')
const blocked = computed(() => props.action.status === 'VETOED_BLOCKED' || props.action.actionType === 'VETOED_BLOCKED')
const receiptLink = computed(() => props.action.receipt?.deepLink)
const opensNewTab = computed(() => /^(?:\/api\/|https?:\/\/)/i.test(receiptLink.value ?? ''))
const warnings = computed(() => Array.isArray(draft.value.warnings) ? draft.value.warnings : [])
const advisory = computed(() => warnings.value.length
  ? draft.value.advisory?.replace('。' + warnings.value.join('；'), '') : draft.value.advisory)
watch(() => props.action, action => {
  draft.value = JSON.parse(JSON.stringify(action.finalPayload ?? action.proposedPayload))
  if (action.actionType==='IRRIGATION_TASK') quota.value = Number.isFinite(draft.value.waterM3PerMu)
    ? draft.value.waterM3PerMu.toFixed(2) : ''
  if (action.actionType==='PRESCRIPTION_DRAFT') {
    if (draft.value.mapType==='spray' && !draft.value.targetPestCode) draft.value.targetPestCode = 'leaf_spot'
    if (draft.value.mapType!=='spray' && !Number.isFinite(draft.value.targetYieldKgMu)) draft.value.targetYieldKgMu = 350
  }
  if (action.actionType==='PATROL_MISSION' && (draft.value.scheduledAt || draft.value.scheduleCron || !draft.value.droneDeviceId || draft.value.warnings?.length)) draft.value.autoLaunch = false
  baseline.value = JSON.stringify(draft.value)
  confirm.value = false
}, { immediate:true })
watch(() => draft.value?.mapType, mapType => {
  if (props.action.actionType !== 'PRESCRIPTION_DRAFT' || !draft.value) return
  if (mapType === 'spray' && !draft.value.targetPestCode) draft.value.targetPestCode = 'leaf_spot'
  if (mapType !== 'spray' && !Number.isFinite(draft.value.targetYieldKgMu)) draft.value.targetYieldKgMu = 350
})
const status = computed(() => ({
  PENDING:'待确认', REJECTED:'已驳回', VETOED_BLOCKED:'已拦截', FAILED:'执行失败',
  EXECUTED:props.action.receipt?.decision === 'MODIFIED_APPROVED' ? '已修改执行' : '已执行',
})[props.action.status])
const capacity = computed(() => {
  const d = draft.value
  if (d.maxFlowLMin && d.durationMin) return Math.floor(d.maxFlowLMin * d.zoneIds.length * d.durationMin / 10) / 100
})
const depth = computed(() => draft.value.waterM3PerMu * 1.5)
const scheduledAt = computed({
  get() {
    if (!draft.value.scheduledAt) return ''
    const time = new Date(draft.value.scheduledAt)
    if (!Number.isFinite(time.getTime())) return ''
    return new Date(time.getTime() - time.getTimezoneOffset() * 60000).toISOString().slice(0,16)
  },
  set(value) {
    draft.value.scheduledAt = value ? new Date(value).toISOString() : null
    if (value) { draft.value.scheduleCron = null; draft.value.autoLaunch = false }
  },
})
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
  if (patrol.value && !draft.value.droneDeviceId) return '未匹配在线无人机，请绑定或启用设备后重新起草。'
  if (props.action.actionType !== 'IRRIGATION_TASK') return
  const d = draft.value
  if (!d.deviceId) return '未匹配在线控制器，暂不可派发'
  if (!(d.totalWaterM3>0)) return '请填写有效灌水量'
  if (d.totalWaterM3 > capacity.value) return '超过当前时长的流量上限，请减量或延长时长'
  if (d.fertilizer?.concentrationPct > d.maxConcentrationPct) return '超过安全浓度，请增加水量'
})
async function decide(approve,confirmed=false) {
  if (!pending.value || blocked.value || disabled.value || (approve && warning.value)) return
  if (approve && props.action.safetyLevel === 'L3') {
    if (!confirmed || !confirm.value) { confirm.value = true; return }
  }
  busy.value = true
  emit('busy',true)
  error.value = ''
  try {
    const payload = confirm.value ? { ...draft.value, acknowledgeWarnings:true } : draft.value
    const result = approve ? await approveAgentAction(props.action.id,payload)
      : await rejectAgentAction(props.action.id,'用户选择暂不执行')
    emit('updated',result)
  } catch (e) {
    error.value = e.response?.data?.msg ?? e.response?.data?.message ?? e.message
  } finally {
    confirm.value = busy.value = false
    emit('busy',false)
  }
}

async function openReceipt(event) {
  if (props.action.actionType !== 'GROWTH_REPORT' || !auth.enabled || !receiptLink.value?.startsWith('/api/')) return
  event.preventDefault()
  const tab = window.open('about:blank', '_blank')
  if (!tab) { error.value = '浏览器拦截了 PDF 窗口'; return }
  tab.opener = null
  error.value = ''
  try {
    const url = URL.createObjectURL(await getReportPdf(receiptLink.value))
    setTimeout(() => URL.revokeObjectURL(url), 60000)
    tab.location.replace(url)
  } catch (failure) {
    tab.close()
    error.value = await decodeBlobError(failure,'无法打开 PDF')
  }
}
</script>

<template>
  <form class="action" :class="{ blocked }" @submit.prevent="decide(true,$event.submitter?.value==='confirm')">
    <header><strong>{{ titles[action.actionType] }}</strong><span :class="{ caution:pending && action.actionType==='IRRIGATION_TASK' }">{{ blocked ? '安全拦截' : pending ? (action.actionType==='IRRIGATION_TASK' ? '安全复核' : '待你确认') : status }}</span></header>
    <b v-if="targetField">{{ targetField }}</b>
    <template v-if="blocked">
      <b>这次不能执行</b><div>{{ action.vetoReason }}</div>
    </template>
    <fieldset v-else :disabled="!pending || disabled || confirm">
      <template v-if="action.actionType==='ALERT_RESOLVE'">
        <p>{{ subject || draft.alertTitle || draft.title || '设备告警' }} · #{{ draft.alertId }}</p>
        <label>处理方式<select v-model="draft.alertAction" required>
          <option value="acknowledge">确认已知晓</option><option value="resolve">标记已解决</option>
        </select></label>
        <label>处置备注<textarea rows="2" v-model.trim="draft.note" /></label>
      </template>
      <template v-if="action.actionType==='PEST_REVIEW'">
        <p>{{ subject || draft.pestName || '病虫害检出' }} · #{{ draft.detectionId }}</p>
        <label>复核结论<select v-model="draft.reviewStatus" required>
          <option value="agreed">同意 AI 结论</option><option value="rejected">判为误报忽略</option>
        </select></label>
        <label>复核意见<textarea rows="2" v-model.trim="draft.advice" /></label>
      </template>
      <template v-if="patrol">
        <label>任务名称<input required maxlength="100" v-model.trim="draft.taskName"></label>
        <label>巡检目的<textarea rows="2" maxlength="240" v-model.trim="draft.purpose" /></label>
        <div class="pair patrol-summary">
          <span>已按地块边界规划 <b>{{ draft.waypointCount }}</b> 个航点</span>
          <span v-if="draft.droneDeviceId">匹配无人机 <b>#{{ draft.droneDeviceId }}</b></span>
        </div>
        <label>计划执行时间<input type="datetime-local" v-model="scheduledAt"></label>
        <label v-if="pending" class="launch"><input type="checkbox" role="switch" v-model="draft.autoLaunch"
          :disabled="!!draft.scheduledAt || !!draft.scheduleCron || !draft.droneDeviceId || warnings.length > 0">创建后立即起飞</label>
        <p v-if="pending && draft.autoLaunch">当前仅提交起飞意向。任务创建后仍需到巡田中心确认航线和天气，手动下发。</p>
      </template>
      <template v-if="action.actionType==='GROWTH_REPORT'">
        <p class="report-title">{{ draft.title }}</p>
        <label>报告截止日期<input type="date" required v-model="draft.reportDate"></label>
        <p class="report-summary">{{ draft.summaryHint || '汇总近 7 日墒情、气象、农事与长势评估，生成 PDF 报告。' }}</p>
      </template>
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
        <small>{{ advisory }}</small>
      </template>
      <template v-if="action.actionType==='PRESCRIPTION_DRAFT'">
        <label>处方标题<input required maxlength="160" v-model.trim="draft.title"></label>
        <div class="pair">
          <label>作业类型
            <el-select v-model="draft.mapType" :disabled="!pending || disabled" :teleported="false" class="botanical-select">
              <el-option value="fertilize" label="施肥"/><el-option value="spray" label="植保"/>
            </el-select>
          </label>
          <label v-if="draft.mapType==='spray'">防治对象
            <el-select v-model="draft.targetPestCode" :disabled="!pending || disabled" :teleported="false" class="botanical-select">
              <el-option v-for="(name,code) in pestNames" :key="code" :value="code" :label="name"/>
            </el-select>
          </label>
          <label v-else>目标亩产 (kg/亩)<input type="number" required min="200" max="600" v-model.number="draft.targetYieldKgMu"></label>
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
    <aside v-if="!blocked && (warnings.length || (pending && warning))" class="action-warning">
      <b><Warning aria-hidden="true" />请留意<span v-if="pending && !warning"> · 可确认</span></b>
      <ul v-if="warnings.length"><li v-for="(item,index) in warnings" :key="index">{{ item }}</li></ul>
      <p v-if="pending && warning">
        {{ warning }} <a v-if="patrol" :href="'#/patrol/devices?fieldId='+action.fieldId">前往设备接入</a>
      </p>
    </aside>
    <Transition name="agent-fade" mode="out-in">
      <div v-if="action.status==='EXECUTED'">
        <div class="receipt">
          已写入系统 <a v-if="receiptLink" :href="receiptLink" :target="opensNewTab ? '_blank' : undefined"
            :rel="opensNewTab ? 'noopener' : undefined" @click="openReceipt">{{ links[action.actionType] }}</a>
          <div v-if="action.receipt?.memoryHint">{{ action.receipt.memoryHint }}</div>
        </div>
        <div v-if="action.receipt?.followUp?.label" class="action-follow-up">
          <span>{{ action.receipt.followUp.prompt ? '下一步建议 · ' : '' }}{{ action.receipt.followUp.label }}</span>
          <button v-if="writable && action.receipt.followUp.prompt" type="button" :disabled="locked"
            @click="emit('follow-up',{fieldId:action.fieldId,message:action.receipt.followUp.prompt})">一键衔接</button>
        </div>
      </div>
      <footer v-else-if="pending && !blocked && confirm">
        确认向{{ targetField || '地块' }}下发此水肥任务？
        <button type="button" :disabled="busy" @click="confirm=false">取消</button>
        <button class="primary" type="submit" value="confirm" :disabled="disabled">确认派发</button>
      </footer>
      <footer v-else-if="pending && !blocked">
        <small v-if="!writable">当前账号仅可查看</small>
        <small v-else-if="!saved">会话保存后可审批</small>
        <button type="button" :disabled="disabled" @click="decide(false)">先不用</button>
        <button type="submit" class="primary" :disabled="disabled || !!warning">{{ confirmLabels[action.actionType] ?? '确认执行' }}</button>
      </footer>
    </Transition>
    <div v-if="error || action.receipt?.errorMessage" role="alert">{{ error || action.receipt.errorMessage }}</div>
  </form>
</template>

<style scoped>
.action { margin:12px 0; background:white; border:1px solid #dce8e0; border-radius:16px; padding:14px; color:#385648; font-size:14px; line-height:1.6; font-variant-numeric:tabular-nums; overflow-wrap:anywhere }
header,footer { display:flex; align-items:center; gap:8px }
header { margin-bottom:8px }
strong { font-size:15px; color:#155e42 }
header span,aside,.receipt { border-radius:9px; padding:4px 9px; color:#155e42; background:#edf6ef }
header span { margin-left:auto; padding:3px 10px; font-size:13px; white-space:nowrap }
aside,.caution,footer:has([value=confirm]) { color:#b86b11; background:#fff7e9 }
aside,.receipt,footer { margin-top:10px; padding:9px }
.blocked,.blocked strong,.blocked span,[role=alert] { background:#fdf3f2; color:#b43a35 }
header small,header button,footer button:first-of-type { margin-left:auto }
header small { padding:2px 8px; border-radius:12px; background:#f6f9f6 }
.blocked header small { color:#b43a35; background:white }
small { color:#607568; font-size:12px }
fieldset { padding:0; margin:0; border:0; min-width:0 }
fieldset > label { display:block; margin-top:8px }
.patrol-summary { padding:8px 10px; border-radius:9px; background:#edf6ef; color:#345947 }
.report-title { margin:6px 0; font-weight:650 }
.report-summary { margin:8px 0 0 }
.action-warning { color:#785019; border:1px solid #efd3a2; border-radius:10px }
.action-warning b { display:flex; align-items:center; gap:5px }
.action-warning ul { margin:4px 0 0; padding-inline-start:20px }
.action-warning p { margin:4px 0 0 }
.action-warning a { margin-inline-start:0 }
section+section,footer { border-top:1px solid #dce8e0; margin-top:12px; padding:12px 0 0 }
footer { flex-wrap:wrap }
.pair { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:8px; margin:8px 0 }
.costs { grid-template-columns:30% minmax(0,1fr) }
select,input,textarea { display:block; color:#203d31; font:inherit; font-variant-numeric:tabular-nums; border:1px solid #dce8e0; width:100%; height:34px; background:#f6f9f6; border-radius:9px; padding:5px 8px; box-sizing:border-box }
textarea { height:auto; min-height:70px; padding:7px 8px; resize:none; line-height:1.55 }
input:disabled,textarea:disabled { background:transparent; border-color:transparent; padding:0 }
button { color:#155e42; border:1px solid #dce8e0; border-radius:10px; background:white; min-height:34px; padding:0 12px; cursor:pointer; transition:transform .16s }
button:enabled:hover { transform:scale(1.03) }
button:disabled { opacity:.5; cursor:default }
button.primary { background:#155e42; color:white }
svg { width:15px; vertical-align:middle }
.action-follow-up { display:flex; flex-wrap:wrap; gap:3px 9px; align-items:center; margin:6px 0 0; color:#4f6c5e }
.action-follow-up > button { min-height:44px }
.is-dark .action { background:#163327; border-color:#365747; color:#e7f7ec; color-scheme:dark }
.is-dark .action :is(strong,button:not(.primary),small,.action-follow-up) { color:#a9edbf }
.is-dark .action :is(header small,header span,.receipt,button:not(.primary),select,input,textarea,.patrol-summary) { background:#204635; color:#e7f7ec; border-color:#365747 }
.is-dark .action :is(aside,.caution,footer:has([value="confirm"])) { background:#47351f; color:#ffc780; border-color:#7d6037 }
.is-dark .action.blocked,.is-dark .action.blocked :is(strong,header span,header small),.is-dark .action [role="alert"] { background:#4a2526; color:#ffb5ae }
.is-dark .action :deep(.el-select) { --el-fill-color-blank:#204635; --el-text-color-regular:#e7f7ec; --el-border-color:#365747 }
@media(prefers-reduced-motion:reduce) { .action button { transition:none } }
a { color:inherit; font-weight:600; margin-left:10px }
@media(max-width:760px) {
  button,input,:deep(.el-select__wrapper) { min-height:44px }
  input,textarea,:deep(.el-select__wrapper) { font-size:16px }
  a { display:inline-flex; align-items:center; min-height:44px }
}
fieldset > label.launch { display:flex; align-items:center; gap:9px; margin:14px 0 6px }
.launch input { width:18px; height:18px; min-height:0; margin:0; accent-color:#176443 }
fieldset > p { margin:6px 0; font-weight:550 }
fieldset > label > select { height:40px; margin-top:4px }
footer button { min-height:40px; padding:0 18px; font:inherit; font-weight:600 }
</style>
