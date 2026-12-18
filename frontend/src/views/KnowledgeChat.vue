<script setup>
import { decodeBlobError } from '../api/blobError'
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { Clock, Delete, ArrowDown } from '@element-plus/icons-vue'
import { ElDrawer, ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { stageCards, stageQuestions, useKnowledgeConversation } from '../composables/useKnowledgeConversation'
import AnswerContent from '../components/AnswerContent.vue'
import { getFieldSummary } from '../api/fields'
import { deleteQuestionHistory, generateGrowthReport, getGrowthReports, getQuestionHistory, getReportPdf } from '../api/knowledge'
import { getAlerts } from '../api/iot'
import { getPestDetections } from '../api/pest'

const props = defineProps({ fieldId: Number, fields: Array, route:String })
const emit = defineEmits(['open-agent'])
const fieldId = computed(() => props.fieldId ?? null)
const history = ref([])
const historyOpen = ref(false)
const messages = ref(null)
const {turns,question,pending,sessionId,send,continueAnswer,stop,reset,openSession,retry,keyboardSend}=useKnowledgeConversation(()=>fieldId.value,messages,loadHistory)
const auth=useAuthStore()
function answerEngine(turn) {
  if (turn.provider === 'openai_compat') return turn.model ? '云端 ' + turn.model : '云端模型'
  if (turn.provider === 'ollama') return turn.model ? '本地 ' + turn.model : '本地 Ollama'
  if (turn.provider === 'deterministic') return '离线内核'
  return turn.model
}
const keyword=ref('')
const deleting=ref(null)
const selectedField = computed(() => props.fields?.find(item => item.id === fieldId.value))
const fieldMetrics=ref(null)
const openReports=computed(()=>new URLSearchParams(props.route?.split('?')[1]).get('report')==='1')
const reportsPanel=ref(null)
watch(openReports,async open=>{
  if(!open) return
  await nextTick()
  reportsPanel.value?.focus()
},{immediate:true,flush:'post'})
const diagnoses = ref([])
const prompts = computed(() => {
  const stage = selectedField.value?.currentGrowthStage
  return [...new Set([...diagnoses.value, ...Object.values(stageCards[stage] || {}), ...stageQuestions(stage)])].slice(0, 4)
})
const fieldSummary = computed(() => {
  if (!fieldId.value) return '全部农技文献库'
  const metrics = fieldMetrics.value
  return [selectedField.value?.name || '地块 #' + fieldId.value, selectedField.value?.currentGrowthStage,
    metrics?.relativeFcPct != null && '墒情 ' + Number(metrics.relativeFcPct).toFixed(1) + '% FC',
    metrics?.activeAlertCount != null && metrics.activeAlertCount + ' 告警'].filter(Boolean).join(' · ')
})
const loadingHistory = ref(false)
const historyError = ref('')
const reportError = ref('')
const report = ref(null)
const reportHistory=ref([])
const loadingReports = ref(false)
const visibleReport = computed(() => report.value || (openReports.value && reportHistory.value[0]))
const canGenerate=computed(()=>!auth.enabled||['ADMIN','OPERATOR'].includes(auth.user?.role))
function handOff(turn) {
  if (!selectedField.value || !canGenerate.value || turn.pending || !turn.id) return
  const summary = turn.answer.replace(/【资料\s*\d+】|\[\d+\]|[*`#]/g,'').trim().slice(0,1200)
  if (!summary) return
  emit('open-agent',{
    fieldId:fieldId.value, field:selectedField.value,
    prompt:'请根据当前地块的实测农情、天气和安全护栏，评估以下文献建议并起草待审批的作业方案卡。证据不足时先列出需复核项目。\n文献建议摘要\n'+summary,
  })
}
const generating = ref(false)
const historyPage=ref(0), moreHistory=ref(false), openingSession=ref(false)
let historyRequest = 0
let openRequest=0, reportRequest=0
onBeforeUnmount(()=>{historyRequest++;openRequest++;reportRequest++})
const date = value => new Date(value).toLocaleString('zh-CN', { dateStyle: 'short', timeStyle: 'short' })

watch(fieldId, (id,_,cleanup) => {
  reset()
  openRequest++
  reportRequest++
  openingSession.value=false
  generating.value=false
  keyword.value=''
  report.value = null
  fieldMetrics.value=null
  loadingReports.value = false
  reportHistory.value=[]
  reportError.value = ''
  loadHistory()
  diagnoses.value=[]
  if(!id) return
  let active=true
  cleanup(()=>{active=false})
  loadReports(id)
  getFieldSummary(id).then(result=>{if(active)fieldMetrics.value=result.metrics}).catch(()=>{})
  Promise.allSettled([getAlerts({fieldId:id,status:'open',size:1}),
    getPestDetections({fieldId:id,includeSimulated:false,size:20,start:new Date(Date.now()-7*86400000).toISOString()})]).then(([alerts,pests])=>{
    if(!active) return
    const suggestions=[]
    if(alerts.value?.content?.length) suggestions.push('当前地块有未处理告警，应优先核实什么？')
    if(pests.value?.content?.some(item=>item.expertStatus!=='rejected'&&!item.simulated)) {
      suggestions.push('近期病虫害应重点巡查哪些症状？')
    }
    diagnoses.value=suggestions
  })
}, { immediate: true })

async function loadHistory(append=false) {
  const request = ++historyRequest
  const page=append===true?historyPage.value+1:0
  loadingHistory.value = true
  historyError.value = ''
  try {
    const result = await getQuestionHistory(fieldId.value,keyword.value.trim(),page)
    if (request === historyRequest) {
      history.value=page?[...history.value,...result.content]:result.content
      historyPage.value=page
      moreHistory.value=page+1<result.totalPages
    }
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
  const confirmed=await ElMessageBox.confirm('此操作会删除整个会话的历史记录。','删除问答会话',{
    type:'warning',confirmButtonText:'删除会话',cancelButtonText:'取消',
  }).then(()=>true,()=>false)
  if(!confirmed) return
  deleting.value=entry.id
  try {
    await deleteQuestionHistory(entry.id)
    if(sessionId.value===entry.sessionId) reset()
    await loadHistory()
  } catch(error) {
    historyError.value=error.response?.data?.msg??'删除问答记录失败'
  } finally {
    deleting.value=null
  }
}

async function showHistory(entry) {
  if (pending.value) return
  const request=++openRequest
  openingSession.value=true
  try {
    const all=[]
    for(let page=0;;page++){
      const result=await getQuestionHistory(entry.fieldId,'',page,entry.sessionId)
      if(request!==openRequest) return
      all.push(...result.content)
      if(page+1>=result.totalPages) break
    }
    if(all.length) {
      openSession(all.reverse())
      historyOpen.value=false
    }
  } catch(error) {
    if(request===openRequest) historyError.value=error.response?.data?.msg||'无法读取会话'
  } finally {
    if(request===openRequest) openingSession.value=false
  }
}

async function loadReports(target) {
  const request = reportRequest
  loadingReports.value = true
  try {
    const result=await getGrowthReports(target)
    if(request === reportRequest) reportHistory.value=result
  } catch(error) {
    if(request === reportRequest) reportError.value=error.response?.data?.msg||'无法读取历史周报'
  } finally {
    if(request === reportRequest) loadingReports.value = false
  }
}
async function createReport() {
  const target = fieldId.value
  if (!target || generating.value) return
  generating.value = true
  loadingReports.value = false
  const request=++reportRequest
  reportError.value = ''
  try {
    const result = await generateGrowthReport(target)
    if (request!==reportRequest||fieldId.value!==target) return
    report.value=result
    loadReports(target)
  } catch (error) {
    if (request===reportRequest&&fieldId.value===target) reportError.value = error.response?.data?.msg || '无法生成生长报告。'
  } finally {
    if (request===reportRequest) generating.value = false
  }
}

async function readPdf(entry, download=false) {
  const tab=download?null:window.open('about:blank','_blank')
  if(tab) tab.opener=null
  if(!download&&!tab) {reportError.value='浏览器拦截了 PDF 窗口';return}
  try {
    const url=new URL(entry.pdfUrl,location.href)
    if(url.origin!==location.origin) throw new Error('PDF 地址无效')
    const blob=URL.createObjectURL(await getReportPdf(url.pathname+url.search))
    setTimeout(()=>URL.revokeObjectURL(blob),60000)
    if(tab) tab.location.replace(blob)
    else {
      const link=document.createElement('a')
      link.href=blob
      link.download='花生生长周报-'+entry.reportDate+'.pdf'
      link.click()
    }
  } catch(error) {
    tab?.close()
    reportError.value=await decodeBlobError(error,'无法打开 PDF')
  }
}
</script>

<template>
  <main class="knowledge-workspace knowledge-chat">
    <header class="kb-context">
      <span :title="fieldSummary">{{ fieldSummary }}</span>
      <div class="kb-actions">
        <el-button :icon="Clock" @click="historyOpen=true">历史会话</el-button>
        <ElDropdown placement="bottom-end" trigger="click" :max-height="320">
          <el-button :disabled="!fieldId" :title="fieldId ? '生长周报' : '请先选择地块'">
            {{ generating ? '生成中…' : '生长周报' }}<ArrowDown class="kb-arrow" />
          </el-button>
          <template #dropdown><ElDropdownMenu>
            <ElDropdownItem v-if="canGenerate" :disabled="generating" @click="createReport">生成最新生长周报 PDF</ElDropdownItem>
            <ElDropdownItem v-for="(entry,index) in reportHistory" :key="entry.reportDate"
              :divided="canGenerate && index === 0" @click="readPdf(entry)">{{ entry.reportDate }} · PDF</ElDropdownItem>
            <ElDropdownItem v-if="!reportHistory.length" disabled>{{ loadingReports ? '正在读取周报…' : '暂无历史周报' }}</ElDropdownItem>
          </ElDropdownMenu></template>
        </ElDropdown>
      </div>
    </header>
        <div v-if="fieldId && (openReports || report)" ref="reportsPanel" class="growth-report-ready" tabindex="-1" role="status">
          <template v-if="visibleReport">
            <strong>生长周报 · {{ visibleReport.reportDate }}</strong>
            <el-button link @click="readPdf(visibleReport)">打开 PDF</el-button>
            <el-button link @click="readPdf(visibleReport,true)">下载 PDF</el-button>
          </template>
          <template v-else>
            <span>{{ loadingReports ? '正在读取周报…' : '暂无已生成周报' }}</span>
            <el-button v-if="canGenerate" link :loading="generating" @click="createReport">生成最新生长周报 PDF</el-button>
          </template>
        </div>
        <p v-if="reportError" class="knowledge-error" role="alert">{{ reportError }}</p>
    <section class="chat-panel" aria-label="对话">
      <div ref="messages" class="chat-answers" :class="{ 'is-empty': !turns.length }" aria-live="polite">
        <div v-if="!turns.length" class="kb-welcome">
          <h2>检索花生农技典籍，回答均附原文出处</h2>
          <div class="kb-prompts">
            <button v-for="prompt in prompts" :key="prompt" type="button" :title="prompt" @click="send(prompt)">{{ prompt }}</button>
          </div>
        </div>
          <article v-for="(turn, index) in turns" :key="turn.id ? 'answer-' + turn.id : 'draft-' + index" class="chat-turn">
            <p class="user-bubble">{{ turn.question }}</p>
            <div class="answer-bubble">
              <p v-if="turn.pending" class="rag-stage" role="status">{{ turn.stage || '正在连接问答服务' }}
                <span v-if="turn.hits!=null">命中 {{ turn.hits }} 条</span>
              </p>
              <AnswerContent v-if="turn.answer" :answer="turn.answer" :sources="turn.sources" :actions="!!turn.id"
                :truncated="turn.truncated" :continuing-disabled="pending" :grounded="turn.grounded" :streaming="turn.pending"
                @continue="continueAnswer(index)">
                <template #tools>
                  <el-button v-if="turn.id && !turn.pending && !turn.error && !turn.stopped && canGenerate && selectedField"
                    class="knowledge-handoff" link type="primary" @click="handOff(turn)">转交 Agri-Agent 落单 →</el-button>
                </template>
              </AnswerContent>
              <small v-if="!turn.pending && answerEngine(turn)" class="knowledge-engine">{{ answerEngine(turn) }}</small>
              <p v-if="turn.stopped" role="status">已停止生成</p>
              <p v-if="turn.error" class="knowledge-error" role="alert">{{ turn.error }}</p>
              <el-button v-if="turn.error||turn.stopped" link type="primary" :disabled="pending" @click="retry(index)">重试</el-button>
            </div>
          </article>
        </div>
        <form class="question-form" @submit.prevent="send()">
          <el-input type="textarea" v-model="question" aria-label="输入问题" placeholder="检索农技文献，询问种植问题…" maxlength="2000"
            :rows="2" @keydown.enter="keyboardSend" />
          <button v-if="pending" class="knowledge-secondary" type="button" @click="stop">停止生成</button>
          <button v-else class="knowledge-primary" type="submit" :disabled="!question.trim()">发送</button>
        </form>
    </section>
    <ElDrawer v-model="historyOpen" title="历史会话" append-to-body size="min(420px, 100vw)">
      <section class="history-list" aria-label="历史会话">
        <div class="history-title"><el-button size="small" plain @click="reset();historyOpen=false">+ 新建对话</el-button></div>
        <form class="history-search" @submit.prevent="loadHistory">
          <el-input v-model="keyword" clearable aria-label="搜索问答历史" placeholder="搜索问题或回答" @clear="loadHistory" />
          <el-button native-type="submit">搜索</el-button>
        </form>
        <p v-if="historyError" class="knowledge-error" role="alert">{{ historyError }}</p>
        <p v-else-if="loadingHistory && !history.length" role="status">正在读取…</p>
        <p v-else-if="!history.length" class="history-empty">暂无问答记录</p>
        <div v-for="entry in history" :key="entry.id" class="history-row">
          <button class="history-entry" type="button" :disabled="pending||openingSession" :aria-current="sessionId && entry.sessionId===sessionId?'true':null" @click="showHistory(entry)">
            <strong :title="entry.question">{{ entry.question }}</strong><time :datetime="entry.createdAt">{{ date(entry.createdAt) }}</time>
          </button>
          <el-button link type="danger" :icon="Delete" aria-label="删除会话" :disabled="!!deleting||pending||openingSession" @click="removeHistory(entry)" />
        </div>
        <el-button v-if="moreHistory" link :disabled="loadingHistory" @click="loadHistory(true)">加载更多</el-button>
      </section>
    </ElDrawer>
  </main>
</template>
<style scoped>
.knowledge-handoff { min-height:44px }
.knowledge-engine { display:block; margin-top:8px; color:#557366; font-size:.78rem; overflow-wrap:anywhere }
.is-dark .knowledge-engine { color:#b0ccb9 }
@media (prefers-reduced-motion:no-preference) {
  .knowledge-handoff { transition:transform 150ms }
  .knowledge-handoff:active { transform:scale(.97) }
}
.history-row,.history-search { display:flex; align-items:center; gap:6px; }
.history-row > .history-entry,.history-search > .el-input { flex:1; min-width:0; }
.history-entry[aria-current="true"] { background:#eaf5ee; outline:1px solid #a5c8b1; }
.history-entry strong { display:-webkit-box; -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; }
.history-row > .el-button { min-width:24px; min-height:24px; }
@media (pointer:coarse) { .history-row > .el-button { min-width:44px; min-height:44px; } }
.history-search { margin-bottom:8px; }
.knowledge-chat { height:100%; min-height:0; overflow:hidden; gap:10px; }
.knowledge-chat .chat-panel { flex:1; min-height:0; height:auto; border-radius:var(--botanical-radius); }
.knowledge-chat .chat-answers { min-height:0; overflow:auto; overscroll-behavior:contain; padding:clamp(12px,2vw,24px); }
.question-form button { white-space:nowrap; }

.growth-report-ready { display:flex; align-items:center; flex-wrap:wrap; gap:10px; padding:12px 16px; border:1px solid #c8e2d2; border-radius:14px; background:#eaf5ee; color:#124b35; }
.growth-report-ready :deep(.el-button.is-link) { color:#155e42; font-weight:650; }
</style>
