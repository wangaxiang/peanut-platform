<script setup>
import { onBeforeUnmount, ref, watch } from 'vue'
import { init, use } from 'echarts/core'
import { BarChart, PieChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { SVGRenderer } from 'echarts/renderers'

use([BarChart, PieChart, GridComponent, TooltipComponent, SVGRenderer])

const props = defineProps({ label: String, option: Function })
const host = ref(null)
let chart
let resizeObserver
let themeObserver
const systemTheme = window.matchMedia('(prefers-color-scheme: dark)')

function draw() {
  const node = host.value
  if (!node?.clientWidth || !node.clientHeight) return
  if (!chart) chart = init(node, null, { renderer: 'svg' })
  const dark = getComputedStyle(node).colorScheme === 'dark'
  const colors = dark
    ? { ink: '#e7f7ec', muted: '#a8ccb6', line: '#355648', paper: '#152f24' }
    : { ink: '#233d31', muted: '#506b5c', line: '#dce8e0', paper: '#fff' }
  const option = props.option(colors)
  chart.setOption({
    ...option, animation: false, textStyle: { color: colors.ink },
    tooltip: { confine: true, renderMode: 'richText', backgroundColor: colors.paper,
      borderColor: colors.line, textStyle: { color: colors.ink }, ...option.tooltip },
  }, { notMerge: true })
}

function dispose() {
  resizeObserver?.disconnect()
  themeObserver?.disconnect()
  systemTheme.removeEventListener('change', draw)
  chart?.dispose()
  chart = null
}

watch(host, node => {
  dispose()
  if (!node) return
  resizeObserver = new ResizeObserver(() => chart ? chart.resize() : draw())
  resizeObserver.observe(node)
  themeObserver = new MutationObserver(draw)
  for (let parent = node.parentElement; parent; parent = parent.parentElement) {
    themeObserver.observe(parent, { attributes: true, attributeFilter: ['class'] })
  }
  const drawer = document.getElementById('copilot-drawer')
  if (drawer) themeObserver.observe(drawer, { attributes: true, attributeFilter: ['class'] })
  systemTheme.addEventListener('change', draw)
  draw()
}, { flush: 'post' })
watch(() => props.option, draw, { flush: 'post' })
onBeforeUnmount(dispose)
</script>

<template>
  <div ref="host" class="ledger-chart" role="img" :aria-label="label"></div>
</template>
