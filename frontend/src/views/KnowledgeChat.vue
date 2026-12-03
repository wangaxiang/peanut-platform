<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { Cloudy, FirstAidKit, Odometer, Sunrise } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import AnswerContent from '../components/AnswerContent.vue'
import { askQuestion, generateGrowthReport, getQuestionHistory, getReportPdf } from '../api/knowledge'

const experts = [
  { title:'品种与播期', icon:Sunrise, tone:'pine', questions:['花育25号适合什么时候播种？','如何结合地温和墒情确定播期？'] },
  { title:'分期水肥调控', icon:Odometer, tone:'blue', questions:['花针期如何根据墒情安排灌溉？','结荚期怎么判断补钙时机？'] },
  { title:'病虫害识别防治', icon:FirstAidKit, tone:'amber', questions:['花生叶斑病有哪些典型症状？','发现蛴螬危害后应如何检查和处理？'] },
  { title:'气象灾害应急', icon:Cloudy, tone:'violet', questions:['暴雨积水后花生田应先做什么？','花针期遇到持续高温怎么管理？'] },
]
const question = ref('')
function startQuestion(prompt) {
  question.value = prompt
  send()
}
async function copyAnswer(answer) {
  try {
    await navigator.clipboard.writeText(answer)
    ElMessage.success('建议已复制')
  } catch { ElMessage.error('复制失败，可以选中回答手动复制') }
}
const props = defineProps({ fieldId: Number, fields: Array })
const emit = defineEmits(['update:fieldId'])
const fieldId = computed({
  get: () => props.fieldId || null,
  set: value => emit('update:fieldId', value),
})
const history = ref([])
const turns = ref([])
const pending = ref(false)
const messages = ref(null)
const loadingHistory = ref(false)
const historyError = ref('')
const reportError = ref('')
const report = ref(null)
const generating = ref(false)
let historyRequest = 0
let localPdf
function releasePdf() {
  if (localPdf) URL.revokeObjectURL(localPdf)
  localPdf = undefined
}
onBeforeUnmount(releasePdf)
const date = value => new Date(value).toLocaleString('zh-CN', { dateStyle: 'short', timeStyle: 'short' })

watch(fieldId, () => {
  turns.value = []
  releasePdf()
  report.value = null
  reportError.value = ''
  loadHistory()
}, { immediate: true })

async function loadHistory() {
  const request = ++historyRequest
  loadingHistory.value = true
  historyError.value = ''
  try {
    const result = await getQuestionHistory(fieldId.value)
    if (request === historyRequest) history.value = result.content
  } catch (error) {
    if (request === historyRequest) {
      history.value = []
      historyError.value = error.response?.data?.msg || '暂时无法读取问答历史。'
    }
  } finally {
    if (request === historyRequest) loadingHistory.value = false
  }
}

async function scrollConversation() {
  await nextTick()
  if (messages.value) messages.value.scrollTop = messages.value.scrollHeight
}

async function send() {
  const prompt = question.value.trim()
  if (!prompt || pending.value) return
  const context = turns.value.filter(turn => turn.answer).slice(-3)
    .map(turn => ({ question: turn.question, answer: turn.answer }))
  const field = fieldId.value
  const conversation = turns.value
  const index = conversation.length
  turns.value.push({ question: prompt, pending: true })
  question.value = ''
  pending.value = true
  scrollConversation()
  try {
    const result = await askQuestion({ question: prompt, fieldId: field, history: context })
    if (turns.value === conversation) {
      conversation[index] = result
      loadHistory()
    }
  } catch (error) {
    if (turns.value === conversation) {
      conversation[index] = { question: prompt, error: error.response?.data?.msg || '请求失败，请稍后重试。' }
      question.value = prompt
    }
  } finally {
    pending.value = false
    scrollConversation()
  }
}

function keyboardSend(event) {
  if (!event.shiftKey && !event.isComposing && event.keyCode !== 229) {
    event.preventDefault()
    send()
  }
}

function showHistory(entry) {
  if (pending.value) return
  turns.value = [entry]
  scrollConversation()
}

