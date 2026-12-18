<script setup>
import { withDecodedBlob } from '../api/blobError'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { View, Hide, ChatDotRound, EditPen, DocumentChecked } from '@element-plus/icons-vue'
import PestEvidence from './PestEvidence.vue'
import PestPhoto from './PestPhoto.vue'
import { getPestHeatmap, pestError, severity, handlingStatuses, percent, sprayText } from '../api/pest'

const props = defineProps({ detail: Object, writable: Boolean, sprayLink: String })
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
const evidenceOpen = ref(false)
let heatRequest
const expertBoxes = computed(() => record.value?.expertBoxes ?? props.detail?.expertBoxes)
const namedBoxes = items => (items ?? []).filter(box => typeof box?.name === 'string' && box.name)
const diagnoses = computed(() => namedBoxes(expertBoxes.value ?? record.value?.detections))
const primaryName = computed(() => record.value?.expertPestName || diagnoses.value[0]?.name)
const boxes = computed(() => showAi.value ? namedBoxes(record.value?.detections) : diagnoses.value)
const suspects = computed(() => props.detail?.suspectedDetections ?? record.value?.suspectedDetections ?? [])
const overlays = computed(() => showSuspects.value ? [...boxes.value, ...suspects.value] : boxes.value)
const engine = computed(() => ({ onnxruntime: 'ONNX 加速', pytorch: 'PyTorch' })[props.detail?.inferenceEngine] ?? props.detail?.inferenceEngine)
const slicing = { adaptive:'自适应局部精检', fixed_sahi:'固定 SAHI', standard:'普通全图' }
const diagnosisName = computed(() => {
  if (record.value.expertStatus === 'rejected') return '专家复核为误报'
  return record.value.expertPestName || [...new Set(diagnoses.value.map(box => box.name))].join('、') || '本次未检出病虫害'
})
const diagnosisTone = computed(() => ({ high:'danger', medium:'warn' })[record.value.severity] ?? 'normal')
const canTreat = computed(() => props.writable && (diagnoses.value.length || record.value.expertPestName)
  && record.value.handlingStatus !== 'treated' && record.value.expertStatus !== 'rejected')
const prioritizeTreat = computed(() => canTreat.value && props.detail.sprayWindow?.status === 'potential')
const evidenceSummary = computed(() => {
  const check = props.detail.agronomicCheck
  const values = diagnoses.value.map(box => box.confidence).filter(Number.isFinite)
  const prior = { consistent:'已通过农艺先验核验', caution:'农艺先验建议复核' }[check?.status]
  return [prior, values.length ? '最高置信度 ' + percent(Math.max(...values)) : '', '展开查看推理与关联证据'].filter(Boolean).join(' · ')
})
const supportingEvidence = computed(() => {
  const {videoSummary, ...evidence} = props.detail
  return evidence
})
function openEvidence(index) {
  active.value = index
  evidenceOpen.value = true
}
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
  evidenceOpen.value = false
  clearHeat()
})
</script>

