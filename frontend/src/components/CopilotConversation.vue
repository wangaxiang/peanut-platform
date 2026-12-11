<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { ArrowRight, ChatDotRound, Location, Position } from '@element-plus/icons-vue'
import { getFieldSummary } from '../api/fields'
import { getAgronomyRadar } from '../api/agronomyRadar'
import { useScenarioStore } from '../stores/scenario'
import AnswerContent from './AnswerContent.vue'
import { stageQuestions, useKnowledgeConversation } from '../composables/useKnowledgeConversation'

const props = defineProps({ field: Object, route: String, draft: Object, pagePrompt: String, open: Boolean })
const scenarios = useScenarioStore()
const radarQuestion = '解读当前花生农艺雷达（黄曲霉、控旺与收获窗口）并给出本周操作优先级'
const timeline = ref(null)
const questionInput = ref(null)
const {question,turns,pending,send,continueAnswer,stop,reset,retry,keyboardSend}=useKnowledgeConversation(()=>props.field?.id??null,timeline)
const routePrompts = {
  '#/fields': ['根据近期天气和墒情，这块田接下来应优先做什么？','如何检查当前地块播种和出苗情况？'],
  '#/patrol/overview': [['分析当前监测总览','请结合当前地块的监测读数和告警，给出优先巡查建议，并区分模拟与实测数据。'],'如何区分异常读数和真实农情变化？'],
  '#/patrol/devices': ['土壤墒情传感器安装在什么位置更有代表性？','如何现场复核土壤温湿度探头的读数？'],
  '#/patrol/analytics': [['解读当前环境变化','请结合当前地块的环境监测数据解读墒情和地温趋势，说明是否需要现场复核。'],'如何排查持续低墒情告警？'],
  alerts: ['梳理当前告警的处置优先级','哪些告警应到田间复核？'],
  '#/patrol/missions': ['如何结合历史航次的 NDVI 变化安排地面巡查？','雨后或大风时如何判断是否适合无人机巡田？'],
  '#/pest': ['叶斑病与锈病在田间初期症状上如何快速区分？','花针至结荚期连阴雨后如何安全混配杀菌剂？'],
  '#/operations': [['审核当前处方方案','请列出审核花生变量处方所需的用量、气象与农艺信息，对缺失资料提示现场核实。'],'下发前需要核对哪些安全条件？'],
  irrigation: [['分析当前墒情与滴灌建议','请结合当前地块的生育期、土壤相对含水量与近期天气，给出花生滴灌时机、灌水时长与水肥配比建议。'],'水肥同施时如何控制肥液浓度避免烧根？'],
  '#/knowledge': ['花针期补钙有哪些文献依据？','如何比较不同资料里的花生灌溉建议？'],
  '#/knowledge/chunks': ['有哪些权威资料可用于核对花生水肥管理建议？','如何判断一份农技资料是否适用于当前地块？'],
}
const prompts=computed(()=>{
  const [path,query]=(props.route || '#/fields').split('?')
  const params=new URLSearchParams(query)
  const key = path === '#/patrol/analytics' && (params.get('view') === 'alerts' || params.has('alertId'))
    ? 'alerts'
    : path === '#/operations' && params.get('tab') === 'irrigation'
      ? 'irrigation'
      : path
  const stage=props.field?.currentGrowthStage
  const entries = routePrompts[key] ?? routePrompts['#/fields']
  const suggestions = key === '#/fields' && props.field
    ? [entries[0], radarQuestion, ...(stage ? stageQuestions(stage) : []), ...entries.slice(1)]
    : entries
  return [...suggestions,...(stage?stageQuestions(stage):[]),'近期花生田间巡查应重点查看哪些现象？'].slice(0,3)
    .map((entry,index)=>{
      const [label,prompt]=Array.isArray(entry)?entry:[entry,entry]
      return {label,text:(index===0 && props.pagePrompt) || prompt}
    })
})
const context = computed(() => props.field
  ? [props.field.name, props.field.currentGrowthStage].filter(Boolean).join(' · ') : '未选择地块')

async function sendSuggestion(prompt) {
  if (prompt.label !== radarQuestion || !props.field) return send(prompt.text)
  const field = props.field.id
  const revision = scenarios.revision
  let radar
  try { radar = await getAgronomyRadar(field) } catch { /* Let the conversation request explain missing readings. */ }
  if (props.field?.id !== field || scenarios.revision !== revision) return
  if (!radar) return send(prompt.text)
  const { aflatoxin, growthControl, harvestWindow, priorityAction } = radar
  const observations = [aflatoxin, growthControl, harvestWindow].map(item =>
    item.headline + (item.factors.length ? '。' + item.factors.map(({label,value}) => label + '：' + value).join('，') : ''))
  return send([prompt.text, '来源：' + radar.scenario.name, ...observations, '首要建议：' + priorityAction.summary].join('\n'))
}

