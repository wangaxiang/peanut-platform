<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Chart, LineController, LineElement, LinearScale, PointElement, Filler, Tooltip, Legend } from 'chart.js'

Chart.register(LineController, LineElement, LinearScale, PointElement, Filler, Tooltip, Legend)
const props=defineProps({
  unit: { type:String, required:true },
  series: { type:Array, required:true },
  bounds: { type:Array, required:true },
  title: String,
  band: Object,
  hint: String,
  compact: Boolean,
})
const plot=ref()
const zoom=ref(1)
let chart, drag
let previousBounds
const tick=new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'})
const colors=['#156144','#b77924','#377f66','#8766a8','#637739','#b45538','#35676a','#735b2f']

const agronomyBackground = {
  id: 'agronomy-background',
  beforeDatasetsDraw({ctx, chartArea, scales}) {
    if (!props.band || !chartArea) return
    const {left,right,top,bottom}=chartArea
    const upper=Math.max(top,scales.y.getPixelForValue(props.band.max))
    const lower=Math.min(bottom,scales.y.getPixelForValue(props.band.min))
    if (lower<=upper) return
    ctx.save()
    ctx.fillStyle='rgba(34, 139, 84, 0.14)'
    ctx.fillRect(left,upper,right-left,lower-upper)
    ctx.restore()
  },
}
function render() {
  if (!chart) return
  const reset=!previousBounds || Math.abs(previousBounds[1]-previousBounds[0]-(props.bounds[1]-props.bounds[0]))>1500
    || Math.abs(previousBounds[1]-props.bounds[1])>60000
  const datasets=props.series.map((series,index) => ({
    label:series.label, data:series.data, borderColor:colors[index%colors.length],
    backgroundColor:props.compact && index===0 ? 'rgba(21, 97, 68, 0.08)' : colors[index%colors.length],
    fill:Boolean(props.compact && index===0 && !props.band),
    borderDash:series.simulated?[6,4]:[],
    pointRadius:series.data.length<=24 ? 2.5 : 0, pointHitRadius:10, borderWidth:2.2, spanGaps:false, cubicInterpolationMode:'monotone',
  }))
  for (const { name, value } of props.series.flatMap(series=>series.thresholds).filter((t,index,all)=>
    all.findIndex(item=>item.name===t.name && item.value===t.value)===index)) {
    datasets.push({
      label:name, data:props.bounds.map(x=>({x,y:value})), borderColor:'#b54708', borderDash:[3,5],
      borderWidth:1, pointRadius:0, pointHitRadius:0, threshold:true,
    })
  }
  chart.data.datasets=datasets
  const y=chart.options.scales.y
  y.title.text=props.unit
  y.title.display=!!props.unit
  y.suggestedMin=props.band?.min
  y.suggestedMax=props.band?.max
  y.min=undefined
  y.max=undefined
  if (props.unit === '%VWC' || props.unit === '%FC') {
    const values = props.series.flatMap(series => series.data.map(point => point.y)).filter(Number.isFinite)
    const references = props.series.flatMap(series => series.thresholds)
      .filter(threshold => threshold.agronomy).map(threshold => threshold.value)
    const visible = [...values, ...references, ...(props.band ? [props.band.min,props.band.max] : [])]
    if (visible.length) {
      const { min, max } = visible.reduce(({ min, max }, value) =>
        ({ min: Math.min(min, value), max: Math.max(max, value) }), { min: Infinity, max: -Infinity })
      const padding = Math.max((max - min) * 0.18, 0.25)
      y.min = Math.max(0, min - padding)
      y.max = Math.max(max + padding, 0.5)
    }
  }
  if (reset || zoom.value<=1) {
    chart.options.scales.x.min=props.bounds[0]
    chart.options.scales.x.max=props.bounds[1]
    zoom.value=1
  }
  previousBounds=props.bounds
  chart.update('none')
}
function range(min,max) {
  const width=Math.min(max-min,props.bounds[1]-props.bounds[0])
  if (width<1000) return
  const start=Math.max(props.bounds[0],Math.min(props.bounds[1]-width,min))
  chart.options.scales.x.min=start
  chart.options.scales.x.max=start+width
  zoom.value=(props.bounds[1]-props.bounds[0])/width
  chart.update('none')
}
function adjust(factor) {
  const {min,max}=chart.scales.x
  const center=(min+max)/2
  range(center-(max-min)*factor/2,center+(max-min)*factor/2)
}
function pan(direction) {
  const {min,max}=chart.scales.x
  const shift=(max-min)*0.25*direction
  range(min+shift,max+shift)
}
function start(event) {
  if (event.pointerType!=='mouse' || event.button!==0) return
  drag=event.offsetX
}
function finish(event) {
  if (drag===undefined) return
  const end=event.offsetX
  const from=drag
  drag=undefined
  if (Math.abs(end-from)<15) return
  const axis=chart.scales.x
  range(axis.getValueForPixel(Math.min(from,end)),axis.getValueForPixel(Math.max(from,end)))
}
onMounted(()=>{
  chart=new Chart(plot.value,{
    type:'line',data:{datasets:[]},plugins:[agronomyBackground],options:{
      animation:false, responsive:true, maintainAspectRatio:false, parsing:false,
      interaction:{mode:'nearest',intersect:false},
      scales:{x:{type:'linear',grid:{color:'rgba(20,51,38,0.06)'},border:{display:false},ticks:{maxTicksLimit:7,color:'#5f786b',callback:value=>tick.format(value)}},
        y:{grid:{color:'rgba(20,51,38,0.06)'},border:{display:false},ticks:{color:'#5f786b'},title:{display:!!props.unit,text:props.unit,color:'#5f786b'}}},
      plugins:{legend:{position:'bottom',labels:{boxWidth:16,boxHeight:3,padding:14,color:'#426152',font:{size:12}}},
        tooltip:{filter:item=>!item.dataset.threshold,callbacks:{
          title:items=>items.length?tick.format(items[0].parsed.x):'',
          label:item=>item.dataset.label+'  '+new Intl.NumberFormat('zh-CN',{maximumFractionDigits:6}).format(item.parsed.y)+' '+props.unit,
        }}},
    },
  })
  render()
})
watch([()=>props.series,()=>props.bounds,()=>props.band,()=>props.unit],render)
onBeforeUnmount(()=>chart?.destroy())
</script>

