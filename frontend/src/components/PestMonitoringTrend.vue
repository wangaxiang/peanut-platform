<script setup>
import { ref, watch, onBeforeUnmount } from 'vue'
import { init, use } from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { SVGRenderer } from 'echarts/renderers'

use([LineChart, GridComponent, LegendComponent, TooltipComponent, SVGRenderer])
const props = defineProps({ trend: Object })
const area = ref(null)
let chart
let observer
function disposeChart() {
  observer?.disconnect()
  observer = null
  chart?.dispose()
  chart = null
}
watch([area, () => props.trend], ([node, trend]) => {
  if (!node || (chart && chart.getDom() !== node)) disposeChart()
  if (!node || !trend?.dailySeries?.length) return
  if (!chart) {
    chart = init(node, null, { renderer: 'svg' })
    observer = new ResizeObserver(() => chart?.resize())
    observer.observe(node)
  }
  const days = trend.dailySeries
  chart.setOption({
    animation: false, color: ['#156144', '#d97706'], grid: { left: 34, right: 14, top: 42, bottom: 34 },
    legend: { top: 3, textStyle: { color: '#365d4e' } }, tooltip: { trigger: 'axis', confine: true },
    xAxis: { type: 'category', boundaryGap: false, data: days.map(day => day.date.slice(5)) },
    yAxis: { type: 'value', minInterval: 1, splitLine: { lineStyle: { color: '#e9eee9' } } },
    series: [['病害', 'diseaseCount'], ['虫害', 'insectCount']].map(([name, key]) => ({
      name, type: 'line', smooth: .2, data: days.map(day => day[key]), areaStyle: { opacity: .09 },
    })),
  })
}, { flush: 'post' })
onBeforeUnmount(disposeChart)
</script>

<template>
  <section class="pest-trend">
    <h2>近 14 天动态监测趋势图</h2>
    <p v-if="trend?.includesSimulated" class="pest-muted">检出趋势与早预警包含演示记录</p>
    <div v-if="trend?.outbreakWarning?.active" class="pest-warning pest-outbreak" role="status">
      <strong>爆发趋势早预警</strong>
      <p>近 3 日 {{ trend.outbreakWarning.recentCount }} 条
        <template v-if="trend.outbreakWarning.increasePct != null"> · 增长 {{ trend.outbreakWarning.increasePct }}%</template>
        <template v-else> · 前段暂无检出</template>
        <template v-if="trend.dominantPest"> · 主导 {{ trend.dominantPest }}</template>
      </p>
      <p>优先复查近期检出地块及相邻田垄，记录新增病斑和虫口变化。</p>
    </div>
    <div v-if="trend?.dailySeries?.length" ref="area" class="pest-trend-chart" role="img" aria-label="近 14 天病害和虫害记录数折线图"></div>
    <p v-else class="pest-muted">暂无监测趋势数据</p>
  </section>
</template>
