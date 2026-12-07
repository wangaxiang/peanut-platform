<script setup>
import { computed, ref, watch } from 'vue'
import { CopyDocument, Download } from '@element-plus/icons-vue'
import { ElCheckbox, ElDrawer, ElMessage, ElProgress } from 'element-plus'
import { exportPestDataset, getPestOverview, percent, pestError, pestTypes } from '../api/pest'

const open = defineModel({ type: Boolean })
const props = defineProps({ catalog: Object, catalogError: String, admin: Boolean })
const includeSimulated = ref(false)
const stats = ref(null)
const errorMessage = ref('')
const exporting = ref(false)
const metrics = [['mAP@50', 'mAP50'], ['mAP@50-95', 'mAP50_95'], ['Precision', 'precision'], ['Recall', 'recall']]
const benchmarks = [['普通全图', 'standard'], ['固定 SAHI', 'fixed_sahi'], ['自适应精检', 'adaptive']]
const millis = value => Number.isFinite(value) ? value.toFixed(1) + ' ms' : '—'
const megabytes = value => Number.isFinite(value) ? value.toFixed(2) + ' MB' : '—'
const classes = computed(() => (props.catalog?.classMapping ?? []).map(item => ({
  ...item, type: props.catalog.labels?.find(label => label.name === item.name)?.type,
})).sort((a, b) => a.id - b.id))
const steps = [
  { title: '安装 CUDA 版 PyTorch 后，安装训练依赖', commands: 'python -m pip install ultralytics pillow pyyaml\npython -c "import torch; print(torch.cuda.is_available())"' },
  { title: '准备带框标注和原始类别表，清洗并切分数据', commands: 'python ai-service/pest_detection/training/prepare_dataset.py --images data/raw/images --labels data/raw/labels --classes data/raw/classes.txt --output data/peanut-yolo' },
  { title: '用 RTX 3050 微调并发布权重', commands: 'python ai-service/pest_detection/training/train_yolov8.py --data data/peanut-yolo/peanut_pest.yaml --batch 4' },
]
const toast = (type, message) => ElMessage({ type, message, offset: 90, customClass: 'pest-toast' })

watch([open, () => props.admin], async ([visible, admin], _, onCleanup) => {
  if (!visible || !admin) return
  stats.value = null
  errorMessage.value = ''
  let current = true
  onCleanup(() => { current = false })
  try {
    const overview = await getPestOverview()
    if (current) stats.value = overview.stats
  } catch (error) {
    if (current) errorMessage.value = pestError(error, '无法读取已复核样本数')
  }
})

async function copyCommands() {
  try {
    await navigator.clipboard.writeText(steps.map(step => step.commands).join('\n\n'))
    toast('success', '训练命令已复制')
  } catch {
    toast('error', '浏览器无法访问剪贴板，可选中代码手动复制')
  }
}
async function download() {
  if (exporting.value) return
  exporting.value = true
  try {
    const zip = await exportPestDataset(includeSimulated.value)
    const url = URL.createObjectURL(zip)
    const link = document.createElement('a')
    link.href = url
    link.download = 'peanut-pest-active-learning.zip'
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
  } catch (error) {
    toast('error', error.response?.status === 403 ? '仅登录的管理员可导出训练集' : '训练集导出失败，请重试')
  } finally {
    exporting.value = false
  }
}
</script>

