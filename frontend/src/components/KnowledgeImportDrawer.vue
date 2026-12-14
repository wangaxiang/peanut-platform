<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { DocumentAdd, Link, UploadFilled } from '@element-plus/icons-vue'
import {
  ElDrawer, ElIcon, ElMessageBox, ElProgress, ElRadio, ElRadioGroup, ElTabPane, ElTabs, ElTag, ElUpload,
} from 'element-plus'
import { confirmKnowledgeImport, getKnowledgeImport, previewKnowledgeFile, previewKnowledgeInput } from '../api/knowledge'

const props = defineProps({ token: String })
const open = defineModel({ type: Boolean, default: false })
const emit = defineEmits(['complete'])
const mode = ref('files')
const fileList = ref([])
const dropHint = ref('')
const jobs = ref([])
const tags = reactive({ category: '', variety: '', growthStage: '' })
const input = reactive({ title: '', text: '', url: '' })
const categories = ['栽培技术', '水肥管理', '病虫害防治', '气象防灾', '品种特性']
const stages = ['苗期', '花针期', '结荚期', '饱果期', '收获期']
const overwrite = ref(false)
const busy = ref(false)
let operation = new AbortController()
function resetJobs() {
  operation.abort()
  operation=new AbortController()
  jobs.value=[]
  busy.value=false
  overwrite.value=false
}
watch([open,mode],resetJobs,{flush:'sync'})
onBeforeUnmount(()=>operation.abort())

const accept = '.pdf,.docx,.doc,.txt,.md,.rtf,.xlsx,.xls,.csv,.json,.jsonl,.pptx,.html,.htm,.jpg,.jpeg,.png,.webp,.zip'
const allowedExtensions = new Set(accept.split(','))
const unavailableFiles = computed(() => fileList.value.flatMap(({ uid, raw }) => {
  const reason = fileProblem(raw)
  return reason ? [{ uid, name: raw.name, reason }] : []
}))
const filesToParse = computed(() => fileList.value.flatMap(({ raw }) => fileProblem(raw) ? [] : [raw]))
watch(fileList, () => {
  dropHint.value = ''
  resetJobs()
})
const canParse = computed(() => !busy.value && (
  mode.value === 'files' ? filesToParse.value.length > 0 : Boolean(input[mode.value].trim())))
const ready = computed(() => jobs.value.filter(job => job.result?.state === 'ready'))
const report = computed(() => jobs.value.flatMap(job => job.result?.files || []))
const count = field => report.value.reduce((sum, file) => sum + file[field], 0)
const finished = computed(() => Boolean(jobs.value.length) && !busy.value && !ready.value.length)
const label = { uploading: '上传中', parsing: '提取正文与切片中', ready: '待确认', importing: '向量化与入库中', complete: '已处理' }
const failure = (error, fallback) => error.response?.data?.msg || fallback

function fileProblem(file) {
  if (file.isDirectory) return '请拖入文件，或将文件夹压缩为 ZIP'
  const extension = file.name.toLowerCase().match(/\.[^.]+$/)?.[0]
  if (!allowedExtensions.has(extension)) return '格式不受支持'
  if (file.size === 0) return '文件为空'
  if (file.size >= 100 * 1024 * 1024) return '单文件需小于 100 MB'
  return ''
}

function describeDrop(event) {
  dropHint.value = event.dataTransfer?.files.length ? '' : '未收到本机文件，请从文件夹拖入或点击选择'
}

async function poll(job, waitingState, signal) {
  while (!signal.aborted && job.result.state === waitingState) {
    await new Promise(resolve => {
      const stop=()=>{clearTimeout(timer);resolve()}
      const timer=setTimeout(()=>{signal.removeEventListener('abort',stop);resolve()},950)
      signal.addEventListener('abort',stop,{once:true})
    })
    if (!signal.aborted) job.result = await getKnowledgeImport(job.result.id,props.token,signal)
  }
}

