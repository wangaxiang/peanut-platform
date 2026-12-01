<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ArrowRight, ChatDotRound, Collection, Location, Position } from '@element-plus/icons-vue'
import { askQuestion } from '../api/knowledge'

const props = defineProps({ field: Object })
const prompts = [
  '分析当前地块近期墒情与管理建议',
  '当前生育期需要注意哪些病虫害？',
  '汇总该地块最近农事建议',
]
const question = ref('')
const turns = ref([])
const pending = ref('')
const error = ref('')
const timeline = ref(null)
const context = computed(() => props.field ? props.field.name + ' · ' + props.field.currentGrowthStage : '未选择地块')
let request

function answerParts(answer) {
  return answer.replace(/(?:^|\n)\s*\d+[.、]\s*$/, '').split(/(\*\*[^*\n]+\*\*)/)
}

function reset() {
  request?.abort()
  request = undefined
  pending.value = ''
  error.value = ''
  turns.value = []
}
watch(() => props.field?.id, reset)
onBeforeUnmount(reset)

async function revealLatest() {
  await nextTick()
  if (timeline.value) timeline.value.scrollTop = timeline.value.scrollHeight
}

async function send(text = question.value) {
  const message = text.trim()
  if (!message || pending.value) return
  const active = new AbortController()
  request = active
  pending.value = message
  error.value = ''
  const history = turns.value.slice(-3).map(({ question, answer }) => ({ question, answer }))
  question.value = ''
  revealLatest()
  try {
    const answer = await askQuestion({ question: message, fieldId: props.field?.id ?? null, history }, active.signal)
    if (request === active) turns.value.push(answer)
  } catch (cause) {
    if (request === active) {
      question.value = message
      error.value = cause.response?.data?.msg || '暂时无法取得回答，请重试'
    }
  } finally {
    if (request === active) {
      pending.value = ''
      request = undefined
      revealLatest()
    }
  }
}
</script>

<template>
  <div class="copilot-context"><Location aria-hidden="true" /><span>当前上下文</span><strong>{{ context }}</strong></div>
  <div ref="timeline" class="copilot-timeline" aria-live="polite">
    <section class="copilot-welcome">
      <div class="copilot-welcome-icon"><ChatDotRound aria-hidden="true" /></div>
      <h3>今天想了解哪块田？</h3>
      <p>结合地块画像与知识库，查看有出处的农艺建议。</p>
    </section>
    <div v-if="!pending" class="copilot-prompts">
      <button v-for="prompt in prompts" :key="prompt" type="button" @click="send(prompt)">
        <span>{{ prompt }}</span><ArrowRight aria-hidden="true" />
      </button>
    </div>
    <article v-for="turn in turns" :key="turn.id" class="copilot-turn">
      <p class="copilot-user-message">{{ turn.question }}</p>
      <div class="copilot-answer">
        <strong>农艺建议</strong>
        <p><template v-for="(part, index) in answerParts(turn.answer)" :key="index"><strong v-if="index % 2">{{ part.slice(2, -2) }}</strong><template v-else>{{ part }}</template></template></p>
        <ul v-if="turn.sources.length" class="copilot-citations" aria-label="引用来源">
          <li v-for="source in turn.sources" :key="source.chunkId"><Collection aria-hidden="true" />{{ source.sourceTitle }}</li>
        </ul>
      </div>
    </article>
    <article v-if="pending" class="copilot-turn">
      <p class="copilot-user-message">{{ pending }}</p>
      <p class="copilot-answer" role="status">正在检索知识与地块资料…</p>
    </article>
  </div>
  <form class="copilot-composer" @submit.prevent="send()">
    <p v-if="error" class="copilot-error" role="alert">{{ error }}</p>
    <el-input v-model="question" aria-label="向农艺副驾驶提问" placeholder="输入你想了解的种植问题" maxlength="2000" />
    <button class="copilot-send" type="submit" aria-label="发送提问" :disabled="!!pending || !question.trim()"><Position aria-hidden="true" /></button>
  </form>
</template>
