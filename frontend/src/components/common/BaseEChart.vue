<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { init, use } from 'echarts/core'
import { BarChart, PieChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { SVGRenderer } from 'echarts/renderers'

use([BarChart, PieChart, GridComponent, TooltipComponent, LegendComponent, SVGRenderer])

const props = defineProps({ label: String, option: { type: Function, required: true } })
const emit = defineEmits(['chart-click'])
const host = ref(null)
let chart, resizeObserver, themeObserver, systemTheme, dark

function draw() {
  const node = host.value
  if (!node?.clientWidth || !node.clientHeight) return
  if (!chart) {
    chart = init(node, null, { renderer: 'svg' })
    chart.on('click', params => emit('chart-click', params))
  }
  dark = getComputedStyle(node).colorScheme === 'dark'
  const colors = dark
    ? { ink: '#e7f7ec', muted: '#a8ccb6', line: '#355648', paper: '#152f24', green: '#71bb94', amber: '#be9254' }
    : { ink: '#233d31', muted: '#506b5c', line: '#dce8e0', paper: '#fff', green: '#1f7a53', amber: '#d8b77d' }
  const { tooltip, ...option } = props.option(colors)
  chart.setOption({
    ...option, animation: false, textStyle: { color: colors.ink, ...option.textStyle },
    tooltip: { confine: true, renderMode: 'richText', backgroundColor: colors.paper,
      borderColor: colors.line, textStyle: { color: colors.ink }, ...tooltip },
  }, { notMerge: true })
}

function updateTheme() {
  if ((getComputedStyle(host.value).colorScheme === 'dark') !== dark) draw()
}

onMounted(() => {
  const node = host.value
  resizeObserver = new ResizeObserver(() => chart ? chart.resize() : draw())
  resizeObserver.observe(node)
  themeObserver = new MutationObserver(updateTheme)
  for (let parent = node; parent; parent = parent.parentElement) {
    themeObserver.observe(parent, { attributes: true, attributeFilter: ['class'] })
  }
  const drawer = document.getElementById('copilot-drawer')
  if (drawer) themeObserver.observe(drawer, { attributes: true, attributeFilter: ['class'] })
  systemTheme = window.matchMedia('(prefers-color-scheme: dark)')
  systemTheme.addEventListener('change', updateTheme)
  draw()
})
watch(() => props.option, draw, { flush: 'post' })
onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  themeObserver?.disconnect()
  systemTheme?.removeEventListener('change', updateTheme)
  chart?.dispose()
})
</script>

<template>
  <div ref="host" class="bp-echart" role="img" :aria-label="label"></div>
</template>

<style scoped>
.bp-echart { min-width:0; min-height:160px; }
.bp-echart :deep(svg) { width:100% !important; height:100% !important; }
</style>
