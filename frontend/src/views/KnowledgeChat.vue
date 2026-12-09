<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Cloudy, FirstAidKit, Odometer, Sunrise } from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { stageQuestions, useKnowledgeConversation } from '../composables/useKnowledgeConversation'
import AnswerContent from '../components/AnswerContent.vue'
import { deleteQuestionHistory, generateGrowthReport, getQuestionHistory, getReportPdf } from '../api/knowledge'

const experts = [
  { title:'品种与播期', icon:Sunrise, tone:'pine', questions:['花育25号适合什么时候播种？','如何结合地温和墒情确定播期？'] },
  { title:'分期水肥调控', icon:Odometer, tone:'blue', questions:['花针期如何根据墒情安排灌溉？','结荚期怎么判断补钙时机？'] },
  { title:'病虫害识别防治', icon:FirstAidKit, tone:'amber', questions:['花生叶斑病有哪些典型症状？','发现蛴螬危害后应如何检查和处理？'] },
  { title:'气象灾害应急', icon:Cloudy, tone:'violet', questions:['暴雨积水后花生田应先做什么？','花针期遇到持续高温怎么管理？'] },
]
const props = defineProps({ fieldId: Number, fields: Array })
const emit = defineEmits(['update:fieldId'])
const fieldId = computed({
  get: () => props.fieldId || null,
  set: value => emit('update:fieldId', value),
})
const history = ref([])
const messages = ref(null)
const {turns,question,pending,send,continueAnswer,stop,reset,scroll}=useKnowledgeConversation(()=>fieldId.value,messages,loadHistory)
const auth=useAuthStore()
const keyword=ref('')
const deleting=ref(null)
const selectedField = computed(() => props.fields?.find(item => item.id === fieldId.value))
const cards=computed(()=>{
  const field=selectedField.value
  if(!field) return experts
  const recommended=stageQuestions(field.currentGrowthStage)
  return experts.map((item,index)=>({...item,questions:[recommended[index]]}))
})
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
  reset()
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
    const result = await getQuestionHistory(fieldId.value,keyword.value.trim())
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

