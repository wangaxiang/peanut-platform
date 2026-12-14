<script setup>
import { withDecodedBlob } from '../api/blobError'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { View, Hide, ChatDotRound, EditPen, DocumentChecked } from '@element-plus/icons-vue'
import PestEvidence from './PestEvidence.vue'
import PestPhoto from './PestPhoto.vue'
import { getPestHeatmap, pestError, severity, handlingStatuses, percent, sprayText } from '../api/pest'

const props = defineProps({ detail: Object, writable: Boolean })
const emit = defineEmits(['ask', 'treat', 'review', 'detail'])
const showBoxes = ref(true)
const active = ref(null)
const record = computed(() => props.detail?.detection)
const showAi = ref(false)
const showSuspects = ref(false)
const heatVisible = ref(false)
const heatUrl = ref('')
const heatError = ref('')
const frame = ref(null)
let heatRequest
const expertBoxes = computed(() => record.value?.expertBoxes ?? props.detail?.expertBoxes)
const boxes = computed(() => ((showAi.value ? null : expertBoxes.value) ?? record.value?.detections ?? [])
  .filter(box => box && typeof box.name === 'string'))
const suspects = computed(() => props.detail?.suspectedDetections ?? record.value?.suspectedDetections ?? [])
const overlays = computed(() => showSuspects.value ? [...boxes.value, ...suspects.value] : boxes.value)
const engine = computed(() => ({ onnxruntime: 'ONNX 加速', pytorch: 'PyTorch' })[props.detail?.inferenceEngine])
function clearHeat() {
  heatRequest?.abort()
  heatRequest = undefined
  if (heatUrl.value) URL.revokeObjectURL(heatUrl.value)
  heatUrl.value = ''
  heatVisible.value = false
  heatError.value = ''
}
async function toggleHeat() {
  heatVisible.value = !heatVisible.value
  if (!heatVisible.value || heatRequest || heatUrl.value) return
  const request = new AbortController()
  heatRequest = request
  heatError.value = ''
  try {
    const png = await getPestHeatmap(record.value.id, request.signal)
    if (!request.signal.aborted) heatUrl.value = URL.createObjectURL(png)
  } catch (error) {
    const decoded = await withDecodedBlob(error)
    if (!request.signal.aborted) {
      heatVisible.value = false
      heatError.value = pestError(decoded ?? {}, decoded?.message || '暂时无法生成关注热力图')
    }
  } finally {
    if (heatRequest === request) heatRequest = undefined
  }
}
onBeforeUnmount(clearHeat)
const drawable = computed(() => Number.isFinite(record.value?.imageWidth) && record.value.imageWidth > 0
  && Number.isFinite(record.value.imageHeight) && record.value.imageHeight > 0)
const validBox = box => Array.isArray(box.bbox) && box.bbox.length === 4 && box.bbox.every(Number.isFinite)
  && box.bbox[2] > box.bbox[0] && box.bbox[3] > box.bbox[1]
const fontSize = computed(() => Math.max(7, record.value.imageWidth * .024))
function tag(box) {
  const width = Math.min(record.value.imageWidth, (box.name.length + 1.1) * fontSize.value)
  return { width, x: Math.min(box.bbox[0], record.value.imageWidth - width),
    y: Math.max(0, box.bbox[1] - fontSize.value * 1.75), height: fontSize.value * 1.54 }
}
const alerts = computed(() => new Set((props.detail?.alerts || []).map(alert => alert.pest_name)))
watch(() => record.value?.id, () => {
  active.value = null; showBoxes.value = true; showAi.value = false; showSuspects.value = false; frame.value = null
  clearHeat()
})
</script>

