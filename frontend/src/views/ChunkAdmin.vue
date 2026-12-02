<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElIcon, ElMessageBox, ElRadioButton, ElRadioGroup, ElTag } from 'element-plus'
import { DataAnalysis, Document, Picture, Search, Tickets, UploadFilled } from '@element-plus/icons-vue'
import KnowledgeImportDrawer from '../components/KnowledgeImportDrawer.vue'
import KnowledgeRetrieveDrawer from '../components/KnowledgeRetrieveDrawer.vue'
import { deleteChunk, deleteDocument, getChunks, getDocumentChunks, getDocuments, insertChunk, renameDocument, updateChunk } from '../api/knowledge'

const chunks = ref([])
const total = ref(0)
const page = ref(0)
const loading = ref(false)
const view = ref('documents')
const documents = ref([])
const selectedDocument = ref(null)
const documentKeyword = ref('')
const importOpen = ref(false)
const searchOpen = ref(false)
const formatIcons = { xlsx: Tickets, xls: Tickets, csv: Tickets, jpg: Picture, jpeg: Picture, png: Picture, webp: Picture }
const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
const saving = ref(false)
const editor = ref(false)
const error = ref('')
const adminToken = ref('')
const needsKey = ref(false)
const formError = ref('')
const notice = ref('')
const form = reactive({ sourceTitle: '', content: '', category: '', variety: '', growthStage: '' })
const filters = reactive({ keyword: '', category: '', variety: '', growthStage: '' })
const metadataKeys = ['category', 'variety', 'growthStage']
const editing = ref(null)
const deleting = ref(false)
let loadRequest = 0

onMounted(() => load(0))

async function load(value) {
  const request = ++loadRequest
  loading.value = true
  try {
    const result = view.value === 'documents'
      ? await getDocuments(value, adminToken.value, documentKeyword.value)
      : selectedDocument.value
        ? await getDocumentChunks(selectedDocument.value.id, value, adminToken.value)
        : await getChunks(value, adminToken.value, filters)
    if (request === loadRequest) {
      needsKey.value = false
      error.value = ''
      if (view.value === 'documents') documents.value = result.content
      else chunks.value = result.content
      total.value = result.totalElements
      page.value = value
    }
  } catch (failure) {
    if (request === loadRequest) {
      needsKey.value = failure.response?.status === 401
      error.value = failure.response?.data?.msg || '无法读取知识库。'
    }
  } finally {
    if (request === loadRequest) loading.value = false
  }
}

function showEditor(chunk = null) {
  editing.value = chunk
  form.sourceTitle = chunk?.sourceTitle || ''
  form.content = chunk?.content || ''
  for (const key of metadataKeys) form[key] = chunk?.metadata?.[key] || ''
  formError.value = ''
  editor.value = true
}

async function save() {
  if (!form.sourceTitle.trim() || !form.content.trim() || saving.value) return
  saving.value = true
  formError.value = ''
  try {
    const chunk = editing.value
    const metadata = { ...chunk?.metadata }
    for (const key of metadataKeys) {
      if (form[key].trim()) metadata[key] = form[key].trim()
      else delete metadata[key]
    }
    const payload = { sourceTitle: form.sourceTitle.trim(), content: form.content.trim(), metadata }
    if (chunk) await updateChunk(chunk.id, payload, adminToken.value)
    else await insertChunk(payload, adminToken.value)
    editor.value = false
    error.value = ''
    notice.value = chunk ? '知识片段已更新' : '知识片段已录入'
    await load(0)
  } catch (failure) {
    formError.value = failure.response?.data?.msg || '知识片段保存失败。'
  } finally {
    saving.value = false
  }
}

async function remove(chunk) {
  if (deleting.value) return
  deleting.value = true
  const confirmed = await ElMessageBox.confirm(`删除「${chunk.sourceTitle || '未命名资料'}」？`, '确认删除', {
    type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消',
  }).then(() => true, () => false)
  try {
    if (!confirmed) return
    await deleteChunk(chunk.id, adminToken.value)
    notice.value = '知识片段已删除'
    await load(chunks.value.length === 1 && page.value > 0 ? page.value - 1 : page.value)
  } catch (failure) {
    error.value = failure.response?.data?.msg || '无法删除知识片段。'
  } finally {
    deleting.value = false
  }
}

function changeView(next) {
  view.value = next
  selectedDocument.value = null
  chunks.value = []
  total.value = 0
  load(0)
}

function inspect(doc) {
  view.value = 'chunks'
  selectedDocument.value = doc
  chunks.value = []
  total.value = 0
  load(0)
}

