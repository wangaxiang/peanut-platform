<script setup>
import { computed, ref } from 'vue'
import { Collection, CopyDocument, Download } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { getCitation } from '../api/knowledge'

const props = defineProps({ answer: String, sources: Array, actions: Boolean, truncated: Boolean, continuingDisabled: Boolean })
const emit = defineEmits(['continue'])
const uniqueSources = computed(() => {
  const titles = new Set()
  return (props.sources ?? []).filter(source => {
    const key = source.sourceTitle?.trim() || source.chunkId
    if (titles.has(key)) return false
    titles.add(key)
    return true
  })
})
const preview = ref(null)
const dialog = ref(null)
let request = 0
let opener

const blocks = computed(() => {
  const result = []
  for (const raw of props.answer.split(/\r?\n/)) {
    const line = raw.trim()
    if (!line) continue
    const item = line.match(/^(?:(\d+)[.)、]\s*|[-*•]\s+)(.+)$/)
    const kind = item ? (item[1] ? 'ol' : 'ul') : 'p'
    const text = item ? item[2] : line.replace(/^#{1,6}\s+/, '')
    const previous = result.at(-1)
    if (kind !== 'p' && previous?.kind === kind) previous.lines.push(text)
    else result.push({ kind, lines: [text], start: item?.[1] })
  }
  return result
})

const parts = text => text.split(/(\*\*[^*]+\*\*)/)

async function open(source, event) {
  opener = event.currentTarget
  dialog.value.showModal()
  const current = ++request
  preview.value = { title: source.sourceTitle, loading: true }
  try {
    const citation = await getCitation(source.chunkId)
    if (current === request) preview.value = {
      title: citation.sourceTitle || source.sourceTitle, content: citation.content,
      metadata: citation.metadata, documentId: citation.documentId,
    }
  } catch (error) {
    if (current === request) preview.value = { title: source.sourceTitle,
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
  const citations=uniqueSources.value.map(source=>'- '+source.sourceTitle)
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
    <component :is="block.kind" v-for="(block, index) in blocks" :key="index"
      :start="block.kind === 'ol' ? Number(block.start) : undefined">
      <template v-if="block.kind === 'p'">
        <template v-for="(part, i) in parts(block.lines[0])" :key="i">
          <strong v-if="i % 2">{{ part.slice(2, -2) }}</strong><template v-else>{{ part }}</template>
        </template>
      </template>
      <li v-for="(line, j) in (block.kind === 'p' ? [] : block.lines)" :key="j">
        <template v-for="(part, i) in parts(line)" :key="i">
          <strong v-if="i % 2">{{ part.slice(2, -2) }}</strong><template v-else>{{ part }}</template>
        </template>
      </li>
    </component>
    <div v-if="uniqueSources.length" class="answer-citations" aria-label="引用资料">
      <button v-for="source in uniqueSources" :key="source.chunkId" type="button" aria-haspopup="dialog"
        @click="open(source, $event)"><Collection aria-hidden="true" />{{ source.sourceTitle }}</button>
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
    </div>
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
.answer-content :is(ol, ul) { margin: .5rem 0; padding-inline-start: 1.4rem; }
.answer-content li + li, .answer-content p + p { margin-top: .4rem; }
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
