<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElAutocomplete } from 'element-plus'
import { agronomyReferences, shanghaiDate } from '../api/agronomy'

const props = defineProps({
  modelValue: Boolean,
  field: Object,
  saving: Boolean,
  error: String,
  preserveValues: Boolean,
})
const emit = defineEmits(['update:modelValue', 'submit', 'redraw', 'adjust'])
const stages = ['苗期', '花针期', '结荚期', '饱果期', '收获期']
const recommended = computed(() => agronomyReferences.value?.soilCapacity ?? {})
const soils = computed(() => Object.keys(recommended.value))
const cycles = computed(() => agronomyReferences.value?.varietyCycles ?? {})
const varieties = computed(() => Object.keys(cycles.value))
const suggestVarieties = (query,show) => {
  const key=query.replace(/\s+/g,'').toLowerCase()
  show(varieties.value.filter(value=>value.toLowerCase().includes(key)).map(value=>({value})))
}
const manualCapacity = ref(false), manualCycle = ref(false)
const today = shanghaiDate
const disabledCalibrationDate = date =>
  [date.getFullYear(),String(date.getMonth()+1).padStart(2,'0'),String(date.getDate()).padStart(2,'0')].join('-')>today()
const futureSowing = computed(() => values.sowDate && values.sowDate > today())
const offSeason = computed(() => {
  if (!values.sowDate) return false
  const month = Number(values.sowDate.slice(5, 7))
  return month <= 2 || month >= 10
})
const values = reactive({ name: '', soilType: '', variety: '', sowDate: '', ownerName: '', remark: '', fieldCapacityVwc: null,
  varietyCycleDays: '', calibratedGrowthStage: '', calibratedStageAt: '' })

watch(() => props.modelValue, open => {
  if (!open || props.preserveValues) return
  const field=props.field
  manualCapacity.value = field?.fieldCapacityVwc != null
    && ![30, recommended.value[field.soilType]].includes(Number(field.fieldCapacityVwc))
  manualCycle.value = field?.varietyCycleDays != null
    && ![125, cycles.value[field.variety]].includes(Number(field.varietyCycleDays))
  for (const key of Object.keys(values)) {
    const numeric = key === 'fieldCapacityVwc' || key === 'varietyCycleDays'
    values[key] = props.field?.[key] ?? (numeric ? null : '')
  }
})

function varietyChanged(value) {
  if (!manualCycle.value) values.varietyCycleDays = cycles.value[value?.replace(/\s+/g, '')] ?? 125
}

function calibrationChanged(stage) {
  if (!stage) values.calibratedStageAt = ''
  else if (!values.calibratedStageAt) values.calibratedStageAt = today()
}

function soilChanged(soil) {
  if (!manualCapacity.value) values.fieldCapacityVwc = recommended.value[soil] ?? 30
}

function submit() {
  if (!values.name.trim() || (values.calibratedGrowthStage && (!values.calibratedStageAt || values.calibratedStageAt>today()))) return
  emit('submit', {
    name: values.name.trim(),
    soilType: values.soilType || null,
    variety: values.variety.trim() || null,
    sowDate: values.sowDate || null,
    ownerName: values.ownerName.trim() || null,
    remark: values.remark.trim() || null,
    fieldCapacityVwc: values.fieldCapacityVwc ?? recommended.value[values.soilType] ?? 30,
    varietyCycleDays: values.varietyCycleDays ?? cycles.value[values.variety.replace(/\s+/g,'')] ?? 125,
    calibratedGrowthStage: values.calibratedGrowthStage,
    calibratedStageAt: values.calibratedGrowthStage ? values.calibratedStageAt : null,
  })
}
</script>

