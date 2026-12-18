<script setup>
import { computed, reactive, ref } from 'vue'
import { ArrowRight, Check, DataAnalysis, Warning } from '@element-plus/icons-vue'
import { ElButton, ElDatePicker, ElDialog, ElInput, ElInputNumber } from 'element-plus'
import { submitFieldYieldCalibration } from '../api/fields'
import { shanghaiDate } from '../api/agronomy'
import { errorMessage } from '../api/prescriptions'
import LedgerChart from './LedgerChart.vue'

const props = defineProps({
  evaluation: Object,
  targetYieldKgPerMu: Number,
  writable: Boolean,
  fieldSelected: Boolean,
})
const emit = defineEmits(['calibrated'])

const money = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY', currencyDisplay: 'narrowSymbol' })
const num1 = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 1 })
const num2 = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

const hasActionableRisk = computed(() => Number(props.evaluation?.sevenDayOutlook?.avoidableLossYuanPerMu) > 0)
const statusLabel = { completed: '已锁定', current: '当前阶段', upcoming: '未到阶段' }

const modelOpen = ref(false)
const calOpen = ref(false)
const plainLabels = {
  water: '水分影响', thermal: '气温影响', recovery: '精准管理挽回', pest: '病虫害影响',
  lodging: '倒伏风险', calcium: '缺钙影响', coupling: '多种风险叠加', canopy: '无人机观测修正', quality: '品质折价',
}
const impacts = computed(() => (props.evaluation?.attributions ?? [])
  .map(item => ({ label:plainLabels[item.key] ?? item.label, detail:item.detail, value:Number(item.deltaKgPerMu) }))
  .filter(item => Number.isFinite(item.value) && item.value !== 0)
  .sort((a,b) => Math.abs(b.value) - Math.abs(a.value)))
const barValue = value => `${value > 0 ? '+' : ''}${Math.abs(value) < .05 ? num2.format(value) : num1.format(value)} kg`
const barOption = computed(() => {
  const items = impacts.value
  const values = items.map(item => item.value)
  const padding = Math.max(1, Math.max(0, ...values.map(Math.abs)) * .36)
  return colors => ({
    grid: { left:100, right:22, top:8, bottom:25 },
    tooltip: { trigger:'item', formatter:({ data }) => `${data.name} ${barValue(data.value)}/亩\n${data.detail || (data.value > 0 ? '该因素提高了预计亩产。' : '该因素降低了预计亩产。')}` },
    xAxis: { type:'value', min:Math.min(0, ...values) - padding, max:Math.max(0, ...values) + padding,
      splitNumber:4, axisLabel:{ color:colors.muted, fontSize:11, hideOverlap:true, formatter:value => num1.format(value) },
      splitLine:{ lineStyle:{ color:colors.line } } },
    yAxis: { type:'category', inverse:true, data:items.map(item => item.label),
      axisLine:{ show:false, onZero:false }, axisTick:{ show:false }, axisLabel:{ color:colors.ink, width:90, overflow:'truncate', fontSize:12 } },
    series: [{ type:'bar', barMaxWidth:15, label:{ show:true, color:colors.ink, fontSize:11, formatter:({ value }) => barValue(value) },
      data:items.map(item => ({ name:item.label, value:item.value, detail:item.detail,
        itemStyle:{ color:item.value > 0 ? '#1f7a53' : '#c75b46' }, label:{ position:item.value > 0 ? 'right' : 'left' } })) }],
  })
})
const calSaving = ref(false)
const calError = ref('')
const calForm = reactive({
  harvestDate: shanghaiDate(),
  actualYieldKgPerMu: undefined,
  notes: '',
})

function openCalibration() {
  calForm.actualYieldKgPerMu = props.evaluation.estimatedYieldKgPerMu
  calForm.harvestDate = shanghaiDate()
  calForm.notes = ''
  calError.value = ''
  calOpen.value = true
}

async function saveCalibration() {
  if (!props.writable || calSaving.value) return
  if (!Number.isFinite(calForm.actualYieldKgPerMu) || calForm.actualYieldKgPerMu < 0.1) {
    calError.value = '实收干果亩产须不少于 0.1 kg/亩'
    return
  }
  if (calForm.actualYieldKgPerMu > 2000) {
    calError.value = '实收干果亩产不能超过 2000 kg/亩'
    return
  }
  calSaving.value = true
  calError.value = ''
  try {
    const updated = await submitFieldYieldCalibration(props.evaluation.fieldId, {
      harvestDate: calForm.harvestDate || null,
      actualYieldKgPerMu: calForm.actualYieldKgPerMu,
      notes: calForm.notes,
    })
    calOpen.value = false
    emit('calibrated', updated)
  } catch (cause) {
    calError.value = await errorMessage(cause)
  } finally {
    calSaving.value = false
  }
}

