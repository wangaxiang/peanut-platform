<script setup>
import { computed, ref } from 'vue'
import { Collection, CopyDocument, Download } from '@element-plus/icons-vue'
import { ElButton, ElMessage, ElTag } from 'element-plus'
import MarkdownIt from 'markdown-it'
import { getCitation } from '../api/knowledge'
import { useAuthStore } from '../stores/auth'
import QuickFarmEvent from './QuickFarmEvent.vue'

const props = defineProps({ answer: String, sources: Array, actions: Boolean, truncated: Boolean, hideQuickEvent:Boolean,
  continuingDisabled: Boolean, grounded: {type:Boolean,default:undefined}, streaming:Boolean, fieldId:Number, areaMu:Number,
  eventHost:String, fieldName:String })
const emit = defineEmits(['continue'])
const auth=useAuthStore()
const eventOpen=ref(false), eventDefaults=ref(null)
const canWrite=computed(()=>props.fieldId&&(!auth.enabled||['ADMIN','OPERATOR'].includes(auth.user?.role)))
function useAdvice() {
  const plain=props.answer.replace(/\[\d+\]|[#*`]/g,'').trim()
  const first=plain.split(/[。！!？?\n]+/).find(line=>line.trim().length>=8)??plain
  const hint=first.replace(/^\s*(?:\d+[.)、]|[-•])\s*/,'').replace(/^(建议|应|可|请|先|需要)\s*/,'')
  const type=/^(灌溉|浇水|补水|滴灌)/.test(hint)?'irrigate'
    :/^(追肥|施肥|补肥)/.test(hint)?'fertilize'
      :/^(播种|下种)/.test(hint)?'sow':/^(采收|收获)/.test(hint)?'harvest':'inspect'
  eventDefaults.value={eventType:type,remark:'AI 建议摘要，请按实际作业核实后保存。\n'+first.slice(0,240)}
  eventOpen.value=true
}
const uniqueSources = computed(() => {
  const ids = new Set()
  return (props.sources ?? []).filter(source => {
    if (ids.has(source.chunkId)) return false
    ids.add(source.chunkId)
    return true
  })
})
const preview = ref(null)
const dialog = ref(null)
let request = 0
let opener

const markdown = new MarkdownIt({html:false,linkify:false}).disable(['link','image','autolink','reference'])
function citedSource(number) {
  return uniqueSources.value.find((source,index) => (source.citationNumber ?? index + 1) === Number(number))
}
markdown.renderer.rules.text = (tokens,index) => markdown.utils.escapeHtml(tokens[index].content)
  .replace(/\[(\d{1,3})\]|【资料\s*(\d{1,3})】/g,(mark,index,refNumber)=>{
    const number = index ?? refNumber
    return citedSource(number)&&!props.streaming
    ? '<button type="button" class="inline-citation" aria-label="查看引用 '+number+'" aria-haspopup="dialog" data-citation="'+number+'">'+mark+'</button>' : mark
  })
const sectionHeading = /^(?:#{1,6}[ \t]+)?(?:\*\*)?(判断依据|本周建议)[:：]?(?:\*\*)?[:：]?[ \t]*$/gm
const rendered = computed(() => {
  let answer = props.streaming ? props.answer.replace(/【资料\s*\d+】/g,'') : props.answer
  if (props.eventHost === '#copilot-drawer') {
    const organized = answer.replace(sectionHeading, '\n\n**$1**\n')
    if (organized !== answer) {
      answer = organized.trimStart().replace(/^[^\n]+/, line => /^(?:\*\*|#|[-*] )/.test(line) ? line : '**'+line+'**')
    }
  }
  return markdown.render(answer)
})
const sourceLabel = source => '《'+source.sourceTitle+'》'+(source.sectionTitle?' · '+source.sectionTitle:'')
function inlineCitation(event) {
  const target=event.target.closest('button.inline-citation')
  const source=target && citedSource(target.dataset.citation)
  if(source) open(source,target)
}

async function open(source, target) {
  if (!source || !dialog.value || dialog.value.open) return
  opener = target
  dialog.value.showModal()
  const current = ++request
  preview.value = { title: sourceLabel(source), loading: true }
  try {
    const citation = await getCitation(source.chunkId)
    if (current === request) preview.value = {
      title: sourceLabel(source), content: citation.content,
      metadata: citation.metadata, documentId: citation.documentId,
    }
  } catch (error) {
    if (current === request) preview.value = { title: sourceLabel(source),
      error: error.response?.data?.msg || '暂时无法读取引用原文。' }
  }
}

async function copy() {
  try {
    await navigator.clipboard.writeText(props.answer)
    ElMessage.success('建议已复制')
  } catch { ElMessage.error('复制失败，可以选中回答手动复制') }
}
function exportMarkdown() {
  const citations=uniqueSources.value.map(source=>'- '+sourceLabel(source))
  const markdown=['# 农艺建议',props.answer,...(citations.length?['## 引用资料',citations.join('\n')]:[])].join('\n\n')
  const url=URL.createObjectURL(new Blob([markdown],{type:'text/markdown;charset=utf-8'}))
  const link=document.createElement('a')
  link.href=url
  link.download='农艺建议.md'
  link.click()
  setTimeout(()=>URL.revokeObjectURL(url),1000)
}
function restoreFocus() {
  request++
  preview.value = null
  opener?.focus()
}
</script>

<template>
  <div class="answer-content">
    <p v-if="!streaming&&(grounded===false||(!uniqueSources.length && eventHost !== '#copilot-drawer'))" class="answer-confidence" role="status">
      缺少可核验的知识库引用，请核实后再用于田间决策。
    </p>
    <div class="answer-markdown" :class="{'is-streaming':streaming}" v-html="rendered" @click="inlineCitation" />
    <div v-if="uniqueSources.length" class="answer-citations" aria-label="引用资料">
      <button v-for="source in uniqueSources" :key="source.chunkId" type="button" aria-haspopup="dialog"
        @click="open(source, $event.currentTarget)"><Collection aria-hidden="true" />{{ sourceLabel(source) }}</button>
      <dialog ref="dialog" class="citation-dialog" aria-label="引用原文" @cancel.stop @close.stop="restoreFocus">
        <section v-if="preview" class="citation-preview">
          <header><strong>{{ preview.title }}</strong>
            <div v-if="preview.metadata" class="citation-tags">
              <el-tag v-if="preview.metadata.category" size="small">{{ preview.metadata.category }}</el-tag>
              <el-tag v-if="preview.metadata.growthStage" size="small" type="warning">{{ preview.metadata.growthStage }}</el-tag>
            </div>
          </header>
          <p v-if="preview.loading" role="status">正在读取原文…</p>
          <p v-else-if="preview.error" role="alert">{{ preview.error }}</p>
          <p v-else>{{ preview.content }}</p>
          <footer class="answer-tools">
            <el-button size="small" @click="dialog.close()">收起原文</el-button>
            <a v-if="preview.documentId" :href="`#/knowledge/chunks?documentId=${preview.documentId}`"
              target="_blank" rel="noopener">在知识库中查看整篇文档</a>
          </footer>
        </section>
      </dialog>
    </div>
    <div v-if="actions" class="answer-tools">
      <el-button link type="primary" :icon="CopyDocument" @click="copy">复制建议</el-button>
      <el-button link type="primary" :icon="Download" @click="exportMarkdown">导出 Markdown</el-button>
      <slot name="tools" />
      <el-button v-if="canWrite && !hideQuickEvent" link type="primary" @click="useAdvice">转为农事记录</el-button>
      <a v-if="canWrite" :href="'#/patrol/missions?fieldId='+fieldId+'&draft=1'">创建巡田任务</a>
    </div>
    <QuickFarmEvent v-if="eventOpen" v-model="eventOpen" :field-id="fieldId" :area-mu="areaMu"
      :field-name="fieldName" :defaults="eventDefaults" :append-to="eventHost" />
    <div v-if="truncated" class="answer-continuation">
      <span role="status">回答较长已自动收尾</span>
      <el-button link type="primary" :disabled="continuingDisabled" @click="emit('continue')">继续补充</el-button>
    </div>
  </div>
</template>

<style>
.rag-stage { display:flex; gap:8px; align-items:center; width:fit-content; padding:4px 10px; font-size:.82rem;
  color:#156144; background:#edf7ef; border:1px solid #cde7d7; border-radius:999px; margin:0 0 8px; }
.rag-stage span { font-weight:600; }
</style>
<style scoped>
.answer-tools,.citation-tags { display:flex; align-items:center; flex-wrap:wrap; gap:6px 12px; margin-top:8px; }
.answer-tools a { color:#156144; font-size:.84rem; }
.answer-tools .el-button + .el-button { margin-left:0; }
.answer-continuation { display:flex; align-items:center; flex-wrap:wrap; gap:4px 12px;
  margin-top:8px; color:#4e6758; font-size:.84rem; animation:citation-enter 160ms ease-out; }
.answer-continuation .el-button { min-height:24px; transition:transform 140ms ease; }
.answer-continuation .el-button:active:not(:disabled) { transform:scale(.97); }
.answer-markdown { line-height:1.65; }
.answer-markdown :deep(p) { margin:0 0 .6rem; }
.answer-markdown :deep(strong) { color:#124c35; font-weight:700; }
.answer-markdown :deep(:is(ol, ul)) { margin:.25rem 0 .8rem; padding-inline-start:1.35rem; }
.answer-markdown :deep(li + li) { margin-top:.25rem; }
.answer-markdown :deep(li > p) { margin-bottom:0; }
.answer-markdown :deep(> :last-child) { margin-bottom:0; }
:global(.is-dark .answer-markdown strong) { color:#b2f2c8; }
.answer-markdown :deep(table) { border-collapse:collapse; max-width:100%; overflow-wrap:anywhere; }
.answer-markdown :deep(:is(td,th)) { border:1px solid #d5e0d9; padding:.35rem .55rem; }
.answer-markdown :deep(pre) { white-space:pre-wrap; overflow-wrap:anywhere; }
.answer-markdown :deep(button.inline-citation) {
  position:relative; display:inline-block; padding:1px 5px; margin:0 2px; min-height:auto;
  border:1px solid #c6dfd0; border-radius:5px; background:#e6f3eb; color:#145b40;
  font-size:.72rem; line-height:1.3; vertical-align:1px; white-space:nowrap; cursor:pointer;
}
.answer-markdown :deep(button.inline-citation:focus-visible) { outline:2px solid currentColor; outline-offset:2px; }
:global(.is-dark .answer-markdown button.inline-citation) { background:#224935; border-color:#3b6a52; color:#b2f2c8; }
.answer-confidence { padding:8px 12px; background:#fff4dc; color:#713f12; border-radius:8px; }
.answer-markdown.is-streaming::after { display:inline-block; content:''; width:2px; height:1em; background:#156144; animation:stream-caret 1s steps(2,start) infinite; }
@keyframes stream-caret { to { opacity:0; } }
@media (prefers-reduced-motion:reduce) { .answer-markdown.is-streaming::after { animation:none; } }
@media (pointer:coarse) { .answer-markdown :deep(button.inline-citation::after) { content:''; position:absolute; inset:-13px 0; } }
.answer-citations { display: flex; flex-wrap: wrap; gap: .5rem; margin-top: .8rem; }
.answer-citations > button { display: inline-flex; align-items: center; gap: .35rem; min-height: 32px;
  padding: .2rem .65rem; border: 1px solid #c9ded1; border-radius: 24px; color: #156144; cursor: pointer; }
.answer-citations > button { background: #f4f7f5; text-align: left; font: inherit; }
.answer-citations > button svg { width: 1em; height: 1em; flex: none; }
.citation-dialog { width: min(620px, calc(100% - 32px)); padding: 0;
  border: 1px solid #e5ece8; border-radius: 16px; color: #183a2d; background: #fff; }
.citation-dialog::backdrop { background: rgb(12 28 21 / 45%); }
.citation-dialog[open] { animation: citation-enter 160ms ease-out; }
.citation-preview { padding: 20px; }
.citation-preview p { white-space: pre-wrap; overflow-wrap: anywhere; max-height: 55dvh; overflow-y: auto; }
@keyframes citation-enter { from { opacity: 0; transform: translateY(6px); } }
@media (prefers-reduced-motion: reduce) {
  .citation-dialog[open], .answer-continuation { animation:none; }
  .answer-continuation .el-button { transition:none; transform:none !important; }
}
@media (pointer: coarse) { .answer-citations > button, .answer-continuation .el-button { min-height:44px; } }
</style>
