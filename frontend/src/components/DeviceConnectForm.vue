<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { Aim, Box, Cloudy, Odometer, Monitor, ArrowRight } from '@element-plus/icons-vue'
import { ElCheckbox } from 'element-plus'
import DeviceCoordinatePicker from './DeviceCoordinatePicker.vue'
import PatrolFieldSelect from './PatrolFieldSelect.vue'
import { createDevice } from '../api/devices'
import { getDeviceTypes, getMetricDefinitions } from '../api/iot'
import { requestMessage } from '../api/patrol'

const props=defineProps({modelValue:Boolean,fieldId:Number})
const emit=defineEmits(['update:modelValue','saved'])
const form=reactive({deviceType:'',deviceName:'',deviceSn:'',fieldId:undefined,metricCodes:[]})
const types=ref([]), metrics=ref([]), error=ref(''), busy=ref(false)
const icons={soil:Odometer,weather:Cloudy,aircraft:Aim,dock:Box}
const type=computed(()=>types.value.find(row=>row.code===form.deviceType))
const requiredField=computed(()=>form.deviceType==='sensor'||type.value?.capabilitySchema?.fieldRequired)
const visible=computed(()=>metrics.value.filter(metric=>metric.enabled))
watch(()=>props.modelValue,async open=>{
  if(!open) return
  Object.assign(form,{deviceType:'',deviceName:'',deviceSn:'',fieldId:props.fieldId,longitude:null,latitude:null,installLocation:'',installedAt:new Date(),metricCodes:[]})
  error.value=''
  try {
    const [available,definitions]=await Promise.all([getDeviceTypes(),getMetricDefinitions()])
    types.value=available.filter(row=>row.enabled)
    metrics.value=definitions
    choose(types.value.find(row=>row.code==='soil_multi_sensor')??types.value[0])
  } catch(cause) { error.value=requestMessage(cause,'读取设备类型失败') }
})
function choose(row) {
  if(!row) return
  form.deviceType=row.code
  form.metricCodes=(row.capabilitySchema?.metrics??[]).filter(code=>visible.value.some(metric=>metric.code===code))
}
async function save() {
  error.value=''
  if(!form.deviceName.trim()||!/^[A-Za-z0-9_-]{1,64}$/.test(form.deviceSn.trim())||!type.value
    ||(requiredField.value&&!form.fieldId)) {
    error.value='请核对设备类型、名称、序列号和地块。序列号可使用字母、数字、短横线或下划线。'
    return
  }
  busy.value=true
  try {
    const device=await createDevice({...form,deviceName:form.deviceName.trim(),deviceSn:form.deviceSn.trim(),
      accessMode:'real',protocol:'mqtt',sampleIntervalSeconds:type.value.defaultSampleIntervalSeconds})
    emit('update:modelValue',false)
    emit('saved',device)
  } catch(cause) { error.value=requestMessage(cause,'设备登记失败') }
  finally { busy.value=false }
}
</script>

<template>
  <el-dialog :model-value="modelValue" title="接入真实设备" width="min(760px,94vw)" top="5vh"
    :close-on-click-modal="false" @update:model-value="emit('update:modelValue',$event)">
    <div class="workbench-tabs wizard-progress"><span>01 登记设备</span><ArrowRight /><span>02 配置 MQTT</span></div>
    <form class="dialog-form" @submit.prevent="save">
      <div class="type-card-grid" aria-label="选择设备类型">
        <button v-for="row in types" :key="row.code" type="button" :aria-pressed="form.deviceType===row.code" @click="choose(row)">
          <component :is="icons[row.category]??Monitor" />{{ row.name }}
        </button>
      </div>
      <div class="form-pair">
        <div><label for="connect-name">设备名称</label><el-input id="connect-name" v-model="form.deviceName" maxlength="100" /></div>
        <div><label for="connect-sn">设备序列号 SN</label><el-input id="connect-sn" v-model="form.deviceSn" maxlength="64" /></div>
      </div>
      <PatrolFieldSelect v-model="form.fieldId" label="归属地块" />
      <div class="form-pair">
        <div><label for="connect-location">安装位置</label><el-input id="connect-location" v-model="form.installLocation" maxlength="200" /></div>
        <div><label for="connect-installed">安装时间</label><el-date-picker id="connect-installed" v-model="form.installedAt" type="datetime" /></div>
      </div>
      <DeviceCoordinatePicker v-if="form.fieldId" :field-id="form.fieldId" auto-center v-model:longitude="form.longitude" v-model:latitude="form.latitude" />
      <details class="iot-disclosure">
        <summary>指标能力 · 已选择 {{ form.metricCodes.length }} 项</summary>
        <div class="connection-metrics">
          <ElCheckbox v-for="metric in visible" :key="metric.code" :model-value="form.metricCodes.includes(metric.code)"
            @change="checked=>{form.metricCodes=checked?[...form.metricCodes,metric.code]:form.metricCodes.filter(code=>code!==metric.code)}">
            {{ metric.displayName }}
          </ElCheckbox>
        </div>
      </details>
      <p v-if="error" class="monitor-error" role="alert">{{ error }}</p>
      <div class="dialog-actions"><el-button native-type="submit" type="primary" :loading="busy">登记并配置连接</el-button></div>
    </form>
  </el-dialog>
</template>