const metrics = ref(null)
const empty = computed(() => !turns.value.length && !pending.value)
watch([() => props.open, () => props.field?.id, empty, () => scenarios.revision], async ([open, id, welcome], _, onCleanup) => {
  metrics.value = null
  if (!open || !id || !welcome) return
  let current = true
  onCleanup(() => { current = false })
  try {
    const summary = await getFieldSummary(id)
    if (current) metrics.value = summary.metrics
  } catch {
    // Field readings are optional on the welcome screen.
  }
})
watch([() => props.field?.id??null, () => props.draft], async ([fieldId, draft], [previousFieldId, previousDraft]) => {
  if (fieldId !== previousFieldId) reset()
  if (!draft || draft === previousDraft || (draft.fieldId??null)!==fieldId) return
  question.value = draft.text
  await nextTick()
  if (props.draft === draft && (props.field?.id??null)===fieldId) questionInput.value?.focus()
}, { flush: 'post' })
</script>

<template>
  <div v-show="!empty" class="copilot-context"><Location aria-hidden="true" /><span>当前上下文</span><strong>{{ context }}</strong><el-button v-if="turns.length || pending" link @click="reset">清空对话</el-button></div>
  <div ref="timeline" class="copilot-timeline" :class="{ 'is-welcome': empty }" aria-live="polite">
    <Transition name="copilot-intro">
      <section v-if="empty" class="copilot-welcome">
        <h3>农艺顾问</h3>
        <div v-if="field" class="copilot-field-pill">
          <Location aria-hidden="true" />
          <strong>{{ field.name }}</strong>
          <span v-if="field.currentGrowthStage">{{ field.currentGrowthStage }}</span>
          <span v-if="metrics?.relativeFcPct != null">墒情 {{ metrics.relativeFcPct.toFixed(1) }}% FC<span v-if="metrics.moistureSource==='scenario'">（演练）</span><span v-else-if="metrics.moistureSource==='simulated'">（模拟）</span></span>
          <span v-if="metrics?.soilTempC != null">地温 {{ metrics.soilTempC.toFixed(1) }} °C<span v-if="metrics.soilTempSource==='scenario'">（演练）</span><span v-else-if="metrics.soilTempSource==='simulated'">（模拟）</span></span>
        </div>
        <div class="copilot-suggestions" role="group" aria-label="情境快捷提问">
          <button v-for="prompt in prompts" :key="prompt.label" type="button" @click="sendSuggestion(prompt)">
            <span class="copilot-suggestion-icon"><ChatDotRound aria-hidden="true" /></span>
            <span>{{ prompt.label }}</span>
            <ArrowRight class="copilot-suggestion-arrow" aria-hidden="true" />
          </button>
        </div>
      </section>
    </Transition>
    <article v-for="(turn,index) in turns" :key="turn.id??index" class="copilot-turn">
      <p class="copilot-user-message">{{ turn.question }}</p>
      <div class="copilot-answer">
        <strong>农艺建议</strong>
        <p v-if="turn.pending" class="rag-stage" role="status">{{ turn.stage || '正在连接问答服务' }}
          <span v-if="turn.hits!=null">命中 {{ turn.hits }} 条</span>
        </p>
        <AnswerContent v-if="turn.answer" :answer="turn.answer" :sources="turn.sources" :actions="!!turn.id"
          :grounded="turn.grounded" :streaming="turn.pending" :field-id="field?.id" :area-mu="field?.areaMu==null?undefined:Number(field.areaMu)"
          event-host="#copilot-drawer" :field-name="field?.name"
          :truncated="turn.truncated" :continuing-disabled="pending" @continue="continueAnswer(index)" />
        <p v-if="turn.stopped" role="status">已停止生成</p>
        <p v-if="turn.error" class="copilot-error" role="alert">{{ turn.error }}</p>
        <el-button v-if="turn.error||turn.stopped" link type="primary" :disabled="pending" @click="retry(index)">重试</el-button>
      </div>
    </article>
  </div>
  <form class="copilot-composer" @submit.prevent="send()">
    <el-input ref="questionInput" v-model="question" type="textarea" :autosize="{minRows:1,maxRows:5}"
      aria-label="向农艺副驾驶提问" placeholder="输入你想了解的种植问题" maxlength="2000" @keydown.enter="keyboardSend" />
    <el-button v-if="pending" @click="stop">停止生成</el-button>
    <button v-else class="copilot-send" type="submit" aria-label="发送提问" :disabled="!question.trim()"><Position aria-hidden="true" /></button>
  </form>
</template>
