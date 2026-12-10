<script setup>
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { createEvent } from '../api/fields'
import { requestMessage } from '../api/patrol'
import FarmEventForm from './FarmEventForm.vue'

const props=defineProps({fieldId:Number,fieldName:String,areaMu:Number,defaults:Object,appendTo:String})
const open=defineModel({type:Boolean,default:false})
const emit=defineEmits(['saved'])
const saving=ref(false),error=ref('')
async function save(values) {
  if(saving.value||!props.fieldId) return
  const fieldId=props.fieldId
  saving.value=true
  error.value=''
  try {
    await createEvent(fieldId,values)
    open.value=false
    ElMessage.success('已记入地块农事')
    window.dispatchEvent(new CustomEvent('peanut:farm-event-saved',{detail:{fieldId,eventType:values.eventType}}))
    emit('saved',fieldId)
  } catch(cause) { error.value=requestMessage(cause,'保存农事记录失败') }
  finally { saving.value=false }
}
</script>

<template>
  <FarmEventForm v-model="open" :area-mu="areaMu" :defaults="defaults" :saving="saving" :append-to="appendTo"
    :error="error" @submit="save" @update:model-value="error=''">
    <p v-if="fieldName" class="monitor-muted">关联地块 {{ fieldName }}</p>
  </FarmEventForm>
</template>