<template>
  <section class="monitor-panel telemetry-chart">
    <div v-if="title||band||hint" class="chart-context">
      <h3 v-if="title">{{ title }}</h3>
      <p v-if="band" class="chart-band"><span aria-hidden="true" />{{ band.text }}</p>
      <p v-else-if="hint">{{ hint }}</p>
    </div>
    <div v-if="!compact" class="telemetry-chart-actions">
      <el-button size="small" @click="adjust(0.5)">放大</el-button>
      <el-button size="small" :disabled="zoom<=1" @click="adjust(2)">缩小</el-button>
      <el-button size="small" :disabled="zoom<=1" @click="pan(-1)">向前平移</el-button>
      <el-button size="small" :disabled="zoom<=1" @click="pan(1)">向后平移</el-button>
      <el-button size="small" :disabled="zoom<=1" @click="range(...bounds)">重置视图</el-button>
    </div>
    <div v-else-if="zoom>1" class="telemetry-chart-actions">
      <el-button size="small" @click="range(...bounds)">重置缩放</el-button>
    </div>
    <div class="telemetry-canvas">
      <canvas ref="plot" role="img" :aria-label="[title ?? '传感器历史曲线',unit,band?.text].filter(Boolean).join(' · ')" @pointerdown="start" @pointerup="finish" @pointerleave="drag=undefined" />
    </div>
  </section>
</template>

<style scoped>
.chart-context { display: flex; align-items: baseline; justify-content: space-between; gap: 8px 16px; flex-wrap: wrap; margin-bottom: 8px; }
.chart-context h3, .chart-context p { margin: 0; }
.chart-context p { font-size: 0.8125rem; color: #335b48; }
.chart-band span { display: inline-block; width: .8em; height: .65em; margin-right: .4em; background: #cfe8d9; border: 1px solid #86b99c; border-radius: 2px; }
</style>
