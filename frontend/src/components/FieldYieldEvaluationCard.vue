<script setup>
import { computed, reactive, ref } from 'vue'
import { ArrowRight, Check, DataAnalysis, Warning } from '@element-plus/icons-vue'
import { ElButton, ElDatePicker, ElDialog, ElInput, ElInputNumber } from 'element-plus'
import { submitFieldYieldCalibration } from '../api/fields'
import { shanghaiDate } from '../api/agronomy'
import { errorMessage } from '../api/prescriptions'

const props = defineProps({
  evaluation: Object,
  writable: Boolean,
})
const emit = defineEmits(['calibrated'])

const money = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY', currencyDisplay: 'narrowSymbol' })
const num1 = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 1 })
const num2 = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

const gradeTone = computed(() => {
  const g = props.evaluation?.healthGrade
  return g === 'A' ? 'good' : g === 'B' ? 'ok' : g === 'C' ? 'warn' : 'danger'
})
const hasActionableRisk = computed(() => Number(props.evaluation?.sevenDayOutlook?.avoidableLossYuanPerMu) > 0)
const statusLabel = { completed: '已锁定', current: '当前阶段', upcoming: '未到阶段' }

const calOpen = ref(false)
const calSaving = ref(false)
const calError = ref('')
const calForm = reactive({
  harvestDate: shanghaiDate(),
  actualYieldKgPerMu: 350,
  notes: '',
})

function openCalibration() {
  calForm.actualYieldKgPerMu = Number(props.evaluation?.estimatedYieldKgPerMu) || 350
  calForm.harvestDate = shanghaiDate()
  calForm.notes = ''
  calError.value = ''
  calOpen.value = true
}