<template>
  <div v-if="record" class="pest-inspector">
    <header class="pest-section-head">
      <div><h2>{{ primaryName || '影像检视' }}</h2><p>{{ record.simulated ? '演示样本 · ' : '' }}{{ boxes.length }} 个目标</p></div>
      <div class="pest-inspector-tools pest-actions">
        <el-button size="small" :icon="showBoxes ? Hide : View" :aria-pressed="showBoxes" :disabled="!drawable || !overlays.length || !!frame"
          @click="showBoxes = !showBoxes">{{ showBoxes ? '隐藏画框' : '显示画框' }}</el-button>
        <el-button size="small" :disabled="!!frame" :aria-pressed="heatVisible" @click="toggleHeat">AI 关注热力图</el-button>
        <el-button v-if="suspects.length" size="small" :disabled="!!frame" :aria-pressed="showSuspects"
          @click="showSuspects = !showSuspects; showBoxes = true; active = null">{{ showSuspects ? '隐藏' : '显示' }}疑似病灶（{{ suspects.length }}）</el-button>
        <el-button v-if="expertBoxes != null" size="small" :disabled="!!frame" :aria-pressed="showAi"
          @click="showAi = !showAi; showBoxes = true; active = null">{{ showAi ? '查看专家框' : '对照 AI 原判框' }}</el-button>
      </div>
    </header>
    <p v-if="heatVisible && !frame" class="pest-muted" role="status">{{ heatUrl ? '暖色代表较高关注' : '正在生成热力图' }}</p>
    <p v-if="heatError" class="pest-warning" role="alert">{{ heatError }}</p>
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
                <rect class="pest-target" :x="box.bbox[0]" :y="box.bbox[1]" :width="box.bbox[2] - box.bbox[0]" :height="box.bbox[3] - box.bbox[1]"
                  @click="openEvidence(index)" />
                <rect class="pest-box-tag" v-bind="tag(box)" :rx="fontSize * .76" />
                <text :x="tag(box).x + fontSize * .55" :y="tag(box).y + fontSize * 1.13">{{ box.name }}</text>
              </g>
            </template>
          </svg>
        </Transition>
      </div>
    </figure>
    <section class="bp-decision-hero pest-diagnosis-hero" :data-tone="diagnosisTone" aria-label="诊断结论">
      <div class="pest-diagnosis-copy">
        <h2>{{ diagnosisName }}</h2>
        <div class="pest-actions">
          <span v-if="severity[record.severity]" class="pest-badge" :data-severity="record.severity">{{ severity[record.severity] }}</span>
          <span class="pest-badge">{{ handlingStatuses[record.handlingStatus] || '处置状态待核实' }}</span>
          <span class="pest-badge" :data-weather="detail.sprayWindow?.status">{{ sprayText(detail.sprayWindow) }}</span>
          <span v-if="record.simulated" class="pest-badge is-simulated">演示数据</span>
          <span v-if="record.expertStatus==='revised'" class="pest-badge is-revised">专家改判</span>
        </div>
        <p v-if="detail.sprayWindow?.reasons?.length" class="pest-diagnosis-weather">{{ detail.sprayWindow.reasons.join(' · ') }}</p>
      </div>
      <div class="pest-diagnosis-controls">
        <el-button v-if="writable && sprayLink" tag="a" :href="sprayLink" class="pest-spray-link" type="primary">一键生成施药处方</el-button>
        <el-button v-if="prioritizeTreat" type="primary" :icon="DocumentChecked" @click="emit('treat', detail)">记入打药农事并结案</el-button>
        <el-button v-else type="primary" :plain="!!sprayLink" :icon="ChatDotRound" @click="emit('ask', record, detail.sprayWindow)">AI 深度问诊配药</el-button>
        <div class="pest-actions">
          <el-button v-if="prioritizeTreat" size="small" link :icon="ChatDotRound" @click="emit('ask', record, detail.sprayWindow)">AI 深度问诊配药</el-button>
          <el-button v-else-if="canTreat" size="small" link :icon="DocumentChecked" @click="emit('treat', detail)">记入打药农事并结案</el-button>
          <el-button v-if="writable" size="small" link :icon="EditPen" @click="emit('review', record)">专家复核</el-button>
          <el-button v-if="writable && drawable" size="small" link :icon="EditPen" @click="emit('review', record, true)">精修检测框</el-button>
        </div>
      </div>
    </section>
    <PestEvidence v-if="detail.videoSummary" :detail="{ videoSummary: detail.videoSummary }" :frame="frame" @frame="frame = $event" />
    <section v-if="detail.advice?.length || record.expertReviewer" class="pest-prescription" aria-label="防治建议">
      <p v-if="record.expertReviewer" class="pest-review-note">
        <strong>{{ record.expertReviewer }} · 专家复核</strong>
        <span v-if="record.expertPestName">改判为 {{ record.expertPestName }}</span>
        <span v-if="record.expertAdvice">{{ record.expertAdvice }}</span>
      </p>
      <article v-for="item in detail.advice" :key="item.name" class="pest-advice">
        <h3>{{ item.name }}防治建议</h3>
        <dl>
          <div v-if="item.culturalControl"><dt>农业防治</dt><dd>{{ item.culturalControl }}</dd></div>
          <div v-if="item.pesticideReference"><dt>药剂参考</dt><dd>{{ item.pesticideReference }}</dd></div>
          <div v-if="item.safety"><dt class="pest-advice-safety">安全提示</dt><dd>{{ item.safety }}</dd></div>
        </dl>
      </article>
    </section>
    <details class="pest-evidence-details" :open="evidenceOpen" @toggle="evidenceOpen=$event.currentTarget.open">
      <summary>{{ evidenceSummary }}</summary>
      <div v-if="detail.agronomicCheck" class="pest-agronomic" :data-prior="detail.agronomicCheck.status">
        <div><strong>农艺时空先验核验</strong><span class="pest-badge">{{ detail.agronomicCheck.stage }}</span></div>
        <p>{{ detail.agronomicCheck.summary }}</p>
      </div>
      <section v-if="engine || drawable || detail.slicingMode || Number.isFinite(detail.inferenceMs) || Number.isFinite(detail.slicingTiles)" class="pest-inference">
        <h3>模型推理详情</h3>
        <p class="pest-actions">
          <span v-if="engine" class="pest-badge">{{ engine }}</span>
          <span v-if="Number.isFinite(detail.inferenceMs)" class="pest-badge">耗时 {{ detail.inferenceMs }} ms</span>
          <span v-if="detail.slicingMode" class="pest-badge">{{ slicing[detail.slicingMode] || detail.slicingMode }}</span>
          <span v-if="Number.isFinite(detail.slicingTiles)" class="pest-badge">{{ detail.slicingTiles }} 切片</span>
          <span v-if="drawable" class="pest-badge">{{ record.imageWidth }} × {{ record.imageHeight }} px</span>
        </p>
      </section>
      <section v-if="overlays.length" class="pest-inference">
        <h3>检出目标</h3>
        <div class="pest-box-list">
          <button v-for="(box, index) in overlays" :key="index" type="button" :class="[box.type, { 'is-active': active === index }]"
            :aria-pressed="active === index" @pointerenter="$event.pointerType === 'mouse' && (active = index)"
            @pointerleave="$event.pointerType === 'mouse' && (active = null)" @focus="active = index" @blur="active = null"
            @click="active = index">
            <strong>{{ box.name }}</strong>
            <span v-if="index>=boxes.length">疑似病灶</span>
            <span>{{ Number.isFinite(box.confidence) ? '置信度 ' + percent(box.confidence) : '专家标注' }}</span>
            <small v-if="Number.isFinite(box.areaMu)">{{ box.areaMu.toFixed(3) }} 亩</small>
            <span v-if="detail.alerts && index<boxes.length">{{ alerts.has(box.name) ? '已预警' : '已记录' }}</span>
          </button>
        </div>
      </section>
      <PestEvidence :detail="supportingEvidence" @detail="emit('detail', $event)" />
    </details>
  </div>
</template>
