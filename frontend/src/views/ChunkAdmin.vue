<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import { deleteChunk, getChunks, importChunks, importKnowledgeFile, insertChunk, updateChunk } from '../api/knowledge'

const chunks = ref([])
const total = ref(0)
const page = ref(0)
const loading = ref(false)
const uploading = ref(false)
const saving = ref(false)
const editor = ref(false)
const report = ref(null)
const error = ref('')
const adminToken = ref('')
const needsKey = ref(false)
const formError = ref('')
const notice = ref('')
const csvInput = ref(null)
const documentInput = ref(null)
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
    const result = await getChunks(value, adminToken.value, filters)
    if (request === loadRequest) {
      needsKey.value = false
      error.value = ''
      chunks.value = result.content
      total.value = result.totalElements
      page.value = value
    }
  } catch (failure) {
    if (request === loadRequest) {
      needsKey.value = failure.response?.status === 401
      error.value = failure.response?.data?.msg || '无法读取知识片段。'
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

async function upload(event, kind) {
  const file = event.target.files?.[0]
  if (!file) return
  uploading.value = true
  report.value = null
  error.value = ''
  notice.value = ''
  try {
    if (kind === 'csv') {
      report.value = await importChunks(file, adminToken.value)
      notice.value = `成功导入 ${report.value.successCount} 条，失败 ${report.value.failureCount} 条`
    } else {
      report.value = await importKnowledgeFile(file, adminToken.value)
      notice.value = `成功写入 ${report.value.successCount} 个知识片段，${report.value.failedFiles} 个文件需处理`
    }
    await load(0)
  } catch (failure) {
    error.value = failure.response?.data?.msg || '文件导入失败。'
  } finally {
    event.target.value = ''
    uploading.value = false
  }
}

const csvTemplate = 'data:text/csv;charset=utf-8,' + encodeURIComponent('\ufeffsourceTitle,content,category,variety,growthStage\n')
</script>

<template>
  <main class="knowledge-workspace knowledge-admin">
    <header class="knowledge-heading">
      <div><h1>知识库管理</h1><p>录入农技资料，供智能问答检索与引用。</p></div>
      <div class="knowledge-field">
        <a :href="csvTemplate" class="report-link" download="knowledge-template.csv">下载 CSV 模板</a>
        <button type="button" class="knowledge-secondary" :disabled="uploading || needsKey" @click="csvInput.click()">
          上传 CSV
        </button>
        <input ref="csvInput" type="file" accept=".csv,text/csv" aria-label="上传知识 CSV" hidden @change="upload($event, 'csv')">
        <button type="button" class="knowledge-secondary" :disabled="uploading || needsKey" @click="documentInput.click()">
          {{ uploading ? '正在导入…' : '导入文件' }}
        </button>
        <input ref="documentInput" type="file" accept=".pdf,.docx,.txt,.md,.csv,.zip"
          aria-label="导入知识文件" hidden @change="upload($event, 'file')">
        <button type="button" class="knowledge-primary" :disabled="needsKey || uploading" @click="showEditor()">录入知识</button>
      </div>
    </header>
    <p>文件导入支持 PDF、Word（.docx）、TXT、Markdown、CSV 和 ZIP，单次最多 20 MB。</p>
    <form v-if="needsKey" class="admin-key-form" @submit.prevent="load(0)">
      <label for="knowledge-admin-key">管理密钥</label>
      <input id="knowledge-admin-key" v-model="adminToken" type="password" autocomplete="off" required>
      <button type="submit" class="knowledge-secondary">解锁知识库</button>
    </form>
    <p v-if="notice" class="knowledge-success" role="status">{{ notice }}</p>
    <p v-if="error" class="knowledge-error" role="alert">{{ error }}</p>
    <ul v-if="report?.failures?.length" class="import-errors">
      <li v-for="failure in report.failures" :key="failure.row">第 {{ failure.row }} 行 · {{ failure.message }}</li>
    </ul>
    <ul v-if="report?.files?.length" class="file-import-results" aria-label="文件导入明细">
      <li v-for="(result, index) in report.files" :key="index" :class="{ warning: result.message }">
        {{ result.name }} · 已写入 {{ result.imported }} 个片段<span v-if="result.message"> · {{ result.message }}</span>
      </li>
    </ul>
    <form v-if="!needsKey" class="chunk-filters" @submit.prevent="load(0)">
      <el-input v-model="filters.keyword" clearable aria-label="关键词" placeholder="标题或正文" />
      <el-input v-model="filters.category" clearable aria-label="分类筛选" placeholder="分类" />
      <el-input v-model="filters.variety" clearable aria-label="品种筛选" placeholder="品种" />
      <el-input v-model="filters.growthStage" clearable aria-label="生育期筛选" placeholder="生育期" />
      <el-button native-type="submit" type="primary" :loading="loading">搜索</el-button>
    </form>
    <section class="chunk-panel" aria-label="知识片段列表">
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
      <el-pagination v-if="total > 20" small layout="prev, pager, next" :page-size="20"
        :current-page="page + 1" :total="total" @current-change="load($event - 1)" />
    </section>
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
.file-import-results { margin: 0; padding: 5px 22px; color: var(--pine); font-size: .9rem; }
.file-import-results li + li { margin-top: 5px; }
.file-import-results .warning { color: #87372e; }
</style>
