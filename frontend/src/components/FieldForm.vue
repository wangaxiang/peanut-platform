<script setup>
import { reactive, ref, watch } from 'vue'

const props = defineProps({
  modelValue: Boolean,
  field: Object,
  saving: Boolean,
  error: String,
  preserveValues: Boolean,
})
const emit = defineEmits(['update:modelValue', 'submit', 'redraw'])
const soils = ['沙壤土', '壤土', '黏壤土', '砂土']
const stages = ['苗期', '花针期', '结荚期', '饱果期', '收获期']
const recommended = {'沙壤土':24,'壤土':30,'黏壤土':36,'砂土':18}
const manualCapacity = ref(false)
const values = reactive({ name: '', soilType: '', variety: '', sowDate: '', ownerName: '', remark: '', fieldCapacityVwc: null,
  varietyCycleDays: '', calibratedGrowthStage: '', calibratedStageAt: '' })

watch(() => props.modelValue, open => {
  if (!open || props.preserveValues) return
  const field=props.field
  manualCapacity.value = field?.fieldCapacityVwc != null
    && ![30, recommended[field.soilType]].includes(Number(field.fieldCapacityVwc))
  for (const key of Object.keys(values)) {
    const numeric = key === 'fieldCapacityVwc' || key === 'varietyCycleDays'
    values[key] = props.field?.[key] ?? (numeric ? null : '')
  }
})

function soilChanged(soil) {
  if (!manualCapacity.value && recommended[soil] !== undefined) values.fieldCapacityVwc = recommended[soil]
}

function submit() {
  if (!values.name.trim() || (values.calibratedGrowthStage && !values.calibratedStageAt)) return
  emit('submit', {
    name: values.name.trim(),
    soilType: values.soilType || null,
    variety: values.variety.trim() || null,
    sowDate: values.sowDate || null,
    ownerName: values.ownerName.trim() || null,
    remark: values.remark.trim() || null,
    fieldCapacityVwc: values.fieldCapacityVwc ?? null,
    varietyCycleDays: values.varietyCycleDays ?? null,
    calibratedGrowthStage: values.calibratedGrowthStage,
    calibratedStageAt: values.calibratedGrowthStage ? values.calibratedStageAt : null,
  })
}
</script>

<template>
  <el-dialog :model-value="modelValue" :title="field ? '编辑地块' : '登记地块'"
    width="min(480px, calc(100vw - 32px))" :close-on-click-modal="false"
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
      <el-input id="field-variety" v-model="values.variety" maxlength="100" placeholder="例如：花育 25 号" />
      <label for="field-sow-date">播种日期</label>
      <el-date-picker id="field-sow-date" v-model="values.sowDate" type="date" editable clearable
        value-format="YYYY-MM-DD" format="YYYY-MM-DD" placeholder="选择播种日期" />
      <label for="field-owner">负责人</label>
      <el-input id="field-owner" v-model="values.ownerName" maxlength="50" />
      <label for="field-remark">备注</label>
      <el-input id="field-remark" v-model="values.remark" type="textarea" :rows="2" />
      <details class="agronomy-options">
        <summary>农艺参数</summary>
        <div class="dialog-form">
          <label for="field-capacity">田间持水量（%VWC）</label>
          <el-input-number id="field-capacity" v-model="values.fieldCapacityVwc" @change="manualCapacity = true" :min="10" :max="60" :precision="2" :controls="false" placeholder="30.00" />
          <label for="field-cycle">品种周期（天）</label>
          <el-input-number id="field-cycle" v-model="values.varietyCycleDays" :min="90" :max="365" :controls="false" placeholder="125" />
          <label for="field-calibrated-stage">人工校正生育期</label>
          <el-select id="field-calibrated-stage" v-model="values.calibratedGrowthStage" placeholder="未校正" clearable>
            <el-option v-for="stage in stages" :key="stage" :value="stage" />
          </el-select>
          <label v-if="values.calibratedGrowthStage" for="field-calibrated-date">校正日期</label>
          <el-date-picker v-if="values.calibratedGrowthStage" id="field-calibrated-date"
            v-model="values.calibratedStageAt" type="date" value-format="YYYY-MM-DD" />
        </div>
      </details>
      <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
      <div class="dialog-actions">
        <el-button :disabled="saving" @click="emit('redraw')">重画边界</el-button>
        <el-button :disabled="saving" @click="emit('update:modelValue', false)">取消</el-button>
        <el-button native-type="submit" type="primary" :loading="saving" :disabled="!values.name.trim() || (!!values.calibratedGrowthStage && !values.calibratedStageAt)">保存地块</el-button>
      </div>
    </form>
  </el-dialog>
</template>
