<script setup>
import { computed, onMounted, ref } from 'vue'
import { Bell, TrendCharts } from '@element-plus/icons-vue'
import SensorMonitoring from './SensorMonitoring.vue'
import AlertCenter from './AlertCenter.vue'
import { iotSession } from '../api/iot'
import { replaceHashParams } from '../composables/hashRoute'

const props=defineProps({ fieldId:Number, fieldChoices:Array, route:String })
const emit=defineEmits(['copilot'])
onMounted(() => iotSession().catch(() => {}))
const alerts=ref(null), curves=ref(null)
function refreshAgentContext(action) {
  if (action?.actionType==='ALERT_RESOLVE') return alerts.value?.refreshAgentContext(action)
}
defineExpose({copilotPrompt:()=>curves.value?.copilotPrompt(),refreshAgentContext})
const params=computed(()=>new URLSearchParams(props.route?.split('?')[1]))
const view=computed(()=>params.value.get('view')==='alerts'||params.value.has('alertId')?'alerts':'curves')
function switchView(next) {
  if(next===view.value) return
  replaceHashParams({view:next==='alerts'?'alerts':null,alertId:null,deviceId:null,tab:null,ndvi:null})
}
</script>

<template>
  <section class="iot-workbench analytics-workbench">
    <header class="bp-page-bar">
      <div><h1>{{ view==='alerts'?'阈值告警中心':'曲线与告警' }}</h1>
        <p>{{ view==='alerts'?'查看设备异常、处置记录与告警规则。':'观察环境变化，查看告警触发前后的读数。' }}</p></div>
      <div class="iot-actions">
      <nav class="workbench-tabs" aria-label="分析视图">
        <button type="button" :aria-pressed="view==='curves'" @click="switchView('curves')"><TrendCharts />环境监测曲线</button>
        <button type="button" :aria-pressed="view==='alerts'" @click="switchView('alerts')"><Bell />阈值告警中心</button>
      </nav>
      <el-button v-if="view==='alerts'" class="bp-page-action is-primary" @click="alerts?.openRules()">规则管理</el-button>
      </div>
    </header>
    <Transition name="workbench" mode="out-in">
      <SensorMonitoring v-if="view==='curves'" ref="curves" :key="params.get('serial')" :field-id="fieldId" :field-choices="fieldChoices"
        :route="route" embedded />
      <AlertCenter v-else ref="alerts" :field-id="fieldId" embedded @copilot="emit('copilot',$event)" />
    </Transition>
  </section>
</template>
