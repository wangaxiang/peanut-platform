<script setup>
import { computed, ref, watch } from 'vue'
import PestPhoto from './PestPhoto.vue'

const props = defineProps({ record: Object, labels: Array })
const model = defineModel()
const emit = defineEmits(['negative'])
const svg = ref()
const selected = ref(null)
const category = ref('')
const mode = ref('add')
const draft = ref(null)
const undo = ref([])
const width = computed(() => props.record?.imageWidth)
const height = computed(() => props.record?.imageHeight)
const ready = computed(() => width.value > 0 && height.value > 0)
const aiBoxes = () => (props.record?.detections ?? []).filter(box =>
  box.bbox?.length === 4 && box.bbox.every(Number.isFinite) &&
  props.labels.some(label => label.name === box.name))
  .map(({ name, type, bbox }) => ({ name, type, bbox: [...bbox], source: 'ai_kept' }))
const baseline = computed(() => props.record.expertBoxes ?? aiBoxes())
const boxes = computed(() => model.value ?? baseline.value)
const xmin = b => Math.min(b[0], b[2])
const ymin = b => Math.min(b[1], b[3])
const clamp = (value, lo, hi) => Math.max(lo, Math.min(hi, value))
const handles = [[0, 1], [2, 1], [0, 3], [2, 3]]
watch(() => props.labels, labels => { if (!category.value) category.value = labels[0]?.name ?? '' }, { immediate: true })

function change(next) {
  undo.value.push(model.value)
  model.value = next
}
function undoStep() {
  model.value = undo.value.pop()
  selected.value = null
}
function reset(next, negative = false) {
  change(next)
  selected.value = null
  if (negative) emit('negative')
}
function select(index) {
  selected.value = index
  category.value = boxes.value[index].name
  mode.value = 'edit'
}
function applyCategory() {
  const label = props.labels.find(item => item.name === category.value)
  const box = boxes.value[selected.value]
  if (!label || !box || box.name === label.name) return
  change(boxes.value.map((item, index) => index === selected.value ? {
    ...item, name: label.name, type: label.type, source: item.source === 'expert_added' ? item.source : 'ai_adjusted',
  } : item))
}
function remove() {
  change(boxes.value.filter((_, i) => i !== selected.value))
  selected.value = null
}
function pointer(event) {
  const transform = svg.value.getScreenCTM()
  if (!transform) return null
  const { x, y } = new DOMPoint(event.clientX, event.clientY).matrixTransform(transform.inverse())
  return [clamp(x, 0, width.value), clamp(y, 0, height.value)]
}
function start(event, index = null, corner = null) {
  if (event.button !== 0 || draft.value) return
  const point = pointer(event)
  if (!point) return
  if (mode.value === 'edit' && index === null) { selected.value = null; return }
  if (mode.value === 'add' && corner === null) index = null
  if (index !== null) select(index)
  const label = props.labels.find(item => item.name === category.value)
  if (!label) return
  const box = index === null ? { name: label.name, type: label.type, bbox: [...point, ...point], source: 'expert_added' }
    : boxes.value[index]
  const origin = [...box.bbox]
  draft.value = { id: event.pointerId, index, corner, point, origin, box: { ...box, bbox: [...origin] } }
  svg.value.setPointerCapture(event.pointerId)
}
function move(event) {
  const edit = draft.value
  if (!edit || event.pointerId !== edit.id) return
  const point = pointer(event)
  if (!point) return
  const [x, y] = point
  const [x1, y1, x2, y2] = edit.origin
  if (edit.index === null) {
    edit.box.bbox = [Math.min(x1, x), Math.min(y1, y), Math.max(x1, x), Math.max(y1, y)]
  } else if (edit.corner) {
    const [cx, cy] = edit.corner
    edit.box.bbox[cx] = cx === 0 ? clamp(x, 0, x2 - 1) : clamp(x, x1 + 1, width.value)
    edit.box.bbox[cy] = cy === 1 ? clamp(y, 0, y2 - 1) : clamp(y, y1 + 1, height.value)
  } else {
    const dx = clamp(x - edit.point[0], -x1, width.value - x2)
    const dy = clamp(y - edit.point[1], -y1, height.value - y2)
    edit.box.bbox = [x1 + dx, y1 + dy, x2 + dx, y2 + dy]
  }
}
function finish(event) {
  const edit = draft.value
  if (!edit || event.pointerId !== edit.id) return
  move(event)
  draft.value = null
  const [x1, y1, x2, y2] = edit.box.bbox
  if (x2 - x1 < 1 || y2 - y1 < 1 || edit.origin.every((value, i) => value === edit.box.bbox[i])) return
  if (edit.box.source === 'ai_kept') edit.box.source = 'ai_adjusted'
  if (edit.index === null) {
    selected.value = boxes.value.length
    change([...boxes.value, edit.box])
    mode.value = 'edit'
  } else {
    change(boxes.value.map((box, index) => index === edit.index ? edit.box : box))
  }
}
const shown = computed(() => draft.value?.index != null
  ? boxes.value.map((box, i) => i === draft.value.index ? draft.value.box : box)
  : boxes.value)
