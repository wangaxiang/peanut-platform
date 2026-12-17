<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElCheckbox, ElIcon, ElMessage, ElMessageBox, ElRadioButton, ElRadioGroup, ElTag } from 'element-plus'
import { DataAnalysis, Document, Picture, Search, Tickets, UploadFilled } from '@element-plus/icons-vue'
import { tableTime } from '../composables/tableTime'
import KnowledgeImportDrawer from '../components/KnowledgeImportDrawer.vue'
import KnowledgeRetrieveDrawer from '../components/KnowledgeRetrieveDrawer.vue'
import { deleteChunk, deleteDocument, deleteDocuments, getCitation, getCitedDocument, getChunks, getDocumentChunks,
  getDocuments, insertChunk, reembedChunk, renameDocument, setChunkEnabled, setDocumentEnabled, updateChunk } from '../api/knowledge'

const chunks = ref([])
const total = ref(0)
const page = ref(0)
const loading = ref(false)
const props = defineProps({ route: String })
const linkedId = computed(() => {
  const id = Number(new URLSearchParams(props.route?.split('?')[1]).get('documentId'))
  return Number.isSafeInteger(id)&&id>0 ? id : null
})
const readOnly = computed(() => linkedId.value !== null)
const view = ref('documents')
const categories=['栽培技术','水肥管理','病虫害防治','气象防灾','品种特性']
const stages=['苗期','花针期','结荚期','饱果期','收获期']
const formats=Object.fromEntries([
  ...'pdf docx doc txt md rtf xlsx xls csv json jsonl pptx html htm jpg jpeg png webp zip'.split(' ').map(value=>[value,value.toUpperCase()]),
  ['manual','手动录入'],['url','网页'],['legacy','历史资料'],
])
const documentFilters=reactive({keyword:'',category:'',format:''})
const checked=ref([])
const documents = ref([])
const selectedDocument = ref(null)
const importOpen = ref(false)
const searchOpen = ref(false)
const formatIcons = { xlsx: Tickets, xls: Tickets, csv: Tickets, jpg: Picture, jpeg: Picture, png: Picture, webp: Picture }
const saving = ref(false)
const editor = ref(false)
const error = ref('')
const adminToken = ref('')
const needsKey = ref(false)
const formError = ref('')
const changing=ref(false)
function notice(message) { ElMessage({message,type:'success',showClose:true,duration:4000}) }
const form = reactive({ sourceTitle: '', content: '', category: '', variety: '', growthStage: '' })
const filters = reactive({ keyword: '', category: '', variety: '', growthStage: '' })
const metadataKeys = ['category', 'variety', 'growthStage']
const editing = ref(null)
const deleting = ref(false)
let loadRequest = 0

watch(linkedId, () => {
  view.value = readOnly.value?'chunks':'documents'
  selectedDocument.value = null
  chunks.value = []
  total.value = 0
  error.value = ''
  needsKey.value = false
  checked.value = []
  editor.value = false
  importOpen.value = false
  searchOpen.value = false
  load(0)
}, { immediate: true })

