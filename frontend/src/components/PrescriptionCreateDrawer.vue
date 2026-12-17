<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { Aim, Crop, Location, MapLocation, Plus, Sunny } from '@element-plus/icons-vue'
import { ElDrawer } from 'element-plus'
import { useScenarioStore } from '../stores/scenario'
import { createPrescription, errorMessage, getPrescriptionContext, number, pestNames, dateTime } from '../api/prescriptions'

const scenarios = useScenarioStore()
const props = defineProps({ modelValue: Boolean, fields: Array, initial: Object })
const emit = defineEmits(['update:modelValue', 'created'])
const ctx = ref(null), error = ref(''), loading = ref(false), saving = ref(false)
const form = reactive({ fieldId: undefined, mapType: 'fertilize', flightId: undefined, targetPestCode: undefined,
  title: '', growthStage: '', gridSizeM: 15, targetYieldKgMu: 350, applicatorMode: 'spreader', chemicalName: '', waterVolumeLPerMu: undefined })
const stages = ['播种期','出苗期','苗期','花针期','结荚期','饱果期','收获期','已收获/休耕']
const equipment = computed(() => form.mapType === 'fertilize'
  ? [['spreader','变量撒施机'],['manual','人工'],['drone','植保无人机']]
  : [['drone','植保无人机'],['boom_sprayer','喷杆机'],['manual','人工']])
watch(() => form.mapType, type => { form.applicatorMode = type === 'fertilize' ? 'spreader' : 'drone' })
const strategy = computed(() => ({
  花针期: '控氮补钙、增钾补磷', 结荚期: '控氮补钙、增钾补磷', 饱果期: '停氮补磷钾，防早衰',
  收获期: '收获期停止施肥', '已收获/休耕': '已收获或休耕，停止作业',
})[form.growthStage] || '平衡氮磷钾，促根壮苗')
const includeSimulated = ref(false)
const targets = computed(() => ctx.value?.pest.hotspots.filter(p => p.pestCode === form.targetPestCode) || [])
const hasReal = computed(() => targets.value.some(p => !p.simulated))
const demoAvailable = computed(() => form.mapType === 'spray' && targets.value.length > 0 && !hasReal.value)
watch(() => [form.mapType, form.targetPestCode, form.fieldId], () => { includeSimulated.value = false }, { flush:'sync' })
const recommended = computed(() => ctx.value?.pest?.recommended)
const counts = computed(() => Object.values(ctx.value?.pest?.counts || {}).reduce((a,b) => a+b, 0))