const grip = computed(() => Math.max(width.value, height.value) / 45)
</script>

<template>
  <section v-if="ready" class="pest-annotator">
    <div class="pest-section-head"><h3>精修检测框</h3><span class="pest-badge">{{ boxes.length }} 个目标框</span></div>
    <div class="pest-actions">
      <el-button :type="mode === 'add' ? 'primary' : 'default'" @click="mode = 'add'; selected = null">画新框</el-button>
      <el-button :type="mode === 'edit' ? 'primary' : 'default'" @click="mode = 'edit'">移动与调框</el-button>
      <el-select v-model="category" aria-label="标注病虫害类别" placeholder="选择病虫害">
        <el-option v-for="label in labels" :key="label.name" :label="label.name" :value="label.name" />
      </el-select>
    </div>
    <div class="pest-annotator-image" :style="{ aspectRatio: width + ' / ' + height }">
      <PestPhoto :path="record.imageUrl" alt="专家标注原图" />
      <svg ref="svg" :viewBox="'0 0 ' + width + ' ' + height" aria-label="目标框标注画布"
        @pointerdown="start($event)" @pointermove="move" @pointerup="finish" @pointercancel="draft = null">
        <g v-for="(box, index) in shown" :key="index" :class="[box.type, { 'is-selected': selected === index }]">
          <rect class="pest-annotation-box" :class="[box.type, { 'is-selected': selected === index }]" :x="xmin(box.bbox)" :y="ymin(box.bbox)"
            :width="box.bbox[2]-box.bbox[0]" :height="box.bbox[3]-box.bbox[1]" @pointerdown.stop="start($event, index)" />
          <template v-if="selected === index && mode === 'edit'">
            <circle v-for="corner in handles" :key="corner.join()" :cx="box.bbox[corner[0]]" :cy="box.bbox[corner[1]]"
              :r="grip" class="pest-annotation-handle" @pointerdown.stop="start($event, index, corner)" />
          </template>
        </g>
        <rect v-if="draft && draft.index === null" class="pest-annotation-box pest-annotation-draft"
          :x="xmin(draft.box.bbox)" :y="ymin(draft.box.bbox)"
          :width="draft.box.bbox[2]-draft.box.bbox[0]" :height="draft.box.bbox[3]-draft.box.bbox[1]" />
      </svg>
    </div>
    <div v-if="boxes.length" class="pest-actions">
      <el-button v-for="(box, index) in boxes" :key="index" :plain="selected !== index" type="primary"
        @click="select(index)">{{ index+1 }} · {{ box.name }}</el-button>
    </div>
    <div class="pest-actions">
      <el-button :disabled="selected === null || !category" @click="applyCategory">改所选框类别</el-button>
      <el-button :disabled="selected === null" type="danger" plain @click="remove">删除所选框</el-button>
      <el-button :disabled="!undo.length" @click="undoStep">撤销一步</el-button>
      <el-button @click="reset(aiBoxes())">重置为 AI 原始框</el-button>
      <el-button type="warning" plain @click="reset([], true)">清空全部框（负样本）</el-button>
    </div>
  </section>
  <p v-else class="pest-warning">该记录缺少原图尺寸，仍可提交文字复核。</p>
</template>