async function parse() {
  if (!canParse.value) return
  busy.value = true
  const signal=operation.signal
  const selectedMode=mode.value
  const entries = mode.value === 'files' ? filesToParse.value.map(file => ({ name: file.name, file })) :
    [{ name: mode.value === 'text' ? input.title.trim() || '粘贴的农技资料' : input.url.trim() }]
  jobs.value = entries.map(entry => ({ name: entry.name, progress: 0, result: null, error: '' }))
  const watches = []
  try {
    for (const [index, entry] of entries.entries()) {
      if(signal.aborted) break
      const job = jobs.value[index]
      try {
        job.result = entry.file ? await previewKnowledgeFile(entry.file, tags, props.token, event => {
          if (event.total) job.progress = Math.round(event.loaded * 100 / event.total)
        }) : await previewKnowledgeInput({ ...tags, [selectedMode]: input[selectedMode],
          title: selectedMode === 'text' ? input.title : undefined }, props.token)
        if(!signal.aborted) watches.push(poll(job,'parsing',signal).catch(error=>{
          if(!signal.aborted) job.error=failure(error,'无法读取解析进度')
        }))
      } catch (error) {
        job.error = failure(error, '提交解析失败')
      }
    }
    await Promise.all(watches)
  } finally {
    if(!signal.aborted) busy.value = false
  }
}

async function confirm() {
  if (busy.value) return
  const signal=operation.signal
  busy.value = true
  try {
    if (overwrite.value && !await ElMessageBox.confirm('同名文档的旧切片将在新稿入库时替换。继续？',
      '确认覆盖同名文档', { type: 'warning' }).then(() => true, () => false)) return
    if(signal.aborted) return
    await Promise.all(ready.value.map(async job => {
      try {
        job.result = await confirmKnowledgeImport(job.result.id, overwrite.value, props.token)
        if(!signal.aborted) await poll(job,'importing',signal)
      } catch (error) {
        job.error = failure(error, '无法完成入库')
      }
    }))
    if(!signal.aborted&&(count('imported')||count('skipped'))) {
      emit('complete',{written:count('imported'),skipped:count('skipped')})
    }
  } finally {
    if(!signal.aborted) busy.value = false
  }
}
</script>

