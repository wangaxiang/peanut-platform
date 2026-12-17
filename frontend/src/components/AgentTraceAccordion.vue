<script setup>
import { computed, ref } from 'vue'
import { getCitation } from '../api/knowledge'

const props = defineProps({ trace:Object, sources:Array, comparison:Object, timings:Array })
const steps = computed(() => props.trace?.toolSteps ?? [])
const papers = computed(() => props.sources?.length ? props.sources : props.trace?.ragPassages ?? [])
const options = computed(() => {
  const data = props.comparison
  if (!data?.whatIf) return []
  if (data.options?.length) return data.options
  return [data.whatIf.observe, data.whatIf.recommended].filter(Boolean)
})
const originals = ref({})
const keyOf = item => item.chunkId ?? item.id
async function read(item, event) {
  const key = keyOf(item)
  if (!event.target.open || !key || originals.value[key]) return
  originals.value[key] = { loading:true }
  try { originals.value[key] = await getCitation(key) }
  catch { originals.value[key] = { error:true } }
}
const clean = msg => msg?.replace(/^正在|…+$/g,'')
const elapsed = computed(() => {
  const intervals = [...(props.timings ?? [])]
  return steps.value.map(step => {
    const index = intervals.findIndex(t => t.message === step.message)
    const timing = index >= 0 ? intervals.splice(index,1)[0] : null
    if (Number.isFinite(step.durationMs)) return step.durationMs + ' ms'
    return timing ? (timing.ms ? '约 ' + timing.ms + ' ms' : '约 1 ms 内') : ''
  })
})
function number(value) {
  return Number.isFinite(value) ? value.toLocaleString('zh-CN',{maximumFractionDigits:2}) : '—'
}
</script>

<template>
  <details v-if="steps.length || papers.length || options.length" class="basis">
    <summary>查看数据与测算依据 <span aria-hidden="true">▾</span></summary>
    <section v-if="steps.length">
      <h4>本轮工具调用</h4>
      <ol>
        <li v-for="(step,i) in steps" :key="i">
          <div>{{ clean(step.message) || step.name }}<b v-if="step.status && step.status !== 'ok'"> · 未完成</b>
            <code v-if="step.message">{{ step.name }}</code>
          </div>
          <time>{{ elapsed[i] }}</time>
        </li>
      </ol>
      <small v-if="elapsed.some(t=>t.startsWith('约'))">估时按前端收到进度的间隔计算，包含等待模型和网络传输的时间。</small>
    </section>
    <section v-if="papers.length">
      <h4>引用的农技资料</h4>
      <details class="paper" v-for="(item,i) in papers" :key="keyOf(item) ?? i" @toggle="read(item,$event)">
        <summary>{{ i+1 }}. {{ item.sourceTitle || item.title || '花生农技资料' }} · 查看原文</summary>
        <p v-if="originals[keyOf(item)]?.loading">正在读取原文…</p>
        <p v-else>{{ originals[keyOf(item)]?.content || item.content || '原文暂时无法读取。' }}</p>
        <a v-if="originals[keyOf(item)]?.documentId" :href="'#/knowledge/chunks?documentId='+originals[keyOf(item)].documentId"
          target="_blank" rel="noopener">在知识库打开整篇文档</a>
      </details>
    </section>
    <section v-if="options.length">
      <h4>观察与干预对比 · 每亩估算</h4>
      <div class="table-wrap">
        <table>
          <thead><tr><th>方案</th><th>产量<br>公斤</th><th>投入<br>元</th><th>少损失<br>元</th><th>净回报<br>元</th></tr></thead>
          <tbody>
            <tr v-for="(o,i) in options" :key="i" :class="{ chosen:o.recommended }">
              <th>{{ o.label }}<small v-if="o.feasible===false">暂不适用</small><small v-else-if="o.withinBudget===false">超预算</small></th>
              <td>{{ number(o.yieldKgPerMu) }}</td><td>{{ number(o.costYuanPerMu) }}</td>
              <td>{{ number(o.savedYuanPerMu) }}</td>
              <td>{{ o.savedYuanPerMu == null || o.costYuanPerMu == null ? '—' : number(o.savedYuanPerMu-o.costYuanPerMu) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <small>净回报按相对继续观察少损失的金额减去投入估算。{{ comparison.whatIf.calculationBasis }}</small>
    </section>
  </details>
</template>

<style scoped>
.basis { min-width:0; color:#596e63; font-size:13px; line-height:1.6; overflow-wrap:anywhere }
summary { cursor:pointer; padding:7px 3px }
.basis > summary { list-style:none; width:fit-content }
.basis > summary::-webkit-details-marker { display:none }
span { display:inline-block }
.basis[open] > summary span { transform:rotate(180deg) }
section { background:#fff; border:1px solid #dce8df; border-radius:14px; padding:14px; margin-bottom:8px; color:#294c3a }
h4,ol { margin:0; padding:0 }
h4 { font-size:14px; margin-bottom:8px }
ol { counter-reset:tasks }
li { display:flex; align-items:baseline; gap:8px; padding:5px 0; counter-increment:tasks }
li::before { content:counter(tasks); color:#37825c }
time { margin-left:auto; white-space:nowrap }
code,small { display:block; font-size:12px; opacity:.85 }
.paper { padding:4px 10px; background:#edf6f0; border-radius:8px; margin-top:6px }
p { white-space:pre-wrap; max-height:35vh; overflow:auto }
a { color:inherit }
.table-wrap { overflow:auto; margin-bottom:10px }
table { width:100%; border-collapse:collapse; text-align:right; font-variant-numeric:tabular-nums }
th,td { padding:7px 4px; border-bottom:1px solid #8fac9c44; white-space:nowrap }
th:first-child { text-align:left; white-space:normal; min-width:72px }
.chosen { background:#dff4e7; color:#115339 }
.is-dark .basis { color:#bdcebf }
.is-dark section,.is-dark .paper { background:#183929; color:#dceee1; border-color:#426452 }
</style>