function signedKg(val) {
  const n = Number(val)
  if (!Number.isFinite(n) || Math.abs(n) < 0.05) return ''
  return `${n > 0 ? '+' : ''}${num1.format(n)} kg/亩`
}

function signedYuan(val) {
  const n = Number(val)
  if (!Number.isFinite(n) || Math.abs(n) < 0.5) return ''
  return `${n > 0 ? '+' : '-'}${money.format(Math.abs(n))}/亩`
}
</script>


<template>
  <section class="ledger-card yield-card" aria-labelledby="ledger-yield-title">
    <header class="ledger-heading">
      <h3 id="ledger-yield-title">增减产归因</h3>
      <small v-if="impacts.length">亩产贡献（kg/亩）</small>
    </header>

    <LedgerChart v-if="impacts.length" class="yield-impact-chart" :option="barOption"
      :style="{ height:`${Math.max(152, impacts.length * 27 + 33)}px` }"
      :label="`亩产增减贡献：${impacts.map(item => `${item.label} ${barValue(item.value)}/亩`).join('，')}`" />
    <p v-else class="ledger-chart-empty">
      {{ evaluation ? '各环境因子平稳，暂无显著增减产偏差' : fieldSelected ? '当前地块暂无动态估产数据。' : '选择一个地块即可查看增减产归因与 7 日走势。' }}
    </p>

    <div v-if="evaluation?.sevenDayOutlook" class="yield-outlook" :class="{ 'is-calm': !hasActionableRisk }">
      <div>
        <span class="yield-outlook-tag">未来 7 天 · {{ hasActionableRisk ? '建议止损' : '走势平稳' }}</span>
        <strong>{{ evaluation.sevenDayOutlook.actionTitle }}</strong>
      </div>
      <a v-if="evaluation.sevenDayOutlook.ctaRoute" class="ledger-link" :href="evaluation.sevenDayOutlook.ctaRoute">
        {{ evaluation.sevenDayOutlook.ctaLabel }} <ArrowRight aria-hidden="true" />
      </a>
    </div>
    <button v-if="evaluation" type="button" class="ledger-link yield-model-link" @click="modelOpen = true">查看估产模型与实收校准 <ArrowRight aria-hidden="true" /></button>

    <el-dialog append-to-body v-if="evaluation" v-model="modelOpen" title="估产模型与实收校准" width="min(92vw, 720px)" align-center class="ledger-detail-dialog"
      :close-on-click-modal="!calSaving" :close-on-press-escape="!calSaving" :show-close="!calSaving" @closed="calOpen = false">
      <div class="yield-model">
        <section class="yield-diag-box">
          <h4>本季动态估产与静态目标</h4>
          <p>{{ evaluation.headline }}</p>
          <dl class="yield-model-metrics">
            <div><dt>动态估产</dt><dd>{{ num1.format(evaluation.estimatedYieldKgPerMu) }} kg/亩</dd></div>
            <div v-if="targetYieldKgPerMu != null"><dt>静态目标</dt><dd>{{ num1.format(targetYieldKgPerMu) }} kg/亩</dd></div>
            <div><dt>动态分级价</dt><dd>{{ money.format(evaluation.qualityPricing.effectivePriceYuanPerKg) }}/kg · {{ evaluation.qualityPricing.gradeLabel }}</dd></div>
          </dl>
          <p>预计范围 {{ num1.format(evaluation.yieldLowKgPerMu) }}–{{ num1.format(evaluation.yieldHighKgPerMu) }} kg/亩（±{{ num1.format(evaluation.uncertaintyPct) }}% · {{ evaluation.confidenceLevel }}）</p>
          <p v-if="evaluation.dataBadges?.length">{{ evaluation.dataBadges.join(' · ') }}</p>
        </section>
        <section v-if="evaluation.attributions?.length || evaluation.compoundCouplings?.length" class="yield-diag-box">
          <h4>增减产归因</h4>
          <ul class="yield-model-evidence">
            <li v-for="item in evaluation.attributions" :key="item.key">
              <strong>{{ item.label }} {{ signedKg(item.deltaKgPerMu) || signedYuan(item.deltaYuanPerMu) }}</strong>
              <p v-if="item.detail">{{ item.detail }}</p>
            </li>
          </ul>
          <p v-if="evaluation.compoundCouplings?.length" class="yield-couplings">
            <Warning aria-hidden="true" /> 复合逆境非线性耦合：{{ evaluation.compoundCouplings.join('；') }}
          </p>
          <p v-if="evaluation.sevenDayOutlook?.actionSummary">{{ evaluation.sevenDayOutlook.actionSummary }}</p>
          <p v-if="hasActionableRisk">
            若不处理，未来 7 天预计再损 {{ num1.format(evaluation.sevenDayOutlook.avoidableLossKgPerMu) }} kg/亩（{{ money.format(evaluation.sevenDayOutlook.avoidableLossYuanPerMu) }}/亩）；
            干预投入约 {{ money.format(evaluation.sevenDayOutlook.estimatedActionCostYuanPerMu) }}/亩，预计边际回报 {{ num1.format(evaluation.sevenDayOutlook.marginalRoi) }} : 1。
          </p>
        </section>
        <h4>四个生育期的得分与系数</h4>
        <div class="yield-stages">
          <article v-for="stage in evaluation.stages" :key="stage.code" :data-status="stage.status">
            <header>
              <strong>{{ stage.name }}</strong>
              <small>{{ statusLabel[stage.status] || stage.status }}</small>
            </header>
            <div class="yield-stage-score">
              <b>{{ stage.score }} 分</b>
              <span>系数 ×{{ num2.format(stage.factor) }}</span>
            </div>
            <small class="yield-stage-role">{{ stage.role }}</small>
            <p>{{ stage.summary }}</p>
          </article>
        </div>

        <div class="yield-diagnostics">
          <div class="yield-diag-box" :class="{ 'is-alert': evaluation.assimilation.hiddenStressDetected }">
            <h4><DataAnalysis aria-hidden="true" /> 1D 遥感状态同化</h4>
            <p>{{ evaluation.assimilation.summary }}</p>
            <small v-if="evaluation.assimilation.applied">
              机理先验 {{ num2.format(evaluation.assimilation.priorIndex) }}
              · 冠层观测 {{ num2.format(evaluation.assimilation.observedNdviIndex) }}
              · 增益 α={{ num2.format(evaluation.assimilation.gainAlpha) }}
              · 残差 {{ Number(evaluation.assimilation.residual) >= 0 ? '+' : '' }}{{ num2.format(evaluation.assimilation.residual) }}
            </small>
          </div>
          <div class="yield-diag-box">
            <h4><Check aria-hidden="true" /> 品质经济学与空间均衡</h4>
            <p>{{ evaluation.qualityPricing.summary }}</p>
            <p class="yield-spatial-note">{{ evaluation.spatial.summary }}</p>
            <div class="yield-cal-bar">
              <small v-if="evaluation.calibration.count > 0">
                已实收校准 {{ evaluation.calibration.count }} 次（系数 ×{{ num2.format(evaluation.calibration.factor) }}，最近实收 {{ num1.format(evaluation.calibration.lastActualYieldKgPerMu) }} kg/亩，误差 {{ num1.format(evaluation.calibration.lastErrorPct) }}%）
              </small>
              <small v-else>收获后录入真实干果亩产，算法将自动阻尼微调本地潜力基准，越种越准。</small>
              <el-button v-if="writable" size="small" @click="openCalibration">录入实收干果校准</el-button>
            </div>
          </div>
        </div>
        <form v-if="calOpen && writable" class="yield-cal-form" novalidate @submit.prevent="saveCalibration">
          <div class="yield-cal-field">
            <label for="ledger-harvest-date">收获日期</label>
            <el-date-picker id="ledger-harvest-date" v-model="calForm.harvestDate" type="date" value-format="YYYY-MM-DD" :disabled="calSaving" />
          </div>
          <div class="yield-cal-field">
            <label for="ledger-actual-yield">实收干果亩产（kg/亩）</label>
            <el-input-number id="ledger-actual-yield" v-model="calForm.actualYieldKgPerMu" :min="0.1" :max="2000" :precision="2" :step="5" :controls="false" :disabled="calSaving" />
          </div>
          <div class="yield-cal-field yield-cal-full">
            <label for="ledger-cal-notes">测产备注（选填）</label>
            <el-input id="ledger-cal-notes" v-model="calForm.notes" maxlength="200" placeholder="如：实打实收折干含水率 9%，二级果占比低" :disabled="calSaving" />
          </div>
          <p class="yield-cal-tip">当前模型动态估产为 <b>{{ num1.format(evaluation.estimatedYieldKgPerMu) }} kg/亩</b>，保存后将记录预测偏差并平滑微调本块地潜力基准。</p>
          <p v-if="calError" class="ps-error" role="alert">{{ calError }}</p>
          <div class="yield-cal-actions">
            <el-button :disabled="calSaving" @click="calOpen = false">取消</el-button>
            <el-button type="primary" native-type="submit" :loading="calSaving">保存实收并校准</el-button>
          </div>
        </form>
      </div>
    </el-dialog>
  </section>
</template>
