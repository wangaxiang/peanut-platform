<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElRadioButton, ElRadioGroup } from 'element-plus'
import { shanghaiDate } from '../api/agronomy'

const props = defineProps({ modelValue: Boolean, event: Object, defaults: Object, saving: Boolean,
  error: String, fixedType: String, areaMu: Number, appendTo:{type:String,default:'body'} })
const emit = defineEmits(['update:modelValue', 'submit'])
const types = [
  { value: 'sow', label: '播种', unit: 'kg' },
  { value: 'fertilize', label: '施肥', unit: 'kg' },
  { value: 'spray', label: '打药', unit: 'L' },
  { value: 'harvest', label: '收获', unit: 'kg' },
  { value: 'irrigate', label: '灌溉', unit: 'm³' },
  { value: 'inspect', label: '巡检', unit: '' },
  { value: 'clearing', label: '清棵蹲苗', unit: '亩' },
  { value: 'drain', label: '清沟排涝', unit: '米' },
  { value: 'growth_control', label: '化控防旺长', unit: 'L' },
  { value: 'foliar_calcium', label: '追钙与叶面肥', unit: 'L' },
  { value: 'mulch_weed', label: '起垄除草覆膜', unit: '亩' },
  { value: 'drying', label: '晾晒归仓', unit: 'kg' },
]
const values = reactive({ eventType: '', eventDate: '', amount: null, unit: '', operator: '', remark: '' })
const mode = ref('total')
const convertedTotal = ref(null)
const hasArea = computed(() => Number.isFinite(props.areaMu) && props.areaMu > 0)
const hasAmount = computed(() => values.amount !== undefined && values.amount !== null)
const roundAmount = value => Math.round((value+Math.abs(value)*Number.EPSILON)*100)/100
const totalAmount = computed(() => convertedTotal.value ?? (hasAmount.value
  ? roundAmount(mode.value==='rate' ? values.amount*props.areaMu : values.amount) : null))
const displayedMode = computed({get:()=>mode.value,set:changeMode})
const amountError = computed(() => hasAmount.value && (!Number.isFinite(totalAmount.value) || totalAmount.value<=0 || totalAmount.value>99999999.99))
const unitError = computed(() => hasAmount.value && !values.unit.trim())
watch(() => props.modelValue, open => {
  if (!open) return
  mode.value='total'
  convertedTotal.value=null
  Object.assign(values, { eventType: '', eventDate: shanghaiDate(), amount: null, unit: '', operator: '', remark: '' })
  const initial = props.event ?? props.defaults
  if (initial) {
    for (const key of Object.keys(values)) {
      if (initial[key] != null) values[key] = initial[key]
    }
    if (initial.eventType && initial.unit == null) selectType(initial.eventType)
  }
}, {immediate:true})

function selectType(type) {
  values.unit = types.find(item => item.value === type)?.unit ?? ''
}

function changeMode(next) {
  if (next===mode.value || !hasArea.value) return
  if (hasAmount.value) {
    convertedTotal.value=totalAmount.value
    values.amount=next==='rate'?roundAmount(convertedTotal.value/props.areaMu):convertedTotal.value
  }
  mode.value=next
}

function updateAmount(value) {
  values.amount=value
  convertedTotal.value=null
}

function submit() {
  if (!values.eventType || !values.eventDate || amountError.value || unitError.value) return
  emit('submit', {
    eventType: values.eventType,
    eventDate: values.eventDate,
    amount: totalAmount.value,
    unit: hasAmount.value ? values.unit.trim() : null,
    operator: values.operator.trim() || null,
    remark: values.remark.trim() || null,
  })
}
</script>

<template>
  <el-dialog :model-value="modelValue" :title="fixedType === 'spray' ? '记录打药农事' : event ? '编辑农事' : '记录农事'" width="min(600px, calc(100vw - 32px))" align-center
    :class="{ 'pest-spray-dialog': fixedType === 'spray' }"
    :close-on-click-modal="false" :show-close="!saving" :close-on-press-escape="!saving"
    :append-to-body="!appendTo || appendTo === 'body'" :append-to="appendTo && appendTo !== 'body' ? appendTo : undefined"
    @update:model-value="emit('update:modelValue', $event)">
    <form class="dialog-form" @submit.prevent="submit">
      <label for="event-type">事件类型 <span class="required">*</span></label>
      <el-select id="event-type" v-model="values.eventType" placeholder="选择事件类型" :disabled="!!fixedType" @change="selectType">
        <el-option v-for="type in types" :key="type.value" :label="type.label" :value="type.value" />
      </el-select>
      <label for="event-date">农事日期 <span class="required">*</span></label>
      <el-date-picker id="event-date" v-model="values.eventDate" type="date" value-format="YYYY-MM-DD"
        format="YYYY-MM-DD" placeholder="选择日期" />
      <div v-if="hasArea" class="event-quantity">
        <small>地块面积 {{ areaMu }} 亩</small>
        <el-radio-group v-model="displayedMode" aria-label="用量填写方式">
          <el-radio-button value="total">总用量</el-radio-button>
          <el-radio-button value="rate">亩用量</el-radio-button>
        </el-radio-group>
      </div>
      <div class="form-pair">
        <div>
          <label for="event-amount">用量</label>
          <el-input-number id="event-amount" :model-value="values.amount" @update:model-value="updateAmount" :min="0" :max="99999999.99"
            :precision="2" :step="0.01" :controls="false" placeholder="输入数值" />
          <small v-if="amountError" class="event-quantity-error" role="alert">折算总用量须在 0.01 至 99999999.99 之间</small>
        </div>
        <div>
          <label for="event-unit">单位</label>
          <el-input id="event-unit" v-model="values.unit" maxlength="20" placeholder="例如：kg" />
          <small v-if="unitError" class="event-quantity-error" role="alert">请填写用量单位</small>
        </div>
      </div>
      <small v-if="hasArea && hasAmount && !amountError">
        {{ mode==='rate' ? `折算总用量 ${totalAmount} ${values.unit}` : `折算亩用量 ${roundAmount(totalAmount/areaMu)} ${values.unit}/亩` }}
      </small>
      <label for="event-operator">操作人</label>
      <el-input id="event-operator" v-model="values.operator" maxlength="50" />
      <label for="event-remark">备注</label>
      <el-input id="event-remark" v-model="values.remark" type="textarea" :rows="2" />
      <slot />
      <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
      <div class="dialog-actions">
        <el-button :disabled="saving" @click="emit('update:modelValue', false)">取消</el-button>
        <el-button native-type="submit" type="primary" :loading="saving"
          :disabled="!values.eventType || !values.eventDate || amountError || unitError">保存记录</el-button>
      </div>
    </form>
  </el-dialog>
</template>

<style scoped>
.event-quantity { display:flex; flex-wrap:wrap; gap:8px; align-items:center; }
.event-quantity-error { display:block; margin-top:4px; color:#b42318; }
</style>
