<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { previewAlertRule, saveAlertRule } from '../api/iot'
import { requestMessage } from '../api/patrol'

const props=defineProps({rule:Object,devices:Array,types:Array,metrics:Array,kinds:Object,severities:Object})
const emit=defineEmits(['saved','cancel'])
const draft=reactive({
  name:'',scope:'device',deviceId:null,deviceType:null,kind:'metric_threshold',metric:null,
  comparison:'lt',threshold:null,recovery:null,durationSeconds:30,cooldownSeconds:900,severity:'warning',enabled:true,
  ...props.rule,
})
const trialDevice=ref(draft.deviceId), trialValue=ref(null), trial=ref(null), busy=ref(false), error=ref('')
const numeric=computed(()=>['metric_threshold','low_battery','low_signal'].includes(draft.kind))
const needsMetric=computed(()=>['metric_threshold','sensor_stuck','data_anomaly'].includes(draft.kind))
const candidates=computed(()=>props.devices.filter(device=>draft.scope==='global'
  || (draft.scope==='device'&&device.id===draft.deviceId) || (draft.scope==='device_type'&&device.deviceType===draft.deviceType)))
const metricsForRule=computed(()=>{
  if(draft.scope!=='device'||!draft.deviceId) return props.metrics.filter(item=>item.enabled)
  const device=props.devices.find(item=>item.id===draft.deviceId)
  return device?props.metrics.filter(item=>item.enabled&&device.metricCodes.includes(item.code)):[]
})
watch(draft,()=>{trial.value=null})
watch(()=>draft.deviceId,id=>{ if(draft.scope==='device') trialDevice.value=id })

function payload() {
  return {
    name:draft.name,scope:draft.scope,deviceId:draft.scope==='device'?draft.deviceId:null,
    deviceType:draft.scope==='device_type'?draft.deviceType:null,kind:draft.kind,metric:needsMetric.value?draft.metric:null,
    comparison:draft.kind==='metric_threshold'?draft.comparison:null,
    threshold:numeric.value||draft.kind==='data_timeout'?numberOrEmpty(draft.threshold):null,
    recovery:numeric.value&&draft.comparison!=='eq'?numberOrEmpty(draft.recovery):null,
    durationSeconds:numberOrEmpty(draft.durationSeconds),cooldownSeconds:numberOrEmpty(draft.cooldownSeconds),
    severity:draft.severity,enabled:draft.enabled,
  }
}
function numberOrEmpty(value) { return value==='' || value===null ? null : Number(value) }
async function save() {
  busy.value=true
  error.value=''
  try {
    await saveAlertRule(props.rule?.id,payload())
    ElMessage.success('规则已保存')
    emit('saved')
  } catch(e) { error.value=requestMessage(e,'保存规则失败') }
  finally { busy.value=false }
}
async function preview() {
  busy.value=true
  error.value=''
  try {
    trial.value=await previewAlertRule({rule:payload(),deviceId:trialDevice.value,value:numeric.value?numberOrEmpty(trialValue.value):null})
  } catch(e) { error.value=requestMessage(e,'规则试算失败') }
  finally { busy.value=false }
}
</script>

<template>
  <form class="alert-rule-form" @submit.prevent="save">
    <div class="alert-form-grid">
      <label>规则名称<el-input v-model="draft.name" maxlength="120" required /></label>
      <label>告警级别<el-select class="botanical-select" :persistent="false" v-model="draft.severity" aria-label="告警级别"><el-option v-for="(name,key) in severities" :key="key" :value="key" :label="name" /></el-select></label>
      <label>生效范围<el-select class="botanical-select" :persistent="false" v-model="draft.scope" aria-label="生效范围"><el-option value="global" label="全部设备" /><el-option value="device_type" label="设备类型" /><el-option value="device" label="指定设备" /></el-select></label>
      <label v-if="draft.scope==='device'">指定设备<el-select class="botanical-select" :persistent="false" v-model="draft.deviceId" aria-label="指定设备" required placeholder="选择设备"><el-option :value="null" label="选择设备" /><el-option v-for="device in devices" :key="device.id" :value="device.id" :label="device.deviceName" /></el-select></label>
      <label v-if="draft.scope==='device_type'">设备类型<el-select class="botanical-select" :persistent="false" v-model="draft.deviceType" aria-label="设备类型" required placeholder="选择类型"><el-option :value="null" label="选择类型" /><el-option v-for="type in types" :key="type.code" :value="type.code" :label="type.name" /></el-select></label>
      <label>规则类型<el-select class="botanical-select" :persistent="false" v-model="draft.kind" aria-label="规则类型"><el-option v-for="(name,key) in kinds" :key="key" :value="key" :label="name" /></el-select></label>
      <label v-if="needsMetric">监测指标<el-select class="botanical-select" :persistent="false" v-model="draft.metric" aria-label="监测指标" required placeholder="选择指标"><el-option :value="null" label="选择指标" /><el-option v-for="item in metricsForRule" :key="item.code" :value="item.code" :label="item.displayName + ' · ' + item.canonicalUnit" /></el-select></label>
      <label v-if="draft.kind==='metric_threshold'">比较条件<el-select class="botanical-select" :persistent="false" v-model="draft.comparison" aria-label="比较条件"><el-option value="lt" label="低于" /><el-option value="lte" label="低于或等于" /><el-option value="gt" label="高于" /><el-option value="gte" label="高于或等于" /><el-option value="eq" label="等于" /></el-select></label>
      <label v-if="numeric">触发阈值<el-input v-model="draft.threshold" type="number" step="any" required /></label>
      <label v-if="numeric&&draft.comparison!=='eq'">恢复阈值（可选）<el-input v-model="draft.recovery" type="number" step="any" /></label>
      <label v-if="draft.kind==='data_timeout'">超时秒数（可选）<el-input v-model="draft.threshold" type="number" min="1" max="604800" placeholder="使用设备默认值" /></label>
      <label>持续秒数<el-input v-model="draft.durationSeconds" type="number" min="0" max="604800" required /></label>
      <label>冷却秒数<el-input v-model="draft.cooldownSeconds" type="number" min="0" max="604800" required /></label>
      <label class="alert-check"><input v-model="draft.enabled" type="checkbox">保存后启用</label>
    </div>
    <fieldset class="alert-trial">
      <legend>规则试算</legend>
      <div class="alert-form-grid">
        <label>试算设备<el-select class="botanical-select" :persistent="false" v-model="trialDevice" aria-label="试算设备" placeholder="选择设备"><el-option :value="null" label="选择设备" /><el-option v-for="device in candidates" :key="device.id" :value="device.id" :label="device.deviceName" /></el-select></label>
        <label v-if="numeric">试算值（可选）<el-input v-model="trialValue" type="number" step="any" placeholder="使用最新设备读数" /></label>
      </div>
      <el-button native-type="button" :disabled="busy||!trialDevice||!draft.name.trim()" @click="preview">运行试算</el-button>
      <p v-if="trial" role="status">{{ trial.breached?'满足触发条件':'当前条件未触发' }} · {{ trial.explanation }}<template v-if="trial.durationSeconds"> · 持续 {{ trial.durationSeconds }} 秒</template></p>
    </fieldset>
    <p v-if="error" class="monitor-error" role="alert">{{ error }}</p>
    <div class="alert-actions">
      <el-button native-type="button" @click="emit('cancel')">取消</el-button>
      <el-button type="primary" native-type="submit" :loading="busy">保存规则</el-button>
    </div>
  </form>
</template>