<template>
  <el-dialog :model-value="modelValue" :title="field ? '编辑地块' : '登记地块'"
    width="min(620px, calc(100vw - 32px))" align-center :close-on-click-modal="false"
    :close-on-press-escape="!saving" :show-close="!saving" append-to-body
    @update:model-value="emit('update:modelValue', $event)">
    <form class="dialog-form" @submit.prevent="submit">
      <label for="field-name">地块名称 <span class="required">*</span></label>
      <el-input id="field-name" v-model="values.name" maxlength="100" placeholder="例如：东区 3 号田" />
      <label for="field-soil">土壤类型</label>
      <el-select id="field-soil" v-model="values.soilType" @change="soilChanged" placeholder="选择土壤类型" clearable>
        <el-option v-for="soil in soils" :key="soil" :label="soil" :value="soil" />
        <el-option v-if="values.soilType && !soils.includes(values.soilType)"
          :label="values.soilType" :value="values.soilType" />
      </el-select>
      <label for="field-variety">花生品种</label>
      <ElAutocomplete id="field-variety" v-model="values.variety" :fetch-suggestions="suggestVarieties"
        maxlength="100" placeholder="输入品种或选择建议" clearable
        @update:model-value="varietyChanged" />
      <label for="field-sow-date">播种日期</label>
      <el-date-picker id="field-sow-date" v-model="values.sowDate" type="date" editable clearable
        value-format="YYYY-MM-DD" format="YYYY-MM-DD" placeholder="选择播种日期" />
      <el-alert v-if="futureSowing || offSeason" type="warning" :closable="false" show-icon>
        <p v-if="futureSowing">该日期将登记为计划播种。</p>
        <p v-if="offSeason">10 月至次年 2 月通常为北方露地花生非适播期，请核对当地地温和栽培条件。</p>
      </el-alert>
      <label for="field-owner">负责人</label>
      <el-input id="field-owner" v-model="values.ownerName" maxlength="50" />
      <label for="field-remark">备注</label>
      <el-input id="field-remark" v-model="values.remark" type="textarea" :rows="2" />
      <details class="agronomy-options">
        <summary>农艺参数</summary>
        <div class="dialog-form">
          <label for="field-capacity">田间持水量（%VWC）</label>
          <el-input-number id="field-capacity" v-model="values.fieldCapacityVwc" @change="manualCapacity = $event != null" :min="10" :max="60" :precision="2" :controls="false" :placeholder="String(recommended[values.soilType] ?? 30)" />
          <label for="field-cycle">品种周期（天）</label>
          <el-input-number id="field-cycle" v-model="values.varietyCycleDays" @change="manualCycle = $event != null" :min="90" :max="365" :controls="false" placeholder="125" />
          <label for="field-calibrated-stage">人工校正生育期</label>
          <el-select id="field-calibrated-stage" v-model="values.calibratedGrowthStage" @change="calibrationChanged" placeholder="未校正" clearable>
            <el-option v-for="stage in stages" :key="stage" :value="stage" />
          </el-select>
          <label v-if="values.calibratedGrowthStage" for="field-calibrated-date">校正日期</label>
          <el-date-picker v-if="values.calibratedGrowthStage" id="field-calibrated-date"
            v-model="values.calibratedStageAt" :clearable="false" type="date" value-format="YYYY-MM-DD"
            :disabled-date="disabledCalibrationDate" />
          <small v-if="values.calibratedGrowthStage">校正日期起 14 天内生效</small>
        </div>
      </details>
      <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
      <div class="dialog-actions">
        <el-button :disabled="saving" @click="emit('redraw')">{{ field ? '重绘地块边界' : '重新圈画边界' }}</el-button>
        <el-button v-if="field?.geometry" :disabled="saving" @click="emit('adjust')">微调边界顶点</el-button>
        <el-button :disabled="saving" @click="emit('update:modelValue', false)">取消</el-button>
        <el-button native-type="submit" type="primary" :loading="saving" :disabled="!values.name.trim() || (!!values.calibratedGrowthStage && (!values.calibratedStageAt || values.calibratedStageAt>today()))">保存地块</el-button>
      </div>
    </form>
  </el-dialog>
</template>