<template>
  <el-drawer v-model="open" title="深度学习模型与主动学习中心" size="min(650px, 100vw)" append-to-body class="pest-drawer pest-model-center">
    <section class="pest-model-section">
      <h2>模型权重与精度看板</h2>
      <dl class="pest-model-facts">
        <div><dt>权重路径</dt><dd><code>{{ catalog?.modelPath ?? '/app/weights/peanut_pest_v8.pt' }}</code></dd></div>
        <div><dt>就绪状态</dt><dd><span class="pest-badge pest-model-badge" :data-ready="catalog?.ready">
          {{ catalogError ? '状态读取失败' : !catalog ? '正在读取' : catalog.ready ? (catalog.metrics?.modelArch || 'YOLOv8') + ' 已就绪' : catalog.configured ? '权重校验失败' : '待微调挂载' }}
        </span></dd></div>
        <div><dt>权重体积</dt><dd>{{ Number.isFinite(catalog?.weightFileSizeMb) ? catalog.weightFileSizeMb.toFixed(2) + ' MB' : '—' }}</dd></div>
        <div><dt>推理引擎</dt><dd>{{ { onnxruntime: 'ONNX Runtime', pytorch: 'PyTorch' }[catalog?.engine] ?? '—' }}</dd></div>
        <div><dt>ONNX 体积</dt><dd>{{ megabytes(catalog?.onnxFileSizeMb ?? catalog?.metrics?.onnxSizeMb) }}</dd></div>
        <div><dt>平均耗时</dt><dd>{{ millis(catalog?.metrics?.avgLatencyMs) }}</dd></div>
      </dl>
      <template v-if="catalog?.metrics">
        <div class="pest-metric-grid">
          <div v-for="[label, key] in metrics" :key="key"><span>{{ label }}</span><strong>{{ percent(catalog.metrics[key]) }}</strong></div>
        </div>
        <ul class="pest-ap-list" aria-label="各类别 AP@50">
          <li v-for="item in catalog.metrics.perClass" :key="item.name">
            <span>{{ item.name }}</span>
            <el-progress v-if="Number.isFinite(item.ap50)" :percentage="item.ap50 * 100" :show-text="false" color="#156144" :stroke-width="6" />
            <span v-else class="pest-muted">暂无验证样本</span>
            <strong>{{ percent(item.ap50) }}</strong>
            <small>阈值 {{ (item.optimalConf ?? .45).toFixed(2) }}</small>
          </li>
        </ul>
      </template>
      <p v-else-if="catalog?.ready" class="pest-muted">当前权重没有可用精度指标卡。</p>
      <template v-if="catalog && !catalog.ready">
        <div class="pest-section-head pest-training-head">
          <h3>RTX 3050（4 GB）本地训练</h3>
          <el-button :icon="CopyDocument" @click="copyCommands">复制三步命令</el-button>
        </div>
        <ol class="pest-training-steps">
          <li v-for="step in steps" :key="step.title"><strong>{{ step.title }}</strong><pre><code>{{ step.commands }}</code></pre></li>
        </ol>
        <p class="pest-model-note">在仓库根目录运行。训练脚本将权重与精度指标写入 <code>ai-service/weights</code>。Compose 将该目录挂载到容器，AI 服务在下一次请求时自动加载新权重，无需重启。</p>
      </template>
    </section>
    <section class="pest-model-section">
      <h2>8 大标准类别固定编码</h2>
      <ul class="pest-class-grid">
        <li v-for="item in classes" :key="item.id">
          <code>{{ item.id }}</code><strong>{{ item.name }}</strong><span class="pest-badge" :data-kind="item.type">{{ pestTypes[item.type] }}</span>
        </li>
      </ul>
    </section>
    <section v-if="catalog?.metrics?.slicingBenchmark" class="pest-model-section">
      <h2>自适应切片三组基准对比</h2>
      <div class="pest-table-scroll"><table class="pest-model-table">
        <thead><tr><th>策略</th><th>小目标召回率</th><th>平均耗时</th><th>mAP@50</th></tr></thead>
        <tbody><tr v-for="[name, key] in benchmarks" :key="key">
          <th scope="row">{{ name }}</th><td>{{ percent(catalog.metrics.slicingBenchmark[key]?.smallObjectRecall) }}</td>
          <td>{{ millis(catalog.metrics.slicingBenchmark[key]?.avgLatencyMs) }}</td>
          <td>{{ percent(catalog.metrics.slicingBenchmark[key]?.mAP50) }}</td>
        </tr></tbody>
      </table></div>
    </section>
    <section class="pest-model-section">
      <h2>模型版本迭代消融表</h2>
      <div v-if="catalog?.history?.length" class="pest-table-scroll"><table class="pest-model-table">
        <thead><tr><th>版本</th><th>架构</th><th>mAP@50</th><th>mAP@50-95</th><th>Precision</th><th>Recall</th><th>训练日期</th></tr></thead>
        <tbody><tr v-for="(item, i) in catalog.history" :key="i">
          <th scope="row" :title="item.notes">{{ item.version }}</th><td>{{ item.modelArch }}</td>
          <td>{{ percent(item.mAP50) }}</td><td>{{ percent(item.mAP50_95) }}</td>
          <td>{{ percent(item.precision) }}</td><td>{{ percent(item.recall) }}</td>
          <td>{{ item.trainedAt?.slice(0, 10) }}</td>
        </tr></tbody>
      </table></div>
      <p v-else class="pest-muted">暂无发布版本的消融记录。</p>
    </section>
    <section v-if="admin" class="pest-model-section">
      <h2>专家复核主动学习数据集</h2>
      <div class="pest-metric-grid pest-review-counts">
        <div><span>已复核真实样本</span><strong>{{ stats?.reviewed_real_count ?? '—' }}</strong></div>
        <div><span>全部已复核样本</span><strong>{{ stats?.reviewed_total_count ?? '—' }}</strong></div>
      </div>
      <p v-if="errorMessage" class="pest-warning" role="alert">{{ errorMessage }}</p>
      <p class="pest-model-note">ZIP 包含图像、精修检测框、负样本空标签、样本清单和农艺融合训练用的 env_snapshots.jsonl。</p>
      <div class="pest-export-actions">
        <el-checkbox v-model="includeSimulated">包含演示复核样本（仅用于格式联调）</el-checkbox>
        <el-button type="primary" :icon="Download" :loading="exporting" @click="download">导出 YOLO 训练集 (.zip)</el-button>
      </div>
    </section>
  </el-drawer>
</template>
