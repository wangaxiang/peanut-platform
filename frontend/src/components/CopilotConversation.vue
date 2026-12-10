<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { ArrowRight, ChatDotRound, Location, Position } from '@element-plus/icons-vue'
import AnswerContent from './AnswerContent.vue'
import { stageQuestions, useKnowledgeConversation } from '../composables/useKnowledgeConversation'

const props = defineProps({ field: Object, route: String, draft: Object })
const timeline = ref(null)
const questionInput = ref(null)
const {question,turns,pending,send,continueAnswer,stop,reset,retry,keyboardSend}=useKnowledgeConversation(()=>props.field?.id??null,timeline)
const routePrompts = {
  '#/fields': ['根据近期天气和墒情，这块田接下来应优先做什么？','如何检查当前地块播种和出苗情况？'],
  '#/patrol/overview': ['哪些实时监测指标值得优先巡查？','如何区分异常读数和真实农情变化？'],
  '#/patrol/devices': ['土壤墒情传感器安装在什么位置更有代表性？','如何现场复核土壤温湿度探头的读数？'],
  '#/patrol/analytics': ['如何结合墒情和地温趋势判断是否需要补水？','遇到持续低墒情告警，应先核实哪些情况？'],
  '#/patrol/missions': ['如何结合历史航次的 NDVI 变化安排地面巡查？','雨后或大风时如何判断是否适合无人机巡田？'],
  '#/pest': ['叶斑病与锈病在田间初期症状上如何快速区分？','花针至结荚期连阴雨后如何安全混配杀菌剂？'],
  '#/knowledge': ['花针期补钙有哪些文献依据？','如何比较不同资料里的花生灌溉建议？'],
  '#/knowledge/chunks': ['有哪些权威资料可用于核对花生水肥管理建议？','如何判断一份农技资料是否适用于当前地块？'],
}
const prompts=computed(()=>{
  const byStage=stageQuestions(props.field?.currentGrowthStage)
  return [...(routePrompts[props.route] ?? []),...byStage].slice(0,4)
})
const context = computed(() => props.field
  ? [props.field.name, props.field.currentGrowthStage].filter(Boolean).join(' · ') : '未选择地块')

function scrollShortcuts(event) {
  if (event.ctrlKey || event.shiftKey || event.deltaX || !event.deltaY) return
  const strip = event.currentTarget
  if (strip.scrollWidth <= strip.clientWidth) return
  const previous = strip.scrollLeft
  const unit = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? strip.clientWidth : 1
  strip.scrollLeft += event.deltaY * unit
  if (strip.scrollLeft !== previous) event.preventDefault()
}
watch([() => props.field?.id??null, () => props.draft], async ([fieldId, draft], [previousFieldId, previousDraft]) => {
  if (fieldId !== previousFieldId) reset()
  if (!draft || draft === previousDraft || (draft.fieldId??null)!==fieldId) return
  question.value = draft.text
  await nextTick()
  if (props.draft === draft && (props.field?.id??null)===fieldId) questionInput.value?.focus()
}, { flush: 'post' })
</script>

<template>
  <div class="copilot-context"><Location aria-hidden="true" /><span>当前上下文</span><strong>{{ context }}</strong><el-button v-if="turns.length || pending" link @click="reset">清空对话</el-button></div>
  <div ref="timeline" class="copilot-timeline" aria-live="polite">
    <section v-if="!turns.length && !pending" class="copilot-welcome">
      <div class="copilot-welcome-icon"><ChatDotRound aria-hidden="true" /></div>
      <h3>今天想了解哪块田？</h3>
      <p>结合地块画像与知识库，查看有出处的农艺建议。</p>
    </section>
    <div v-if="!turns.length && !pending" class="copilot-prompts">
      <button v-for="prompt in prompts" :key="prompt" type="button" @click="send(prompt)">
        <span>{{ prompt }}</span><ArrowRight aria-hidden="true" />
      </button>
    </div>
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
  <div v-if="turns.length" class="copilot-shortcuts" role="group" aria-label="快捷提问" @wheel="scrollShortcuts">
    <button v-for="prompt in prompts" :key="prompt" type="button" :disabled="!!pending" @click="send(prompt)">{{ prompt }}</button>
  </div>
  <form class="copilot-composer" @submit.prevent="send()">
    <el-input ref="questionInput" v-model="question" type="textarea" :autosize="{minRows:1,maxRows:5}"
      aria-label="向农艺副驾驶提问" placeholder="输入你想了解的种植问题" maxlength="2000" @keydown.enter="keyboardSend" />
    <el-button v-if="pending" @click="stop">停止生成</el-button>
    <button v-else class="copilot-send" type="submit" aria-label="发送提问" :disabled="!question.trim()"><Position aria-hidden="true" /></button>
  </form>
</template>
