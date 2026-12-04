<script setup>
import { onMounted, ref } from 'vue'
import { Bell, TrendCharts } from '@element-plus/icons-vue'
import SensorMonitoring from './SensorMonitoring.vue'
import AlertCenter from './AlertCenter.vue'
import { iotSession } from '../api/iot'

defineProps({ fieldId:Number, fieldChoices:Array })
onMounted(() => iotSession().catch(() => {}))
const alerts=ref(null)
const view=ref(new URLSearchParams(location.hash.split('?')[1]).get('view')==='alerts'?'alerts':'curves')
</script>

<template>
  <section class="iot-workbench analytics-workbench">
    <header class="workbench-hero">
      <div><h1>{{ view==='alerts'?'阈值告警中心':'曲线与告警' }}</h1>
        <p>{{ view==='alerts'?'查看设备异常、处置记录与告警规则。':'观察环境变化，查看告警触发前后的读数。' }}</p></div>
      <div class="iot-actions">
      <nav class="workbench-tabs" aria-label="分析视图">
        <button type="button" :aria-pressed="view==='curves'" @click="view='curves'"><TrendCharts />环境监测曲线</button>
        <button type="button" :aria-pressed="view==='alerts'" @click="view='alerts'"><Bell />阈值告警中心</button>
      </nav>
      <el-button v-if="view==='alerts'" @click="alerts?.openRules()">规则管理</el-button>
      </div>
    </header>
    <Transition name="workbench" mode="out-in">
      <SensorMonitoring v-if="view==='curves'" :field-id="fieldId" :field-choices="fieldChoices" embedded />
      <AlertCenter v-else ref="alerts" :field-id="fieldId" embedded />
    </Transition>
  </section>
</template>