<template>
  <el-drawer v-model="open" title="智能导入中心" size="min(660px, 100vw)" append-to-body>
    <div class="studio-import">
      <el-tabs v-model="mode">
        <el-tab-pane label="混合文件" name="files">
          <el-upload v-model:file-list="fileList" :accept="accept" :auto-upload="false" :disabled="busy"
            drag multiple action="#" aria-label="拖拽导入农技文件" @drop.capture="describeDrop">
            <el-icon class="upload-symbol"><UploadFilled /></el-icon>
            <p><strong>拖拽多种文件到此处</strong>，或点击选择</p>
            <small>PDF 含扫描件、Word、Excel、PPTX、TXT、MD、RTF、CSV、JSON、HTML、图片、ZIP · 100 MB</small>
          </el-upload>
          <p v-if="filesToParse.length && !jobs.length" class="studio-selection" role="status">
            {{ filesToParse.length }} 个文件待解析，点击「解析预览」查看切片。
          </p>
          <p v-if="dropHint" class="knowledge-error" role="alert">{{ dropHint }}</p>
          <ul v-if="unavailableFiles.length" class="studio-rejections knowledge-error" role="alert">
            <li v-for="file in unavailableFiles" :key="file.uid">{{ file.name }} · {{ file.reason }}</li>
          </ul>
        </el-tab-pane>
        <el-tab-pane label="粘贴长文本" name="text">
          <el-input v-model="input.title" :prefix-icon="DocumentAdd" maxlength="200" placeholder="文档标题（可自动识别）" />
          <el-input v-model="input.text" type="textarea" :rows="6" placeholder="在此粘贴农技文档正文" />
        </el-tab-pane>
        <el-tab-pane label="公开网页" name="url">
          <el-input v-model="input.url" :prefix-icon="Link" type="url" maxlength="2048" placeholder="https://…" />
        </el-tab-pane>
      </el-tabs>
      <div class="studio-defaults">
        <label>批次默认分类<el-select v-model="tags.category" clearable placeholder="自动识别">
          <el-option v-for="value in categories" :key="value" :label="value" :value="value" />
        </el-select></label>
        <label>批次默认品种<el-input v-model="tags.variety" maxlength="100" placeholder="自动识别" /></label>
        <label>批次默认生育期<el-select v-model="tags.growthStage" clearable placeholder="自动识别">
          <el-option v-for="value in stages" :key="value" :label="value" :value="value" />
        </el-select></label>
      </div>
      <div class="studio-buttons">
        <el-button :type="ready.length ? 'default' : 'primary'" :disabled="!canParse" :loading="busy && !ready.length" @click="parse">解析预览</el-button>
        <el-radio-group v-if="ready.length" v-model="overwrite" :disabled="busy" aria-label="重复内容处理">
          <el-radio :value="false">跳过重复切片</el-radio>
          <el-radio :value="true">覆盖同名旧文档</el-radio>
        </el-radio-group>
        <el-button v-if="ready.length" type="primary" :disabled="busy" @click="confirm">确认入库</el-button>
      </div>
      <p v-if="finished" class="studio-summary" role="status">已写入 {{ count('imported') }} 段 · 跳过 {{ count('skipped') }} 段</p>
      <section v-for="(job, index) in jobs" :key="index" class="studio-job" :aria-label="job.name">
        <header><strong>{{ job.name }}</strong><el-tag effect="plain" :type="job.error ? 'danger' : 'success'">
          {{ job.error ? '失败' : label[job.result?.state || 'uploading'] }}
        </el-tag></header>
        <el-progress v-if="!job.result && !job.error" :percentage="job.progress" />
        <p v-if="job.error" class="knowledge-error">{{ job.error }}</p>
        <article v-for="(file, fileIndex) in job.result?.files" :key="fileIndex">
          <p v-if="file.message" class="knowledge-error">{{ file.name }} · {{ file.message }}</p>
          <template v-else>
            <strong>{{ file.title }}</strong> <span>· {{ file.chunks }} 个切片</span>
            <small v-if="file.name !== job.name" class="studio-file-name">{{ file.name }}</small>
            <div class="studio-tags">
              <el-tag v-for="tag in Object.values(file.tags).filter(Boolean)" :key="tag" effect="plain" round>{{ tag }}</el-tag>
            </div>
            <el-progress v-if="job.result.state === 'importing'" :percentage="file.chunks > 0 && Number.isFinite(file.processed) ? Math.round(file.processed / file.chunks * 100) : 0" />
            <small v-if="job.result.state === 'complete'">写入 {{ file.imported }} 段 · 跳过 {{ file.skipped }} 段</small>
            <details v-else><summary>查看前 {{ file.samples.length }} 段</summary>
              <div v-for="(sample, part) in file.samples" :key="part" class="studio-sample">
                <strong>{{ sample.section }}</strong><p>{{ sample.body }}</p>
              </div>
            </details>
          </template>
        </article>
      </section>
    </div>
  </el-drawer>
</template>

<style scoped>
.studio-import, .studio-job { display: grid; gap: 14px; }
.upload-symbol { font-size: 38px; color: var(--pine, #156144); }
.studio-import :deep(.el-upload-dragger) { border-radius: 16px; background: #f4f7f5; }
.studio-import :deep(.el-tab-pane) { display: grid; gap: 10px; }
.studio-defaults { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
.studio-defaults label { display: grid; gap: 6px; }
.studio-buttons, .studio-job header, .studio-tags { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.studio-job header { justify-content: space-between; overflow-wrap: anywhere; }
.studio-job { border: 1px solid #e5ece8; border-radius: 16px; padding: 14px; }
.studio-job article + article { border-top: 1px solid #e5ece8; padding-top: 10px; }
.studio-tags, details { margin-block: 8px; }
details summary { cursor: pointer; color: #156144; }
.studio-sample { background: #f4f7f5; border-radius: 12px; margin-top: 8px; padding: 10px; white-space: pre-wrap; overflow-wrap: anywhere; }
.studio-file-name { display: block; color: #586b64; }
.studio-selection, .studio-rejections { margin: 0; }
.studio-selection { color: #156144; }
.studio-rejections { padding-inline-start: 22px; overflow-wrap: anywhere; }
.studio-summary { color: #156144; font-weight: 650; }
@media (max-width: 520px) {
  .studio-defaults { grid-template-columns: 1fr; }
  .studio-import :deep(.el-input__wrapper), .studio-import :deep(.el-select__wrapper),
  .studio-import :deep(.el-tabs__item), .studio-buttons .el-button { min-height: 44px; }
  .studio-import :deep(.el-input__inner), .studio-import :deep(.el-textarea__inner) { font-size: 16px; }
}
</style>
