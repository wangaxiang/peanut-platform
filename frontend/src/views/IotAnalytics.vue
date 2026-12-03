<script setup>
import { onMounted, ref } from 'vue'
import { Bell, TrendCharts } from '@element-plus/icons-vue'
import SensorMonitoring from './SensorMonitoring.vue'
import AlertCenter from './AlertCenter.vue'
import { iotSession } from '../api/iot'

defineProps({ fieldId:Number, fieldChoices:Array })
onMounted(() => iotSession().catch(() => {}))
const view=ref(new URLSearchParams(location.hash.split('?')[1]).get('view')==='alerts'?'alerts':'curves')
</script>

<template>
  <section class="iot-workbench analytics-workbench">
    <header class="workbench-hero">
      <div><h1>曲线与告警</h1><p>观察环境变化，查看告警触发前后的读数。</p></div>
      <nav class="workbench-tabs" aria-label="分析视图">
        <button type="button" :aria-pressed="view==='curves'" @click="view='curves'"><TrendCharts />环境监测曲线</button>
        <button type="button" :aria-pressed="view==='alerts'" @click="view='alerts'"><Bell />阈值告警中心</button>
      </nav>
    </header>
    <Transition name="workbench" mode="out-in">
      <SensorMonitoring v-if="view==='curves'" :field-id="fieldId" :field-choices="fieldChoices" embedded />
      <AlertCenter v-else :field-id="fieldId" />
    </Transition>
  </section>
</template>
