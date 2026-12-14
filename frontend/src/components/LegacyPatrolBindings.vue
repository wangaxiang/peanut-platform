<script setup>
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getDevices } from '../api/devices'
import { getLegacyBindings, mapLegacyTask, requestMessage } from '../api/patrol'

const props = defineProps({ fieldId: Number, open: Boolean })
const emit = defineEmits(['close', 'mapped'])
const page = ref(1)
const result = ref(null)
const loading = ref(false)
const listError = ref('')
const task = ref(null)
const drones = ref([])
const droneId = ref()
const searching = ref(false)
const saving = ref(false)
const searchError = ref('')
const saveError = ref('')
let searchRequest = 0

async function load() {
  loading.value = true
  listError.value = ''
  try {
    result.value = await getLegacyBindings({ fieldId: props.fieldId, page: page.value - 1, size: 10 })
    if (!result.value.content.length && page.value > 1) page.value--
  } catch (error) {
    listError.value = requestMessage(error, '无法读取待核对任务')
  } finally {
    loading.value = false
  }
}

async function search(keyword = '') {
  const current = ++searchRequest
  searching.value = true
  searchError.value = ''
  try {
    const { content } = await getDevices({ taskFieldId: task.value.fieldId, keyword, online: true, size: 50 })
    if (current !== searchRequest) return
    const selected = drones.value.find(row => row.id === droneId.value)
    drones.value = selected && !content.some(row => row.id === selected.id) ? [selected, ...content] : content
  } catch (error) {
    if (current === searchRequest) searchError.value = requestMessage(error, '无法读取无人机')
  } finally {
    if (current === searchRequest) searching.value = false
  }
}

function review(row) {
  task.value = row
  droneId.value = undefined
  drones.value = []
  saveError.value = ''
  search()
}

async function save() {
  if (saving.value) return
  saving.value = true
  saveError.value = ''
  try {
    await mapLegacyTask(task.value.id, droneId.value)
    searchRequest++
    task.value = null
    emit('mapped')
    ElMessage.success('已保存历史任务绑定')
    await load()
  } catch (error) {
    saveError.value = requestMessage(error, '无法保存历史任务绑定')
  } finally {
    saving.value = false
  }
}

watch(page, load, { immediate: true })
</script>

<template>
  <el-dialog :model-value="open" title="核对历史巡田任务" width="min(800px, 94vw)"
    class="ops-drawer" :before-close="done => { if (!saving) done() }"
    @update:model-value="open => { if (!open) emit('close') }">
    <p class="ops-muted">对照设备台账和原始巡田记录，确认实际执行任务的无人机。</p>
    <p v-if="listError" role="alert" class="monitor-error">
      {{ listError }} <el-button @click="load">重试</el-button>
    </p>
    <div v-else class="monitor-table-wrap" :aria-busy="loading">
      <table class="monitor-table">
        <thead><tr><th>任务</th><th>地块</th><th>原序列号</th><th>飞行记录</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="row in result?.content" :key="row.id">
            <td>{{ row.taskName }}</td><td>{{ row.fieldName }}</td><td>{{ row.originalSerial }}</td><td>{{ row.flightCount }}</td>
            <td><el-button :disabled="loading || saving" @click="review(row)">核对并绑定</el-button></td>
          </tr>
          <tr v-if="!result?.content.length"><td colspan="5" class="monitor-empty">{{ loading ? '正在加载…' : '暂无待核对任务' }}</td></tr>
        </tbody>
      </table>
    </div>
    <el-pagination v-if="result?.totalElements > 10" v-model:current-page="page" :page-size="10"
      :total="result.totalElements" :disabled="loading || saving" layout="prev, pager, next" />
    <form v-if="task" class="dialog-form legacy-binding-form" @submit.prevent="save">
      <label for="legacy-drone">{{ task.taskName }} · 选择无人机</label>
      <small v-if="task.status === 'active'">此任务已启用。有定时计划时，绑定后将按原计划执行。</small>
      <small v-if="task.requiresDock">此任务需要已启用且在线的关联机库。</small>
      <el-select id="legacy-drone" v-model="droneId" aria-label="选择核对后的无人机" filterable remote
        :remote-method="search" :loading="searching" :disabled="saving" placeholder="选择核对后的无人机"
        no-data-text="暂无已启用且在线的无人机">
        <el-option v-for="drone in drones" :key="drone.id" :value="drone.id"
          :label="[drone.deviceName, drone.deviceSn, drone.parentDeviceName].filter(Boolean).join(' · ')" />
      </el-select>
      <p v-if="searchError" role="alert" class="monitor-error">{{ searchError }} <el-button @click="search()">重试</el-button></p>
      <p v-if="saveError" role="alert" class="monitor-error">{{ saveError }}</p>
      <div class="dialog-actions">
        <el-button native-type="submit" type="primary" :loading="saving" :disabled="!droneId">确认绑定</el-button>
      </div>
    </form>
  </el-dialog>
</template>

<style scoped>
.legacy-binding-form { margin-top: 16px; }
</style>