<template>
  <div v-if="record" class="pest-inspector">
    <header class="pest-section-head">
      <div><h2>影像检视</h2><p>{{ boxes.length }} 个目标<span v-if="drawable"> · {{ record.imageWidth }} × {{ record.imageHeight }} px</span></p></div>
      <div class="pest-actions">
        <span v-if="engine" class="pest-badge">{{ engine }}<template v-if="Number.isFinite(detail.inferenceMs)"> · {{ detail.inferenceMs }} ms</template></span>
        <span v-if="detail.slicingTiles > 1" class="pest-badge">{{ detail.slicingMode === 'fixed_sahi' ? '固定 SAHI' : '自适应精检' }} · {{ detail.slicingTiles }} 切片</span>
        <span v-if="record.simulated" class="pest-badge is-simulated">演示数据</span>
        <span v-if="record.expertStatus === 'revised' && record.expertPestName" class="pest-badge is-revised">
          人工改判：{{ record.expertPestName }}
        </span>
        <span v-if="record.expertStatus === 'rejected'" class="pest-badge is-ignored">专家已判为误报忽略</span>
        <el-button :icon="showBoxes ? Hide : View" :aria-pressed="showBoxes" :disabled="!drawable || !overlays.length || !!frame"
          @click="showBoxes = !showBoxes">{{ showBoxes ? '隐藏画框' : '显示画框' }}</el-button>
      </div>
    </header>
    <div class="pest-inspector-tools pest-actions">
      <el-button size="small" :disabled="!!frame" :aria-pressed="heatVisible" @click="toggleHeat">AI 关注热力图</el-button>
      <el-button v-if="suspects.length" size="small" :disabled="!!frame" :aria-pressed="showSuspects"
        @click="showSuspects = !showSuspects; showBoxes = true">{{ showSuspects ? '隐藏' : '显示' }}疑似病灶（{{ suspects.length }}）</el-button>
      <el-button v-if="expertBoxes != null" size="small" :disabled="!!frame" :aria-pressed="showAi"
        @click="showAi = !showAi; showBoxes = true">{{ showAi ? '查看专家框' : '对照 AI 原判框' }}</el-button>
      <span v-if="heatVisible && !frame" class="pest-muted">{{ heatUrl ? '暖色代表较高关注' : '正在生成热力图' }}</span>
      <span v-if="heatError" class="pest-warning" role="alert">{{ heatError }}</span>
    </div>
    <figure class="pest-viewport">
      <div class="pest-picture" :style="drawable ? { aspectRatio: record.imageWidth + ' / ' + record.imageHeight } : undefined">
        <img v-if="frame" class="pest-keyframe-main" :src="'data:image/jpeg;base64,' + frame.thumbnailBase64" :alt="'视频关键帧 ' + frame.timestampSec + ' 秒'" />
        <PestPhoto v-else :path="record.imageUrl" alt="病虫害识别原图" />
        <Transition name="pest-fade"><img v-if="heatVisible && heatUrl && !frame" :src="heatUrl"
          class="pest-heatmap" alt="AI 视觉关注热力图" /></Transition>
        <Transition name="pest-fade">
          <svg v-if="drawable && showBoxes && !frame" class="pest-overlay" :viewBox="'0 0 ' + record.imageWidth + ' ' + record.imageHeight"
            aria-hidden="true" :style="{ '--box-font': fontSize + 'px' }">
            <template v-for="(box, index) in overlays" :key="index">
              <g v-if="validBox(box)" class="pest-box" :class="[box.type, { 'is-active': active === index, 'is-suspected': index >= boxes.length }]">
                <rect class="pest-target" :x="box.bbox[0]" :y="box.bbox[1]" :width="box.bbox[2] - box.bbox[0]" :height="box.bbox[3] - box.bbox[1]" />
                <rect class="pest-box-tag" v-bind="tag(box)" :rx="fontSize * .76" />
                <text :x="tag(box).x + fontSize * .55" :y="tag(box).y + fontSize * 1.13">{{ box.name }}</text>
              </g>
            </template>
          </svg>
        </Transition>
      </div>
    </figure>
    <div v-if="boxes.length" class="pest-box-list" aria-label="检出目标">
      <button v-for="(box, index) in boxes" :key="index" type="button" :class="[box.type, { 'is-active': active === index }]"
        :aria-pressed="active === index" @pointerenter="$event.pointerType === 'mouse' && (active = index)"
        @pointerleave="$event.pointerType === 'mouse' && (active = null)" @focus="active = index" @blur="active = null"
        @click="active = index">
        <strong>{{ box.name }}</strong><span>{{ Number.isFinite(box.confidence) ? "置信度 " + percent(box.confidence) : "专家标注" }}</span>
        <small v-if="Number.isFinite(box.areaMu)">{{ box.areaMu.toFixed(3) }} 亩</small>
        <small v-if="props.detail.alerts">{{ alerts.has(box.name) ? '首次检出已触发预警' : '24h 内同地块同病害已静默去重' }}</small>
      </button>
    </div>
    <p v-else class="pest-muted">{{ record.expertPestName ? '专家根据影像补判了类别。' : 'AI 本次未检出目标，可提交专家补判。' }}</p>
    <PestEvidence :detail="detail" :frame="frame" @frame="frame = $event" @detail="emit('detail', $event)" />
    <section class="pest-prescription">
      <header class="pest-section-head">
        <h2>农艺诊断与施药风控</h2>
        <div class="pest-actions"><span class="pest-badge" :data-severity="record.severity">{{ severity[record.severity] }}</span>
          <span class="pest-badge">{{ handlingStatuses[record.handlingStatus] }}</span></div>
      </header>
      <p v-if="record.expertReviewer" class="pest-review-note">
        <strong>{{ record.expertReviewer }} · 专家复核</strong>
        <span v-if="record.expertPestName">改判为 {{ record.expertPestName }}</span>
        <span v-if="record.expertAdvice">{{ record.expertAdvice }}</span>
      </p>
      <div v-if="detail.agronomicCheck" class="pest-agronomic" :data-prior="detail.agronomicCheck.status">
        <div><strong>农艺时空先验核验</strong><span class="pest-badge">{{ detail.agronomicCheck.stage }}</span></div>
        <p>{{ detail.agronomicCheck.summary }}</p>
      </div>
      <div class="pest-weather-line" :data-weather="detail.sprayWindow?.status">
        <strong>{{ sprayText(detail.sprayWindow) }}</strong>
        <span v-if="detail.sprayWindow?.reasons?.length">{{ detail.sprayWindow.reasons.join(' ') }}</span>
      </div>
      <article v-for="item in detail.advice" :key="item.name" class="pest-advice">
        <h3>{{ item.name }}</h3><p>{{ item.culturalControl }}</p>
        <p><strong>药剂参考</strong> {{ item.pesticideReference }}</p>
        <small>{{ item.safety }}</small>
      </article>
      <div class="pest-actions pest-closure">
        <el-button :icon="ChatDotRound" size="small" @click="emit('ask', record)">AI 深度问诊配药</el-button>
        <el-button v-if="writable && (boxes.length || record.expertPestName) && record.handlingStatus !== 'treated' && record.expertStatus !== 'rejected'"
          :icon="DocumentChecked" @click="emit('treat', detail)">记入打药农事并结案</el-button>
        <el-button v-if="writable" :icon="EditPen" @click="emit('review', record)">专家复核</el-button>
        <el-button v-if="writable && drawable" :icon="EditPen" @click="emit('review', record, true)">精修检测框</el-button>
      </div>
    </section>
  </div>
</template>