async function saveCalibration() {
  if (!props.evaluation?.fieldId || calSaving.value) return
  if (!Number.isFinite(calForm.actualYieldKgPerMu) || calForm.actualYieldKgPerMu < 0.1) {
    calError.value = '实收干果亩产须不少于 0.1 kg/亩'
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
  <section v-if="evaluation" class="yield-card" aria-label="长势体检与动态估产">
    <div class="yield-top">
      <div class="yield-score-box" :data-tone="gradeTone">
        <span class="yield-grade">{{ evaluation.healthGrade }} 级</span>
        <strong>{{ evaluation.healthScore }}<small>分</small></strong>
        <small>{{ evaluation.healthLabel }}</small>
      </div>
      <div class="yield-main">
        <div class="yield-title-row">
          <h3>花生多因子长势评价与动态估产</h3>
          <span v-for="badge in evaluation.dataBadges" :key="badge" class="yield-badge">{{ badge }}</span>
        </div>
        <div class="yield-figures">
          <div class="yield-est">
            <span>动态估产</span>
            <strong>{{ num1.format(evaluation.estimatedYieldKgPerMu) }}<small>kg/亩</small></strong>
            <small class="yield-cone">区间 {{ num1.format(evaluation.yieldLowKgPerMu) }}–{{ num1.format(evaluation.yieldHighKgPerMu) }} kg/亩（±{{ num1.format(evaluation.uncertaintyPct) }}% · {{ evaluation.confidenceLevel }}）</small>
          </div>
          <div class="yield-price-pill" :data-warn="Number(evaluation.qualityPricing.aflatoxinFactor) < 0.95 || Number(evaluation.qualityPricing.podFillFactor) < 0.97">
            <span>动态分级价</span>
            <strong>{{ money.format(evaluation.qualityPricing.effectivePriceYuanPerKg) }}<small>/kg</small></strong>
            <small>{{ evaluation.qualityPricing.gradeLabel }}</small>
          </div>
        </div>
        <p class="yield-headline">{{ evaluation.headline }}</p>
      </div>
    </div>

    <div v-if="evaluation.attributions?.length" class="yield-chips" aria-label="产量与品质归因">
      <span v-for="item in evaluation.attributions" :key="item.key" class="yield-chip" :data-tone="item.tone" :title="item.detail">
        <em>{{ item.label }}</em>
        <strong v-if="signedKg(item.deltaKgPerMu)">{{ signedKg(item.deltaKgPerMu) }}</strong>
        <strong v-else-if="signedYuan(item.deltaYuanPerMu)">{{ signedYuan(item.deltaYuanPerMu) }}</strong>
      </span>
    </div>

    <div v-if="evaluation.compoundCouplings?.length" class="yield-couplings">
      <Warning aria-hidden="true" />
      <div>
        <strong>复合逆境非线性耦合已触发：</strong>
        <span>{{ evaluation.compoundCouplings.join('；') }}</span>
      </div>
    </div>

    <div class="yield-outlook" :class="{ 'is-calm': !hasActionableRisk }">
      <div class="yield-outlook-copy">
        <span class="yield-outlook-tag">{{ hasActionableRisk ? '未来 7 天止损机会' : '未来 7 天走势' }}</span>
        <strong>{{ evaluation.sevenDayOutlook.actionTitle }}</strong>
        <small v-if="hasActionableRisk">
          若放任 7 天预计再损 {{ num1.format(evaluation.sevenDayOutlook.avoidableLossKgPerMu) }} kg/亩（{{ money.format(evaluation.sevenDayOutlook.avoidableLossYuanPerMu) }}/亩）
          · 干预投入约 {{ money.format(evaluation.sevenDayOutlook.estimatedActionCostYuanPerMu) }}/亩
          · 预计边际 ROI <b>{{ num1.format(evaluation.sevenDayOutlook.marginalRoi) }} : 1</b>
        </small>
        <small v-else>{{ evaluation.sevenDayOutlook.actionSummary }}</small>
      </div>
      <a class="yield-outlook-cta" :href="evaluation.sevenDayOutlook.ctaRoute">
        {{ evaluation.sevenDayOutlook.ctaLabel }} <ArrowRight aria-hidden="true" />
      </a>
    </div>

    <details class="yield-details">
      <summary>查看分阶段递推得分、遥感状态同化与收后实测校准</summary>
      <div class="yield-detail-body">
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
      </div>
    </details>

    <el-dialog v-model="calOpen" title="录入收获实测干果亩产（在线自校准）" width="min(92vw, 540px)" align-center append-to-body>
      <form class="yield-cal-form" @submit.prevent="saveCalibration">
        <div class="yield-cal-field">
          <label>收获日期</label>
          <el-date-picker v-model="calForm.harvestDate" type="date" value-format="YYYY-MM-DD" :disabled="calSaving" />
        </div>
        <div class="yield-cal-field">
          <label>实收干果亩产（kg/亩）</label>
          <el-input-number v-model="calForm.actualYieldKgPerMu" :min="0.1" :max="2000" :precision="2" :step="5" :controls="false" :disabled="calSaving" />
        </div>
        <div class="yield-cal-field yield-cal-full">
          <label>测产备注（选填）</label>
          <el-input v-model="calForm.notes" maxlength="200" placeholder="如：实打实收折干含水率 9%，二级果占比低" :disabled="calSaving" />
        </div>
        <p class="yield-cal-tip">当前模型动态估产为 <b>{{ num1.format(evaluation.estimatedYieldKgPerMu) }} kg/亩</b>，保存后将记录预测偏差并平滑微调本块地潜力基准。</p>
        <p v-if="calError" class="ps-error" role="alert">{{ calError }}</p>
      </form>
      <template #footer>
        <div class="yield-cal-actions">
          <el-button :disabled="calSaving" @click="calOpen = false">取消</el-button>
          <el-button type="primary" :loading="calSaving" @click="saveCalibration">保存实收并校准</el-button>
        </div>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.yield-card {
  margin-top: 12px;
  padding: 14px 16px;
  border-radius: 13px;
  background: linear-gradient(180deg, #fafdfb, #f5faf7);
  border: 1px solid #d7e7dd;
  display: grid;
  gap: 10px;
  font-variant-numeric: tabular-nums;
}
.yield-top { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 14px; align-items: stretch; }
.yield-score-box {
  min-width: 96px;
  padding: 10px 12px;
  border-radius: 12px;
  display: grid;
  place-items: center;
  align-content: center;
  gap: 2px;
  border: 1px solid #c5dfd0;
  background: #eaf6ef;
  color: #155138;
}
.yield-score-box[data-tone="warn"] { background: #fdf5e4; border-color: #ecd39e; color: #87550c; }
.yield-score-box[data-tone="danger"] { background: #fdf0ee; border-color: #ebc3bd; color: #9c3028; }
.yield-grade { font-size: .72rem; font-weight: 700; opacity: .9; }
.yield-score-box strong { font-size: 1.72rem; line-height: 1.05; letter-spacing: -.02em; }
.yield-score-box strong small { font-size: .78rem; font-weight: 500; margin-left: 2px; }
.yield-score-box > small { font-size: .73rem; font-weight: 600; }
.yield-main { min-width: 0; display: grid; gap: 6px; }
.yield-title-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.yield-title-row h3 { margin: 0; font-size: .9rem; color: #193f2f; }
.yield-badge { padding: 2px 7px; border-radius: 999px; background: #edf4ef; border: 1px solid #dce8e0; color: #466457; font-size: .71rem; }
.yield-figures { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 8px 16px; }
.yield-est { display: flex; flex-wrap: wrap; align-items: baseline; gap: 6px; }
.yield-est > span, .yield-price-pill > span { font-size: .75rem; color: #546e62; }
.yield-est strong { font-size: 1.24rem; color: #145439; }
.yield-est strong small, .yield-price-pill strong small { font-size: .75rem; font-weight: 500; margin-left: 2px; color: #4e695c; }
.yield-cone { font-size: .74rem; color: #587166; }
.yield-price-pill {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
  padding: 4px 10px;
  border-radius: 8px;
  background: #fff;
  border: 1px solid #dde9e1;
}
.yield-price-pill strong { font-size: .96rem; color: #1a543c; }
.yield-price-pill > small { font-size: .72rem; color: #526b60; }
.yield-price-pill[data-warn="true"] { background: #fff7ed; border-color: #edd0a3; }
.yield-price-pill[data-warn="true"] strong, .yield-price-pill[data-warn="true"] > small { color: #9a4913; }
.yield-headline { margin: 0; font-size: .82rem; color: #264a3a; line-height: 1.45; }

.yield-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.yield-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 9px;
  border-radius: 7px;
  font-size: .75rem;
  background: #fff;
  border: 1px solid #dce8e0;
  color: #365748;
}
.yield-chip em { font-style: normal; }
.yield-chip strong { font-weight: 700; }
.yield-chip[data-tone="good"] { background: #edf8f1; border-color: #c5e3d0; color: #155c3d; }
.yield-chip[data-tone="warn"] { background: #fff8eb; border-color: #efd7a8; color: #8c5910; }
.yield-chip[data-tone="danger"] { background: #fff2f0; border-color: #f0c9c3; color: #9c2e27; }

.yield-couplings {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  padding: 8px 11px;
  border-radius: 9px;
  background: #fff3ef;
  border: 1px solid #f0cac0;
  color: #8f2d24;
  font-size: .77rem;
  line-height: 1.45;
}
.yield-couplings svg { width: 15px; height: 15px; flex: none; margin-top: 2px; }

.yield-outlook {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 14px;
  padding: 9px 12px;
  border-radius: 10px;
  background: #fff9ee;
  border: 1px solid #eed9ae;
  color: #6b470c;
}
.yield-outlook.is-calm { background: #f2f8f4; border-color: #dceae1; color: #24523e; }
.yield-outlook-copy { display: flex; flex-wrap: wrap; align-items: baseline; gap: 4px 8px; font-size: .79rem; }
.yield-outlook-tag {
  padding: 1px 7px;
  border-radius: 999px;
  background: rgba(154, 96, 12, .12);
  font-size: .71rem;
  font-weight: 700;
}
.yield-outlook.is-calm .yield-outlook-tag { background: rgba(21, 97, 68, .10); }
.yield-outlook-copy small { color: inherit; opacity: .9; }
.yield-outlook-cta {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: #145b40;
  font-size: .8rem;
  font-weight: 700;
  text-decoration: none;
  white-space: nowrap;
}
.yield-outlook-cta:hover { text-decoration: underline; }
.yield-outlook-cta svg { width: 14px; height: 14px; }

.yield-details { font-size: .78rem; color: #476457; }
.yield-details summary { cursor: pointer; font-weight: 650; color: #265943; min-height: 24px; }
.yield-detail-body { display: grid; gap: 10px; margin-top: 10px; }
.yield-stages { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 8px; }
.yield-stages article {
  padding: 9px 10px;
  border-radius: 10px;
  background: #fff;
  border: 1px solid #e1ece5;
  display: grid;
  align-content: start;
  gap: 4px;
}
.yield-stages article[data-status="current"] { border-color: #82b898; background: #f3faf5; }
.yield-stages article[data-status="upcoming"] { opacity: .82; }
.yield-stages header { display: flex; justify-content: space-between; align-items: center; gap: 4px; }
.yield-stages header strong { font-size: .8rem; color: #1a4030; }
.yield-stages header small { font-size: .7rem; color: #5b7468; }
.yield-stage-score { display: flex; align-items: baseline; justify-content: space-between; }
.yield-stage-score b { font-size: .96rem; color: #16593d; }
.yield-stage-score span { font-size: .72rem; color: #5b7468; }
.yield-stage-role { font-size: .71rem; color: #557063; font-weight: 600; }
.yield-stages p { margin: 0; font-size: .73rem; color: #4e675b; line-height: 1.4; }

.yield-diagnostics { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.yield-diag-box {
  padding: 10px 12px;
  border-radius: 10px;
  background: #fff;
  border: 1px solid #e1ece5;
  display: grid;
  gap: 5px;
  align-content: start;
}
.yield-diag-box.is-alert { background: #fff5f3; border-color: #efc8c1; }
.yield-diag-box h4 { margin: 0; display: flex; align-items: center; gap: 5px; font-size: .8rem; color: #1d4634; }
.yield-diag-box h4 svg { width: 15px; height: 15px; }
.yield-diag-box p { margin: 0; font-size: .76rem; color: #3d5a4d; line-height: 1.45; }
.yield-spatial-note { color: #567064; }
.yield-cal-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding-top: 6px;
  margin-top: 2px;
  border-top: 1px dashed #dce8e0;
}
.yield-cal-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.yield-cal-field { display: grid; gap: 5px; }
.yield-cal-field label { font-size: .82rem; font-weight: 650; color: #244738; }
.yield-cal-full { grid-column: 1 / -1; }
.yield-cal-form :deep(.el-date-editor), .yield-cal-form :deep(.el-input-number) { width: 100%; }
.yield-cal-tip { grid-column: 1 / -1; margin: 0; font-size: .79rem; color: #4d675b; }
.yield-cal-actions { display: flex; justify-content: flex-end; gap: 8px; }

@media (max-width: 820px) {
  .yield-top { grid-template-columns: 1fr; }
  .yield-stages { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .yield-diagnostics { grid-template-columns: 1fr; }
}
</style>
