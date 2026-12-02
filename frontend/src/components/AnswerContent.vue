<script setup>
import { computed, ref } from 'vue'
import { Collection } from '@element-plus/icons-vue'
import { getCitation } from '../api/knowledge'

const props = defineProps({ answer: String, sources: Array })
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
    }
  } catch (error) {
    if (current === request) preview.value = { title: source.sourceTitle,
      error: error.response?.data?.msg || '暂时无法读取引用原文。' }
  }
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
          <header><strong>{{ preview.title }}</strong></header>
          <p v-if="preview.loading" role="status">正在读取原文…</p>
          <p v-else-if="preview.error" role="alert">{{ preview.error }}</p>
          <p v-else>{{ preview.content }}</p>
          <el-button size="small" @click="dialog.close()">收起原文</el-button>
        </section>
      </dialog>
    </div>
  </div>
</template>

<style scoped>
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
@media (prefers-reduced-motion: reduce) { .citation-dialog[open] { animation: none; } }
@media (pointer: coarse) { .answer-citations > button { min-height: 44px; } }
</style>