watch([() => props.modelValue, () => props.fields?.[0]?.id], ([open], previous) => {
  if (!open || (previous?.[0] && form.fieldId)) return
  Object.assign(form, { fieldId: props.initial?.fieldId || props.fields?.[0]?.id, mapType: props.initial?.mapType === 'spray' ? 'spray' : 'fertilize',
    flightId: undefined, targetPestCode: undefined, title: '', growthStage: '', gridSizeM: 15,
    targetYieldKgMu: 350, applicatorMode: props.initial?.mapType === 'spray' ? 'drone' : 'spreader', chemicalName: '', waterVolumeLPerMu: undefined })
}, { immediate:true })
watch([() => props.modelValue, () => form.fieldId, () => scenarios.revision], async ([open, id], _, cleanup) => {
  ctx.value = null
  error.value = ''
  if (!open || !id) { loading.value=false; return }
  const controller = new AbortController()
  cleanup(() => controller.abort())
  loading.value = true
  try {
    const result = await getPrescriptionContext(id, controller.signal)
    if (controller.signal.aborted) return
    ctx.value = result
    form.growthStage = stages.includes(result.field.growthStage) ? result.field.growthStage : ''
    const reuse = Number(props.initial?.fieldId) === Number(id)
    form.flightId = (reuse && props.initial?.flightId) || result.flights[0]?.id
    form.targetPestCode = (reuse && props.initial?.targetPestCode) || result.pest.recommended?.code || 'leaf_spot'
    includeSimulated.value = reuse && demoAvailable.value && [true,1,'1'].includes(props.initial?.includeSimulated)
    form.chemicalName = ''
  } catch (cause) {
    if (!controller.signal.aborted) error.value = await errorMessage(cause)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate:true })
async function submit() {
  if (!ctx.value || saving.value || !form.growthStage || (form.mapType === 'spray' && !form.targetPestCode)) return
  error.value = ''
  saving.value = true
  try {
    const spray = form.mapType === 'spray'
    const includeSimulatedHotspots = demoAvailable.value && includeSimulated.value
    const hasTargetHotspots = hasReal.value || includeSimulatedHotspots
    const sourceMode = spray
      ? (hasTargetHotspots ? 'pest_hotspot' : 'template_manual')
      : (form.flightId ? 'ndvi_soil' : 'template_manual')
    const record = await createPrescription({
      fieldId: form.fieldId, flightId: form.flightId, mapType: form.mapType, growthStage: form.growthStage,
      title: form.title.trim() || (ctx.value.field.name + ' · ' + (spray ? '变量施药' : '变量施肥')),
      sourceMode, includeSimulatedHotspots, gridSizeM: form.gridSizeM, applicatorMode: form.applicatorMode,
      targetYieldKgMu: spray ? undefined : form.targetYieldKgMu, targetPestCode: spray ? form.targetPestCode : undefined,
      chemicalName: spray ? form.chemicalName.trim() || undefined : undefined,
      waterVolumeLPerMu: spray ? form.waterVolumeLPerMu ?? undefined : undefined,
    })
    emit('created', record)
    emit('update:modelValue', false)
  } catch (cause) { error.value = await errorMessage(cause) }
  finally { saving.value = false }
}
</script>

<template>
  <el-drawer :model-value="modelValue" append-to-body class="ps-drawer" size="min(100%, 560px)"
             title="新建处方图" :close-on-click-modal="!saving" @update:model-value="v => emit('update:modelValue',v)">
    <form class="ps-drawer-body" @submit.prevent="submit">
      <label class="ps-control-label">作业地块
        <el-select v-model="form.fieldId" filterable aria-label="作业地块" placeholder="选择地块">
          <el-option v-for="f in fields" :key="f.id" :label="f.name" :value="f.id" />
        </el-select>
      </label>
      <p v-if="loading" role="status" class="ps-muted">正在读取地块画像、影像和传感器数据…</p>
      <div v-if="ctx" class="ps-field-insight">
        <div><Location /> <span>{{ ctx.field.name }}</span><strong>{{ number(Number(ctx.field.areaMu)) }} 亩</strong></div>
        <div><Sunny /> <span>{{ ctx.field.variety || '品种待完善' }}</span><strong>{{ ctx.field.growthStage || '生育期待确认' }}</strong></div>
        <div><MapLocation /> <span>{{ ctx.flights.length }} 次 NDVI 航次</span><strong>近 14 天 {{ counts }} 条病虫害记录</strong></div>
      </div>
      <div class="ps-create-types" role="group" aria-label="处方类型">
        <button type="button" class="ps-type-card" :class="{ picked: form.mapType==='fertilize' }" :aria-pressed="form.mapType==='fertilize'" @click="form.mapType='fertilize'">
          <span class="ps-type-icon"><Crop /></span><strong>精准变量施肥</strong>
          <span>{{ form.growthStage ? form.growthStage + ' · ' : '' }}{{ strategy }}</span>
        </button>
        <button type="button" class="ps-type-card ps-type-spray" :class="{ picked: form.mapType==='spray' }" :aria-pressed="form.mapType==='spray'" @click="form.mapType='spray'">
          <span class="ps-type-icon"><Aim /></span><strong>精准变量施药</strong>
          <span v-if="recommended">{{ recommended.name }} {{ ctx.pest.counts[recommended.code] }} 条 · {{ recommended.chemical }}</span>
          <span v-else>结合热点与 NDVI 识别重点区域</span>
        </button>
      </div>
      <label v-if="ctx && !stages.includes(ctx.field.growthStage)" class="ps-control-label">当前生育期
        <el-select v-model="form.growthStage" placeholder="确认生育期" aria-label="当前生育期"><el-option v-for="s in stages" :key="s" :label="s" :value="s" /></el-select>
      </label>
      <label v-if="form.mapType==='spray'" class="ps-control-label">防治对象
        <el-select v-model="form.targetPestCode" placeholder="选择防治对象" aria-label="防治对象">
          <el-option v-for="(name, code) in pestNames" :key="code" :label="name" :value="code" />
        </el-select>
      </label>
      <p v-if="ctx && form.mapType==='spray' && !counts" class="ps-muted">当前无近期病虫害记录，请核对防治对象。无热点时将生成均匀参考模板。</p>
      <label v-if="demoAvailable" class="ps-check">
        <input v-model="includeSimulated" type="checkbox">包含演示样本病虫落点（生成演练差异化变量图）
      </label>
      <details v-if="ctx" class="ps-details">
        <summary>进阶参数</summary>
        <div class="ps-form-grid">
          <label class="ps-control-label">处方名称<el-input v-model="form.title" aria-label="处方名称" :maxlength="160" placeholder="按地块自动命名" /></label>
          <label v-if="stages.includes(ctx.field.growthStage)" class="ps-control-label">生育期
            <el-select v-model="form.growthStage" aria-label="生育期"><el-option v-for="s in stages" :key="s" :label="s" :value="s" /></el-select>
          </label>
          <label class="ps-control-label">网格幅宽
            <el-select v-model="form.gridSizeM" aria-label="网格幅宽"><el-option v-for="n in [10,15,20]" :key="n" :value="n" :label="n+' m'" /></el-select>
          </label>
          <label class="ps-control-label">作业机具
            <el-select v-model="form.applicatorMode" aria-label="作业机具"><el-option v-for="[id,label] in equipment" :key="id" :label="label" :value="id" /></el-select>
          </label>
          <label class="ps-control-label">NDVI 航次
            <el-select v-model="form.flightId" aria-label="NDVI 航次" placeholder="暂无 NDVI 航次">
              <el-option v-if="form.flightId && !ctx.flights.some(f=>f.id===form.flightId)" :value="form.flightId" :label="'航次 #'+form.flightId" />
              <el-option v-for="f in ctx.flights" :key="f.id" :value="f.id" :label="'#'+f.id+' · '+dateTime(f.endTime || f.createdAt)" />
            </el-select>
          </label>
          <label v-if="form.mapType==='fertilize'" class="ps-control-label">目标产量（kg/亩）
            <el-input-number v-model="form.targetYieldKgMu" :min="200" :max="600" :step="10" aria-label="目标产量" />
          </label>
          <template v-else>
            <label class="ps-control-label">药剂名称<el-input v-model="form.chemicalName" :maxlength="120" aria-label="药剂名称" :placeholder="recommended?.code===form.targetPestCode ? recommended.chemical : '按防治对象推荐'" /></label>
            <label class="ps-control-label">兑水（L/亩）<el-input-number v-model="form.waterVolumeLPerMu" :min="0.01" :max="999999" :step="0.5" :precision="2" aria-label="亩兑水量" :placeholder="form.applicatorMode==='drone' ? '2.0' : '30.0'" /></label>
          </template>
        </div>
      </details>
      <p v-if="error" class="ps-error" role="alert">{{ error }}</p>
      <div class="ps-drawer-actions">
        <el-button :disabled="saving" @click="emit('update:modelValue',false)">取消</el-button>
        <el-button type="primary" :icon="Plus" native-type="submit" :loading="saving"
                   :disabled="!ctx || !form.growthStage || (form.mapType==='spray'&&!form.targetPestCode)">生成处方图</el-button>
      </div>
    </form>
  </el-drawer>
</template>