async function removeHistory(entry) {
  if(deleting.value) return
  const confirmed=await ElMessageBox.confirm('删除后将无法从问答历史打开这条记录。','删除问答记录',{
    type:'warning',confirmButtonText:'删除记录',cancelButtonText:'取消',
  }).then(()=>true,()=>false)
  if(!confirmed) return
  deleting.value=entry.id
  try {
    await deleteQuestionHistory(entry.id)
    await loadHistory()
  } catch(error) {
    historyError.value=error.response?.data?.msg??'删除问答记录失败'
  } finally {
    deleting.value=null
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
  scroll()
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
    <header class="workbench-hero">
      <div><h1>花生知识问答</h1><p>根据知识库资料查询种植与田间管理问题。</p></div>
      <div class="knowledge-field iot-actions">
        <label for="knowledge-field">关联地块</label>
        <el-select class="botanical-select" :persistent="false" id="knowledge-field" aria-label="关联地块" v-model="fieldId" :disabled="pending || generating" placeholder="不关联地块">
          <el-option :value="null" label="不关联地块" />
          <el-option v-for="field in fields" :key="field.id" :value="field.id" :label="field.name" />
        </el-select>
        <button v-if="fieldId" type="button" class="knowledge-secondary" :disabled="generating" @click="createReport">
          {{ generating ? '正在生成…' : '生成生长报告' }}
        </button>
      </div>
    </header>
    <div v-if="report" class="growth-report-ready" role="status">
      <div><strong>生长周报已生成</strong><span>{{ report.reportDate }} · {{ selectedField?.name }}</span></div>
      <a class="report-open" :href="report.pdfUrl" target="_blank" rel="noopener">打开 PDF</a>
      <a class="report-download" :href="report.pdfUrl" :download="'花生生长周报-'+report.reportDate+'.pdf'">下载 PDF</a>
    </div>
    <p v-if="reportError" class="knowledge-error" role="alert">{{ reportError }}</p>
    <div class="knowledge-columns">
      <section class="chat-panel" aria-label="对话">
        <div ref="messages" class="chat-answers" aria-live="polite">
          <div v-if="!turns.length" class="agronomy-experts">
            <article v-for="expert in cards" :key="expert.title" :data-tone="expert.tone">
              <header><span><component :is="expert.icon" aria-hidden="true" /></span><h2>{{ expert.title }}</h2></header>
              <button v-for="prompt in expert.questions" :key="prompt" type="button" @click="send(prompt)">{{ prompt }}</button>
            </article>
          </div>
          <article v-for="(turn, index) in turns" :key="turn.id ? 'answer-' + turn.id : 'draft-' + index" class="chat-turn">
            <p class="user-bubble">{{ turn.question }}</p>
            <div class="answer-bubble">
              <p v-if="turn.pending" class="rag-stage" role="status">{{ turn.stage || '正在连接问答服务' }}
                <span v-if="turn.hits!=null">命中 {{ turn.hits }} 条</span>
              </p>
              <AnswerContent v-if="turn.answer" :answer="turn.answer" :sources="turn.sources" :actions="!!turn.id"
                :truncated="turn.truncated" :continuing-disabled="pending" @continue="continueAnswer(index)" />
              <p v-if="turn.stopped" role="status">已停止生成</p>
              <p v-if="turn.error" class="knowledge-error" role="alert">{{ turn.error }}</p>
            </div>
          </article>
        </div>
        <form class="question-form" @submit.prevent="send()">
          <el-input type="textarea" v-model="question" aria-label="输入问题" placeholder="输入你的种植问题…" maxlength="2000"
            :rows="2" @keydown.enter="keyboardSend" />
          <button v-if="pending" class="knowledge-secondary" type="button" @click="stop">停止生成</button>
          <button v-else class="knowledge-primary" type="submit" :disabled="!question.trim()">发送</button>
        </form>
      </section>
      <aside class="history-panel" aria-label="问答历史">
        <div class="history-title"><h2>问答历史</h2><el-button link @click="reset">新建对话</el-button></div>
        <form class="history-search" @submit.prevent="loadHistory">
          <el-input v-model="keyword" clearable aria-label="搜索问答历史" placeholder="搜索问题或回答" @clear="loadHistory" />
          <el-button native-type="submit">搜索</el-button>
        </form>
        <p v-if="historyError" class="knowledge-error" role="alert">{{ historyError }}</p>
        <p v-else-if="loadingHistory && !history.length" role="status">正在读取…</p>
        <p v-else-if="!history.length" class="history-empty">暂无问答记录</p>
        <div v-for="entry in history" :key="entry.id" class="history-row">
          <button class="history-entry" type="button" :disabled="pending" @click="showHistory(entry)">
            <strong>{{ entry.question }}</strong><time :datetime="entry.createdAt">{{ date(entry.createdAt) }}</time>
          </button>
          <el-button v-if="auth.user?.role!=='VIEWER'" link type="danger" :disabled="!!deleting" @click="removeHistory(entry)">删除</el-button>
        </div>
      </aside>
    </div>
  </main>
</template>
<style scoped>
.history-row,.history-search { display:flex; align-items:center; gap:6px; }
.history-row > .history-entry,.history-search > .el-input { flex:1; min-width:0; }
.history-search { margin-bottom:8px; }
.question-form button { white-space:nowrap; }
.growth-report-ready { display:flex; align-items:center; flex-wrap:wrap; gap:10px; padding:12px 16px; border:1px solid #c8e2d2; border-radius:14px; background:#eaf5ee; color:#124b35; }
.growth-report-ready > div { margin-inline-end:auto; display:grid; gap:4px; }
.growth-report-ready span { font-size:.8rem; }
.growth-report-ready a { padding:8px 15px; border-radius:999px; font-weight:700; text-decoration:none; transition:transform 140ms ease, background 140ms ease; }
.growth-report-ready a:active { transform:scale(.97); }
.growth-report-ready a.report-open { background:#156144; color:#fff !important; border:1px solid #156144; }
.growth-report-ready a.report-open:hover { background:#1d7a56; border-color:#1d7a56; }
.growth-report-ready a.report-download { background:#fff; border:1px solid #90b7a0; color:#124b35 !important; }
.growth-report-ready a.report-download:hover { background:#f3faf6; }
@media (prefers-reduced-motion:reduce) { .growth-report-ready a { transition:none; } }
</style>