async function createReport() {
  const target = fieldId.value
  if (!target || generating.value) return
  generating.value = true
  reportError.value = ''
  try {
    const result = await generateGrowthReport(target)
    if (fieldId.value !== target) return
    releasePdf()
    const url = new URL(result.pdfUrl, location.href)
    if (url.origin === location.origin && url.pathname.startsWith('/api/reports/growth/') && url.pathname.endsWith('/pdf')) {
      const pdf = await getReportPdf(url.pathname + url.search)
      if (fieldId.value !== target) return
      localPdf = URL.createObjectURL(pdf)
      report.value = { ...result, pdfUrl: localPdf }
    } else report.value = result
  } catch (error) {
    if (fieldId.value === target) reportError.value = error.response?.data?.msg || '无法生成生长报告。'
  } finally {
    generating.value = false
  }
}
</script>

<template>
  <main class="knowledge-workspace">
    <header class="knowledge-heading">
      <div><h1>花生知识问答</h1><p>根据知识库资料查询种植与田间管理问题。</p></div>
      <div class="knowledge-field">
        <label for="knowledge-field">关联地块</label>
        <el-select class="botanical-select" :persistent="false" id="knowledge-field" aria-label="关联地块" v-model="fieldId" :disabled="pending || generating" placeholder="不关联地块">
          <el-option :value="null" label="不关联地块" />
          <el-option v-for="field in fields" :key="field.id" :value="field.id" :label="field.name" />
        </el-select>
        <button v-if="fieldId" type="button" class="knowledge-secondary" :disabled="generating" @click="createReport">
          {{ generating ? '正在生成…' : '生成生长报告' }}
        </button>
        <a v-if="report" class="report-link" :href="report.pdfUrl" target="_blank" rel="noopener">查看 PDF</a>
      </div>
    </header>
    <p v-if="reportError" class="knowledge-error" role="alert">{{ reportError }}</p>
    <div class="knowledge-columns">
      <section class="chat-panel" aria-label="对话">
        <div ref="messages" class="chat-answers" aria-live="polite">
          <div v-if="!turns.length" class="agronomy-experts">
            <article v-for="expert in experts" :key="expert.title" :data-tone="expert.tone">
              <header><span><component :is="expert.icon" aria-hidden="true" /></span><h2>{{ expert.title }}</h2></header>
              <button v-for="prompt in expert.questions" :key="prompt" type="button" @click="startQuestion(prompt)">{{ prompt }}</button>
            </article>
          </div>
          <article v-for="(turn, index) in turns" :key="turn.id ? 'answer-' + turn.id : 'draft-' + index" class="chat-turn">
            <p class="user-bubble">{{ turn.question }}</p>
            <div class="answer-bubble">
              <p v-if="turn.pending" role="status">思考中…</p>
              <p v-else-if="turn.error" class="knowledge-error" role="alert">{{ turn.error }}</p>
              <template v-else>
                <AnswerContent :answer="turn.answer" :sources="turn.sources" />
                <el-button link type="primary" @click="copyAnswer(turn.answer)">复制建议</el-button>
              </template>
            </div>
          </article>
        </div>
        <form class="question-form" @submit.prevent="send">
          <el-input type="textarea" v-model="question" aria-label="输入问题" placeholder="输入你的种植问题…" maxlength="2000"
            :rows="2" @keydown.enter="keyboardSend" />
          <button class="knowledge-primary" type="submit" :disabled="!question.trim() || pending">发送</button>
        </form>
      </section>
      <aside class="history-panel" aria-label="问答历史">
        <div class="history-title"><h2>问答历史</h2><span>最近 20 条</span></div>
        <p v-if="historyError" class="knowledge-error" role="alert">{{ historyError }}</p>
        <p v-else-if="loadingHistory && !history.length" role="status">正在读取…</p>
        <p v-else-if="!history.length" class="history-empty">暂无问答记录</p>
        <button v-for="entry in history" :key="entry.id" class="history-entry" type="button"
          :disabled="pending" @click="showHistory(entry)">
          <strong>{{ entry.question }}</strong><time :datetime="entry.createdAt">{{ date(entry.createdAt) }}</time>
        </button>
      </aside>
    </div>
  </main>
</template>