async function rename(doc) {
  const response = await ElMessageBox.prompt('新标题将同步到该文档的全部切片。', '重命名文档', {
    inputValue: doc.title, inputValidator: value => Boolean(value?.trim()) && value.trim().length <= 200,
    inputErrorMessage: '请输入 1 至 200 字', confirmButtonText: '保存标题', cancelButtonText: '取消',
  }).catch(() => null)
  if (!response) return
  try {
    await renameDocument(doc.id, response.value.trim(), adminToken.value)
    notice.value = '文档标题已更新'
    await load(page.value)
  } catch (failure) {
    error.value = failure.response?.data?.msg || '无法重命名文档。'
  }
}

async function removeWhole(doc) {
  const confirmed = await ElMessageBox.confirm(`删除「${doc.title}」及其包含的 ${doc.chunkCount} 个切片？`,
    '删除整篇文档', { type: 'warning', confirmButtonText: '删除文档与切片', cancelButtonText: '取消' })
    .then(() => true, () => false)
  if (!confirmed) return
  try {
    await deleteDocument(doc.id, adminToken.value)
    notice.value = '文档及其切片已删除'
    await load(documents.value.length === 1 && page.value > 0 ? page.value - 1 : page.value)
  } catch (failure) {
    error.value = failure.response?.data?.msg || '无法删除文档。'
  }
}

function imported({ written, skipped }) {
  notice.value = `已写入 ${written} 个切片 · 跳过 ${skipped} 个重复切片`
  changeView('documents')
}
</script>