async function load(value) {
  const request = ++loadRequest
  loading.value = true
  try {
    const result = readOnly.value ? await getCitedDocument(linkedId.value,value) : view.value === 'documents'
      ? await getDocuments(value, adminToken.value, documentFilters)
      : selectedDocument.value
        ? await getDocumentChunks(selectedDocument.value.id, value,adminToken.value,filters)
        : await getChunks(value, adminToken.value, filters)
    if (request === loadRequest) {
      needsKey.value = false
      error.value = ''
      if (view.value === 'documents') {
        documents.value = result.content
        checked.value=[]
      } else chunks.value = result.content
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
    notice(chunk ? '知识片段已更新' : '知识片段已录入')
    await load(page.value)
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
    notice('知识片段已删除')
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

function inspect(doc,keepFilters=true) {
  if(!keepFilters) Object.assign(filters,{keyword:'',category:'',variety:'',growthStage:''})
  else if(view.value==='documents') {
    filters.keyword=documentFilters.keyword
    filters.category=documentFilters.category
  }
  view.value = 'chunks'
  selectedDocument.value = doc
  chunks.value = []
  total.value = 0
  load(0)
}

async function editHit(hit) {
  searchOpen.value=false
  if(hit.documentId) {
    inspect({id:hit.documentId,title:hit.sourceTitle},false)
    return
  }
  try { showEditor(await getCitation(hit.id)) }
  catch(failure) { error.value=failure.response?.data?.msg||'无法读取知识片段' }
}
async function setEnabled(row,document) {
  if(changing.value) return
  changing.value=true
  try {
    const update=document?setDocumentEnabled:setChunkEnabled
    await update(row.id,!row.enabled,adminToken.value)
    row.enabled=!row.enabled
    notice(row.enabled?'已启用':'已停用')
  } catch(failure) { error.value=failure.response?.data?.msg||'更新启用状态失败' }
  finally { changing.value=false }
}
async function embedAgain(chunk) {
  if(changing.value) return
  changing.value=true
  try {
    await reembedChunk(chunk.id,adminToken.value)
    notice('已重新向量化')
  } catch(failure) { error.value=failure.response?.data?.msg||'重新向量化失败' }
  finally { changing.value=false }
}

async function rename(doc) {
  const response = await ElMessageBox.prompt('新标题将同步到该文档的全部切片。', '重命名文档', {
    inputValue: doc.title, inputValidator: value => Boolean(value?.trim()) && value.trim().length <= 200,
    inputErrorMessage: '请输入 1 至 200 字', confirmButtonText: '保存标题', cancelButtonText: '取消',
  }).catch(() => null)
  if (!response) return
  try {
    await renameDocument(doc.id, response.value.trim(), adminToken.value)
    notice('文档标题已更新')
    await load(page.value)
  } catch (failure) {
    error.value = failure.response?.data?.msg || '无法重命名文档。'
  }
}

async function removeWhole(doc) {
  if (deleting.value) return
  deleting.value=true
  try {
    const confirmed = await ElMessageBox.confirm(`删除「${doc.title}」及其包含的 ${doc.chunkCount} 个切片？`,
      '删除整篇文档', { type: 'warning', confirmButtonText: '删除文档与切片', cancelButtonText: '取消' })
      .then(() => true, () => false)
    if (!confirmed) return
    await deleteDocument(doc.id, adminToken.value)
    notice('文档及其切片已删除')
    await load(documents.value.length === 1 && page.value > 0 ? page.value - 1 : page.value)
  } catch (failure) {
    error.value = failure.response?.data?.msg || '无法删除文档。'
  } finally {
    deleting.value=false
  }
}

function checkDocument(id,enabled) {
  checked.value=enabled?[...checked.value,id]:checked.value.filter(item=>item!==id)
}
async function removeBatch() {
  const ids=[...checked.value]
  if(!ids.length||deleting.value) return
  deleting.value=true
  try {
    const confirmed=await ElMessageBox.confirm(`删除所选 ${ids.length} 篇文档及其切片？`,'批量删除文档',{
      type:'warning',confirmButtonText:'删除文档与切片',cancelButtonText:'取消',
    }).then(()=>true,()=>false)
    if(!confirmed) return
    const count=await deleteDocuments(ids,adminToken.value)
    notice(`已删除 ${count} 篇文档及其切片`)
    await load(documents.value.length===ids.length&&page.value>0?page.value-1:page.value)
  } catch(errorResponse) {
    error.value=errorResponse.response?.data?.msg??'批量删除失败'
  } finally {
    deleting.value=false
  }
}

function imported({ written, skipped }) {
  notice(`已写入 ${written} 个切片 · 跳过 ${skipped} 个重复切片`)
  changeView('documents')
}
</script>

<template>
  <main class="knowledge-workspace knowledge-admin">
    <header class="bp-page-bar">
      <div><h1>{{ readOnly?'知识库文档':'知识库管理' }}</h1>
        <p v-if="readOnly">{{ chunks[0]?.metadata?.documentTitle ?? chunks[0]?.sourceTitle }}</p>
        <p v-else>录入农技资料，供智能问答检索与引用。</p></div>
      <div v-if="!readOnly" class="iot-actions studio-header-actions">
        <el-button class="bp-page-action" :icon="DataAnalysis" :disabled="needsKey" @click="searchOpen = true">检索命中测试沙盒</el-button>
        <el-button class="bp-page-action is-primary" :icon="UploadFilled" :disabled="needsKey" @click="importOpen = true">智能导入中心</el-button>
      </div>
    </header>
    <form v-if="needsKey" class="admin-key-form" @submit.prevent="load(0)">
      <label for="knowledge-admin-key">管理密钥</label>
      <input id="knowledge-admin-key" v-model="adminToken" type="password" autocomplete="off" required>
      <button type="submit" class="knowledge-secondary">解锁知识库</button>
    </form>
    <p v-if="error" class="knowledge-error" role="alert">{{ error }}</p>
    <div class="studio-toolbar" v-if="!needsKey && !readOnly">
      <el-radio-group class="chunk-view-toggle" :model-value="view" @change="changeView" aria-label="知识库管理视图">
        <el-radio-button value="documents">按文档管理</el-radio-button>
        <el-radio-button value="chunks">按切片明细</el-radio-button>
      </el-radio-group>
      <el-button v-if="view === 'chunks'" :icon="Document" @click="showEditor()">录入知识片段</el-button>
      <form v-else class="document-search bp-filterbar" @submit.prevent="load(0)">
        <el-input v-model="documentFilters.keyword" clearable aria-label="文档标题" placeholder="搜索文档标题" @change="load(0)" />
        <el-select v-model="documentFilters.category" aria-label="主分类" placeholder="全部分类" clearable @change="load(0)">
          <el-option v-for="value in categories" :key="value" :label="value" :value="value" />
        </el-select>
        <el-select v-model="documentFilters.format" aria-label="文件格式" placeholder="全部格式" clearable @change="load(0)">
          <el-option v-for="(label,value) in formats" :key="value" :label="label" :value="value" />
        </el-select>
        <el-button native-type="submit" :icon="Search" :loading="loading">搜索</el-button>
      </form>
    </div>
    <div v-if="selectedDocument" class="studio-toolbar">
      <el-button text @click="changeView('documents')">返回文档列表</el-button>
      <strong>{{ selectedDocument.title }}</strong>
    </div>
    <form v-if="!needsKey && !readOnly && view === 'chunks'" class="chunk-filters bp-filterbar" @submit.prevent="load(0)">
      <el-input v-model="filters.keyword" clearable aria-label="关键词" placeholder="标题或正文" @change="load(0)" />
      <el-select v-model="filters.category" clearable aria-label="分类筛选" placeholder="分类" @change="load(0)">
        <el-option v-for="value in categories" :key="value" :label="value" :value="value" />
      </el-select>
      <el-input v-model="filters.variety" clearable aria-label="品种筛选" placeholder="品种" @change="load(0)" />
      <el-select v-model="filters.growthStage" clearable aria-label="生育期筛选" placeholder="生育期" @change="load(0)">
        <el-option v-for="value in stages" :key="value" :label="value" :value="value" />
      </el-select>
      <el-button native-type="submit" type="primary" :loading="loading">搜索</el-button>
    </form>
    <section v-if="!needsKey && view === 'documents'" class="chunk-panel" aria-label="文档列表">
      <div class="chunk-table-wrap workbench-scroll">
        <table class="chunk-table document-table">
          <caption>文档 <span>{{ total }} 篇</span></caption>
          <colgroup>
            <col class="document-selection-col" />
            <col class="document-title-col" />
            <col class="document-count-col" />
            <col class="document-tags-col" />
            <col class="document-date-col" />
            <col class="document-actions-col" />
          </colgroup>
          <thead><tr><th><ElCheckbox aria-label="全选当前页" :disabled="deleting||!documents.length"
            :model-value="documents.length>0&&checked.length===documents.length"
            :indeterminate="checked.length>0&&checked.length<documents.length"
            @change="checked=$event?documents.map(doc=>doc.id):[]" /></th><th>文档标题</th><th>切片数</th><th>主要标签</th><th>导入时间</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-if="!documents.length"><td colspan="6"><div class="workbench-empty">
              <Document aria-hidden="true" /><strong>{{ loading ? '正在加载文档…' : '暂无符合条件的文档' }}</strong>
              <p v-if="!loading">可调整分类和格式筛选，或导入农技资料。</p>
            </div></td></tr>
            <tr v-for="doc in documents" :key="doc.id">
              <td><ElCheckbox :aria-label="'选择 '+doc.title" :disabled="deleting" :model-value="checked.includes(doc.id)"
                @change="checkDocument(doc.id,$event)" /></td>
              <td><div class="document-identity">
                <span class="document-icon"><el-icon><component :is="formatIcons[doc.format] || Document" /></el-icon></span>
                <span class="document-name"><strong :title="doc.title">{{ doc.title }}</strong><small>{{ { legacy: '历史资料', manual: '手动录入', url: '网页' }[doc.format] || doc.format?.toUpperCase() || '—' }}</small></span>
                <ElTag v-if="!doc.enabled" type="info">已停用</ElTag>
              </div></td>
              <td>{{ doc.chunkCount }}</td>
              <td><div class="document-tags">
                <el-tag v-if="doc.category" effect="plain" round>{{ doc.category }}</el-tag>
                <el-tag v-if="doc.growthStage" effect="plain" type="warning" round>{{ doc.growthStage }}</el-tag>
                <span v-if="!doc.category && !doc.growthStage">—</span>
              </div></td>
              <td class="document-date"><time :datetime="doc.createdAt">{{ tableTime(doc.createdAt) }}</time></td>
              <td class="document-actions">
                <div class="document-action-buttons">
                <el-button link type="primary" @click="inspect(doc)">查看切片</el-button>
                <el-button link type="primary" @click="rename(doc)">重命名</el-button>
                <el-button link :disabled="changing" @click="setEnabled(doc,true)">{{ doc.enabled?'停用':'启用' }}</el-button>
                <el-button link type="danger" @click="removeWhole(doc)">删除文档</el-button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <Transition name="workbench">
        <aside v-if="checked.length" class="kb-batch-bar" aria-label="文档批量操作">
          <strong>已选 {{ checked.length }} 篇文档</strong>
          <el-button type="danger" plain :loading="deleting" @click="removeBatch">批量删除所选</el-button>
          <el-button link :disabled="deleting" @click="checked=[]">清除选择</el-button>
        </aside>
      </Transition>
      <el-pagination v-if="total > 20" size="small" layout="prev, pager, next" :page-size="20"
        :current-page="page + 1" :total="total" @current-change="load($event - 1)" />
    </section>
    <section v-if="!needsKey && view === 'chunks'" class="chunk-panel" aria-label="知识片段列表">
      <div class="chunk-table-wrap workbench-scroll">
        <table class="chunk-table" :class="{ 'cited-chunks':readOnly }">
          <caption>知识片段 <span>{{ total }} 条</span></caption>
          <thead><tr><th>来源标题</th><th>分类</th><th>品种</th><th>生育期</th><th v-if="!readOnly">操作</th></tr></thead>
          <tbody>
            <tr v-if="!chunks.length"><td :colspan="readOnly?4:5"><div class="workbench-empty">
              <Document aria-hidden="true" /><strong>{{ loading ? '正在加载切片…' : '暂无知识片段' }}</strong>
              <p v-if="!loading&&!selectedDocument&&!readOnly">可清除部分筛选条件，扩大查询范围。</p>
            </div></td></tr>
            <tr v-for="chunk in chunks" :key="chunk.id">
              <td><strong>{{ chunk.sourceTitle || '未命名资料' }}</strong><ElTag v-if="!readOnly&&!chunk.enabled" type="info">已停用</ElTag><p>{{ chunk.content }}</p></td>
              <td>{{ chunk.metadata?.category || '—' }}</td>
              <td>{{ chunk.metadata?.variety || '—' }}</td>
              <td>{{ chunk.metadata?.growthStage || '—' }}</td>
              <td v-if="!readOnly">
                <el-button link type="primary" @click="showEditor(chunk)">编辑</el-button>
                <el-button link :disabled="changing" @click="setEnabled(chunk,false)">{{ chunk.enabled?'停用':'启用' }}</el-button>
                <el-button link :disabled="changing" @click="embedAgain(chunk)">重新向量化</el-button>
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
    <KnowledgeRetrieveDrawer v-model="searchOpen" :token="adminToken" @edit="editHit" />
    <el-dialog v-model="editor" :title="editing ? '编辑知识片段' : '录入知识'" width="min(680px, calc(100vw - 32px))" align-center
      append-to-body :close-on-click-modal="false" :close-on-press-escape="!saving" :show-close="!saving">
      <form class="dialog-form" @submit.prevent="save">
        <label for="chunk-title">来源标题 <span class="required">*</span></label>
        <el-input id="chunk-title" v-model="form.sourceTitle" maxlength="200" />
        <label for="chunk-body">资料正文 <span class="required">*</span></label>
        <el-input id="chunk-body" v-model="form.content" type="textarea" :rows="4" maxlength="5000" />
        <div class="form-pair">
          <div><label for="chunk-category">分类</label><el-select id="chunk-category" v-model="form.category" clearable>
            <el-option v-for="value in categories" :key="value" :label="value" :value="value" />
            <el-option v-if="form.category && !categories.includes(form.category)" :label="form.category" :value="form.category" />
          </el-select></div>
          <div><label for="chunk-variety">品种</label><el-input id="chunk-variety" v-model="form.variety" /></div>
        </div>
        <label for="chunk-stage">生育期</label>
        <el-select id="chunk-stage" v-model="form.growthStage" clearable>
          <el-option v-for="value in stages" :key="value" :label="value" :value="value" />
          <el-option v-if="form.growthStage && !stages.includes(form.growthStage)" :label="form.growthStage" :value="form.growthStage" />
        </el-select>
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
.chunk-view-toggle :deep(.el-radio-button__original-radio:checked + .el-radio-button__inner) {
  background:#155e42;
  border-color:#155e42;
  box-shadow:-1px 0 0 #155e42;
  color:white;
}
.chunk-filters { display:grid; grid-template-columns:repeat(4,minmax(126px,1fr)) auto; gap:8px; }
@media (max-width: 900px) { .chunk-filters { grid-template-columns:repeat(2,minmax(126px,1fr)); } }
.studio-toolbar, .studio-header-actions, .document-search, .document-tags, .document-identity {
  display: flex; align-items: center; flex-wrap: wrap; gap: 8px;
}
.studio-toolbar { justify-content: space-between; }
.document-search { min-width:0; max-width:100%; }
.document-search > .el-input { width:min(195px,100%); }
.document-search > .el-select { width:116px; }
.document-search > .el-button { flex:none; margin:0; }
.document-identity { flex-wrap: nowrap; gap: 12px; }
.document-identity small { display: block; margin-top: 2px; color: #586b64; }
.document-icon { display: grid; place-items: center; flex: 0 0 36px; height: 36px; border-radius: 10px; background: #eaf4ee; color: #156144; }
.document-date { white-space: nowrap; }
.knowledge-admin { min-width:0; }
.knowledge-admin .chunk-panel { min-width:0; padding:0; border-radius:var(--botanical-radius); border:1px solid var(--botanical-line); background:var(--botanical-card); overflow:hidden; }
.knowledge-admin .chunk-panel .workbench-scroll { border:0; border-radius:0; max-block-size:none; overflow-x:auto; overflow-y:hidden; scrollbar-gutter:auto; }
.knowledge-admin .chunk-panel .chunk-table { box-shadow:none; }
.kb-batch-bar { display:flex; flex-wrap:wrap; align-items:center; justify-content:flex-end; gap:8px;
  border-top:1px solid var(--botanical-line); padding:8px 14px; }
.kb-batch-bar strong { margin-right:auto; }
.kb-batch-bar .el-button { margin:0; }
.knowledge-admin .chunk-table caption { padding: 14px 18px 10px; }
.cited-chunks td p { display:block; overflow:visible; white-space:pre-wrap; }
.knowledge-admin .chunk-panel .el-pagination { padding: 10px 18px 14px; }
.knowledge-admin .document-table { table-layout:fixed; min-inline-size:836px; }
.document-selection-col { width: 44px; }
.document-title-col { min-width:240px; }
.document-count-col { width:56px; }
.document-tags-col { width:92px; }
.document-date-col { width:160px; }
.document-actions-col { width:244px; }
.document-table :is(th, td):first-child { text-align: center; }
.document-table :is(th, td):nth-child(3) { text-align: right; white-space: nowrap; }
.document-name { min-width:0; overflow-wrap:anywhere; }
.document-name strong { display:-webkit-box; -webkit-box-orient:vertical; -webkit-line-clamp:2; overflow:hidden; }
.document-action-buttons { display:flex; align-items:center; gap:4px; }
.document-action-buttons .el-button { flex:none; margin:0; white-space:nowrap; }
.document-table :is(th,td) { padding-inline:8px; }
.document-table :is(th,td):nth-child(5) { padding-inline-end:16px; }
.document-table { font-variant-numeric:tabular-nums; }
.document-actions { white-space:nowrap; }
.document-table td { vertical-align: middle; }
@media (max-width: 600px) {
  .studio-header-actions .el-button, .studio-toolbar .el-button { min-height: 44px; }
}
</style>
