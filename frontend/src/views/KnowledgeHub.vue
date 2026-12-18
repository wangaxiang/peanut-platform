<script setup>
import { computed, defineAsyncComponent } from 'vue'
import { useAuthStore } from '../stores/auth'
import KnowledgeChat from './KnowledgeChat.vue'

const ChunkAdmin = defineAsyncComponent(() => import('./ChunkAdmin.vue'))
const props = defineProps({ fieldId: Number, fields: Array, route: String })
const emit = defineEmits(['open-agent'])
const auth = useAuthStore()
const canManage = computed(() => !auth.enabled || auth.user?.role === 'ADMIN')
const chunks = computed(() => props.route.split('?')[0] === '#/knowledge/chunks')
const citation = computed(() => {
  const id = Number(new URLSearchParams(props.route.split('?')[1]).get('documentId'))
  return chunks.value && Number.isSafeInteger(id) && id > 0
})
const query = computed(() => props.fieldId ? '?fieldId=' + props.fieldId : '')
</script>

<template>
  <div class="knowledge-hub" :class="{ 'is-reading': !chunks }">
    <header class="bp-page-bar">
      <h1>农技知识库</h1>
      <nav class="kb-switch" aria-label="农技知识库视图">
        <a :href="'#/knowledge' + query" :aria-current="!chunks ? 'page' : undefined">文献问答与周报</a>
        <a v-if="canManage" :href="'#/knowledge/chunks' + query"
          :aria-current="chunks && !citation ? 'page' : undefined">资料库管理</a>
      </nav>
    </header>
    <KnowledgeChat v-if="!chunks" :field-id="fieldId" :fields="fields" :route="route"
      @open-agent="emit('open-agent', $event)" />
    <ChunkAdmin v-else-if="canManage || citation" :key="citation" :route="route" />
    <a v-else :href="'#/knowledge' + query">当前账号无资料管理权限，返回文献问答与周报</a>
  </div>
</template>