<template>
  <main class="knowledge-workspace knowledge-admin">
    <header class="knowledge-heading">
      <div><h1>知识库管理</h1><p>录入农技资料，供智能问答检索与引用。</p></div>
      <div class="knowledge-field studio-header-actions">
        <el-button :icon="DataAnalysis" :disabled="needsKey" @click="searchOpen = true">检索命中测试沙盒</el-button>
        <el-button :icon="UploadFilled" type="primary" :disabled="needsKey" @click="importOpen = true">智能导入中心</el-button>
      </div>
    </header>
    <form v-if="needsKey" class="admin-key-form" @submit.prevent="load(0)">
      <label for="knowledge-admin-key">管理密钥</label>
      <input id="knowledge-admin-key" v-model="adminToken" type="password" autocomplete="off" required>
      <button type="submit" class="knowledge-secondary">解锁知识库</button>
    </form>
    <p v-if="notice" class="knowledge-success" role="status">{{ notice }}</p>
    <p v-if="error" class="knowledge-error" role="alert">{{ error }}</p>
    <div class="studio-toolbar" v-if="!needsKey">
      <el-radio-group :model-value="view" @change="changeView" aria-label="知识库管理视图">
        <el-radio-button value="documents">按文档管理</el-radio-button>
        <el-radio-button value="chunks">按切片明细</el-radio-button>
      </el-radio-group>
      <el-button v-if="view === 'chunks'" :icon="Document" @click="showEditor()">录入知识片段</el-button>
      <form v-else class="document-search" @submit.prevent="load(0)">
        <el-input v-model="documentKeyword" clearable aria-label="文档标题" placeholder="搜索文档标题" />
        <el-button native-type="submit" :icon="Search" :loading="loading">搜索</el-button>
      </form>
    </div>
    <div v-if="selectedDocument" class="studio-toolbar">
      <el-button text @click="changeView('documents')">返回文档列表</el-button>
      <strong>{{ selectedDocument.title }}</strong>
    </div>
    <form v-if="!needsKey && view === 'chunks' && !selectedDocument" class="chunk-filters" @submit.prevent="load(0)">
      <el-input v-model="filters.keyword" clearable aria-label="关键词" placeholder="标题或正文" />
      <el-input v-model="filters.category" clearable aria-label="分类筛选" placeholder="分类" />
      <el-input v-model="filters.variety" clearable aria-label="品种筛选" placeholder="品种" />
      <el-input v-model="filters.growthStage" clearable aria-label="生育期筛选" placeholder="生育期" />
      <el-button native-type="submit" type="primary" :loading="loading">搜索</el-button>
    </form>
    <section v-if="!needsKey && view === 'documents'" class="chunk-panel" aria-label="文档列表">
      <div class="chunk-table-wrap">
        <table class="chunk-table document-table">
          <caption>文档 <span>{{ total }} 篇</span></caption>
          <thead><tr><th>文档标题</th><th>切片数</th><th>主要标签</th><th>导入时间</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-if="!documents.length"><td colspan="5">{{ loading ? '正在加载…' : '暂无文档' }}</td></tr>
            <tr v-for="doc in documents" :key="doc.id">
              <td><div class="document-identity">
                <span class="document-icon"><el-icon><component :is="formatIcons[doc.format] || Document" /></el-icon></span>
                <span><strong>{{ doc.title }}</strong><small>{{ { legacy: '历史资料', manual: '手动录入', url: '网页' }[doc.format] || doc.format.toUpperCase() }}</small></span>
              </div></td>
              <td>{{ doc.chunkCount }}</td>
              <td><div class="document-tags">
                <el-tag v-if="doc.category" effect="plain" round>{{ doc.category }}</el-tag>
                <el-tag v-if="doc.growthStage" effect="plain" type="warning" round>{{ doc.growthStage }}</el-tag>
                <span v-if="!doc.category && !doc.growthStage">—</span>
              </div></td>
              <td class="document-date">{{ dateFormat.format(new Date(doc.createdAt)) }}</td>
              <td class="document-actions">
                <el-button link type="primary" @click="inspect(doc)">查看切片</el-button>
                <el-button link type="primary" @click="rename(doc)">重命名</el-button>
                <el-button link type="danger" @click="removeWhole(doc)">删除文档</el-button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <el-pagination v-if="total > 20" size="small" layout="prev, pager, next" :page-size="20"
        :current-page="page + 1" :total="total" @current-change="load($event - 1)" />
    </section>
    <section v-if="!needsKey && view === 'chunks'" class="chunk-panel" aria-label="知识片段列表">
      <div class="chunk-table-wrap">
        <table class="chunk-table">
          <caption>知识片段 <span>{{ total }} 条</span></caption>
          <thead><tr><th>来源标题</th><th>分类</th><th>品种</th><th>生育期</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-if="!chunks.length"><td colspan="5">{{ loading ? '正在加载…' : '暂无知识片段' }}</td></tr>
            <tr v-for="chunk in chunks" :key="chunk.id">
              <td><strong>{{ chunk.sourceTitle || '未命名资料' }}</strong><p>{{ chunk.content }}</p></td>
              <td>{{ chunk.metadata?.category || '—' }}</td>
              <td>{{ chunk.metadata?.variety || '—' }}</td>
              <td>{{ chunk.metadata?.growthStage || '—' }}</td>
              <td>
                <el-button link type="primary" @click="showEditor(chunk)">编辑</el-button>
                <el-button link type="danger" :disabled="deleting" @click="remove(chunk)">删除</el-button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <el-pagination v-if="total > 20" size="small" layout="prev, pager, next" :page-size="20"
        :current-page="page + 1" :total="total" @current-change="load($event - 1)" />
    </section>
    <KnowledgeImportDrawer v-model="importOpen" :token="adminToken" @complete="imported" />
    <KnowledgeRetrieveDrawer v-model="searchOpen" :token="adminToken" />
    <el-dialog v-model="editor" :title="editing ? '编辑知识片段' : '录入知识'" width="min(560px, calc(100vw - 32px))"
      append-to-body :close-on-click-modal="false" :close-on-press-escape="!saving" :show-close="!saving">
      <form class="dialog-form" @submit.prevent="save">
        <label for="chunk-title">来源标题 <span class="required">*</span></label>
        <el-input id="chunk-title" v-model="form.sourceTitle" maxlength="200" />
        <label for="chunk-body">资料正文 <span class="required">*</span></label>
        <el-input id="chunk-body" v-model="form.content" type="textarea" :rows="4" maxlength="5000" />
        <div class="form-pair">
          <div><label for="chunk-category">分类</label><el-input id="chunk-category" v-model="form.category" /></div>
          <div><label for="chunk-variety">品种</label><el-input id="chunk-variety" v-model="form.variety" /></div>
        </div>
        <label for="chunk-stage">生育期</label>
        <el-input id="chunk-stage" v-model="form.growthStage" />
        <p v-if="formError" class="knowledge-error" role="alert">{{ formError }}</p>
        <div class="dialog-actions">
          <el-button :disabled="saving" @click="editor = false">取消</el-button>
          <el-button native-type="submit" type="primary" :loading="saving"
            :disabled="!form.sourceTitle.trim() || !form.content.trim()">保存资料</el-button>
        </div>
      </form>
    </el-dialog>
  </main>
</template>
<style scoped>
.chunk-filters { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)) auto; gap: 8px; }
@media (max-width: 700px) { .chunk-filters { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
.studio-toolbar, .studio-header-actions, .document-search, .document-tags, .document-identity {
  display: flex; align-items: center; flex-wrap: wrap; gap: 8px;
}
.studio-toolbar { justify-content: space-between; }
.document-search { flex-wrap: nowrap; }
.document-identity { flex-wrap: nowrap; gap: 12px; }
.document-identity small { display: block; margin-top: 2px; color: #586b64; }
.document-icon { display: grid; place-items: center; flex: 0 0 36px; height: 36px; border-radius: 10px; background: #eaf4ee; color: #156144; }
.document-date, .document-actions { white-space: nowrap; }
.document-table td:first-child { width: 39%; }
.document-table td { vertical-align: middle; }
@media (max-width: 600px) {
  .studio-header-actions .el-button, .studio-toolbar .el-button { min-height: 44px; }
}
</style>
