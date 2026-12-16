<script setup>
import { decodeBlobError } from '../api/blobError'
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { Clock, Cloudy, Delete, FirstAidKit, Odometer, Sunrise } from '@element-plus/icons-vue'
import { ElDrawer, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { stageCards, useKnowledgeConversation } from '../composables/useKnowledgeConversation'
import AnswerContent from '../components/AnswerContent.vue'
import { getFieldSummary } from '../api/fields'
import { deleteQuestionHistory, generateGrowthReport, getGrowthReports, getQuestionHistory, getReportPdf } from '../api/knowledge'
import { getAlerts } from '../api/iot'
import { getPestDetections } from '../api/pest'

const experts = [
  { key:'variety', title:'品种与播期', icon:Sunrise, tone:'pine', questions:['花育25号适合什么时候播种？','如何结合地温和墒情确定播期？'] },
  { key:'water', title:'分期水肥调控', icon:Odometer, tone:'blue', questions:['花针期如何根据墒情安排灌溉？','结荚期怎么判断补钙时机？'] },
  { key:'pest', title:'病虫害识别防治', icon:FirstAidKit, tone:'amber', questions:['花生叶斑病有哪些典型症状？','发现蛴螬危害后应如何检查和处理？'] },
  { key:'weather', title:'气象灾害应急', icon:Cloudy, tone:'violet', questions:['暴雨积水后花生田应先做什么？','花针期遇到持续高温怎么管理？'] },
]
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
const cards=computed(()=>{
  const field=selectedField.value
  if(!field) return experts
  const stage=stageCards[field.currentGrowthStage]
  return experts.map(item=>{
    const prompt=stage?.[item.key]??(item.key==='variety'&&field.variety?field.variety+'适合哪些播期与种植条件？':null)
    return prompt?{...item,questions:[prompt,...item.questions.slice(0,1)]}:item
  })
})
const diagnoses=ref([])
const loadingHistory = ref(false)
const historyError = ref('')
const reportError = ref('')
const report = ref(null)
const reportHistory=ref([])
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
      suggestions.push('结合本地块近期病虫害记录，今天应该重点巡查哪些症状？')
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
  try {
    const result=await getGrowthReports(target)
    if(fieldId.value===target) reportHistory.value=result
  } catch(error) {
    if(fieldId.value===target) reportError.value=error.response?.data?.msg||'无法读取历史周报'
  }
}
async function createReport() {
  const target = fieldId.value
  if (!target || generating.value) return
  generating.value = true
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
    <header class="bp-page-bar">
      <div><h1>花生知识问答</h1><p>农技文献深度研读与地块生长周报中心</p></div>
      <div class="iot-actions">
        <el-button class="bp-page-action" :icon="Clock" @click="historyOpen=true">问答历史</el-button>
        <button v-if="fieldId&&canGenerate" type="button" class="bp-page-action is-primary" :disabled="generating" @click="createReport">
          {{ generating ? '正在生成…' : '生成生长报告' }}
        </button>
      </div>
    </header>
    <div v-if="fieldId" class="knowledge-field-status" aria-label="当前地块农情">
      <strong>{{ selectedField?.currentGrowthStage??'生育期暂无' }}</strong>
      <span>最新墒情 {{ fieldMetrics?.relativeFcPct==null?'暂无':fieldMetrics.relativeFcPct.toFixed(1)+'% FC' }}</span>
      <span>活动告警 {{ fieldMetrics?.activeAlertCount??'暂无' }}</span>
    </div>
    <section class="chat-panel" aria-label="对话">
      <div ref="messages" class="chat-answers" aria-live="polite">
        <section v-if="openReports&&fieldId" ref="reportsPanel" class="growth-report-ready" tabindex="-1" aria-label="生长周报">
          <div><strong>历史周报</strong><span v-if="!reportHistory.length">暂无已生成周报</span></div>
          <el-button v-for="entry in reportHistory" :key="entry.reportDate" link @click="readPdf(entry)">{{ entry.reportDate }}</el-button>
          <el-button v-if="canGenerate" :loading="generating" @click="createReport">生成最新 PDF</el-button>
        </section>
        <div v-if="report" class="growth-report-ready" role="status">
          <div><strong>生长周报已生成</strong><span>{{ report.reportDate }} · {{ selectedField?.name }}</span></div>
          <el-button @click="readPdf(report)">打开 PDF</el-button>
          <el-button @click="readPdf(report,true)">下载 PDF</el-button>
        </div>
        <p v-if="reportError" class="knowledge-error" role="alert">{{ reportError }}</p>
          <div v-if="!turns.length&&diagnoses.length" class="answer-tools">
            <el-button v-for="prompt in diagnoses" :key="prompt" type="primary" plain @click="send(prompt)">{{ prompt }}</el-button>
          </div>
          <div v-if="!turns.length" class="agronomy-experts">
            <article v-for="expert in cards" :key="expert.title" :data-tone="expert.tone">
              <header><span><component :is="expert.icon" aria-hidden="true" /></span><h2>{{ expert.title }}</h2></header>
              <button v-for="prompt in expert.questions" :key="prompt" type="button" :title="prompt" @click="send(prompt)"><span>{{ prompt }}</span></button>
            </article>
          </div>
          <article v-for="(turn, index) in turns" :key="turn.id ? 'answer-' + turn.id : 'draft-' + index" class="chat-turn">
            <p class="user-bubble">{{ turn.question }}</p>
            <div class="answer-bubble">
              <p v-if="turn.pending" class="rag-stage" role="status">{{ turn.stage || '正在连接问答服务' }}
                <span v-if="turn.hits!=null">命中 {{ turn.hits }} 条</span>
              </p>
              <AnswerContent v-if="turn.answer" :answer="turn.answer" :sources="turn.sources" :actions="!!turn.id"
                :truncated="turn.truncated" :continuing-disabled="pending" :grounded="turn.grounded" :streaming="turn.pending"
                :field-id="fieldId??undefined" :field-name="selectedField?.name" :area-mu="selectedField?.areaMu==null?undefined:Number(selectedField.areaMu)"
                @continue="continueAnswer(index)">
                <template #tools>
                  <el-button v-if="turn.id && !turn.pending && !turn.error && !turn.stopped && canGenerate && selectedField"
                    class="knowledge-handoff" link type="primary" @click="handOff(turn)">转交 Agri-Agent 落单</el-button>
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
          <el-input type="textarea" v-model="question" aria-label="输入问题" placeholder="输入你的种植问题…" maxlength="2000"
            :rows="2" @keydown.enter="keyboardSend" />
          <button v-if="pending" class="knowledge-secondary" type="button" @click="stop">停止生成</button>
          <button v-else class="knowledge-primary" type="submit" :disabled="!question.trim()">发送</button>
        </form>
    </section>
    <ElDrawer v-model="historyOpen" title="问答历史" append-to-body size="min(420px, 100vw)">
      <section class="history-list" aria-label="历史会话">
        <div class="history-title"><el-button link @click="reset();historyOpen=false">新建对话</el-button></div>
        <form class="history-search" @submit.prevent="loadHistory">
          <el-input v-model="keyword" clearable aria-label="搜索问答历史" placeholder="搜索问题或回答" @clear="loadHistory" />
          <el-button native-type="submit">搜索</el-button>
        </form>
        <p v-if="historyError" class="knowledge-error" role="alert">{{ historyError }}</p>
        <p v-else-if="loadingHistory && !history.length" role="status">正在读取…</p>
        <p v-else-if="!history.length" class="history-empty">暂无问答记录</p>
        <div v-for="entry in history" :key="entry.id" class="history-row">
          <button class="history-entry" type="button" :disabled="pending||openingSession" :aria-current="entry.sessionId===sessionId?'true':null" @click="showHistory(entry)">
            <strong :title="entry.question">{{ entry.question }}</strong><time :datetime="entry.createdAt">{{ date(entry.createdAt) }}</time>
          </button>
          <el-button link type="danger" :icon="Delete" aria-label="删除会话" :disabled="!!deleting||pending||openingSession" @click="removeHistory(entry)" />
        </div>
        <el-button v-if="moreHistory" link :disabled="loadingHistory" @click="loadHistory(true)">加载更多</el-button>
        <section v-if="reportHistory.length&&!openReports" aria-label="历史周报">
          <h3>历史周报</h3>
          <el-button v-for="entry in reportHistory" :key="entry.reportDate" link @click="readPdf(entry)">{{ entry.reportDate }}</el-button>
        </section>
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
.chat-answers > .growth-report-ready { margin-bottom:10px; }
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
