<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { CircleCheck, CopyDocument, Delete } from '@element-plus/icons-vue'
import { ElDrawer, ElMessage, ElMessageBox } from 'element-plus'
import {
  createIrrigationDevice, deviceStatuses, retireIrrigationDevice, updateIrrigationDevice, formatZoneLabel,
} from '../api/irrigation'
import { errorMessage } from '../api/prescriptions'

const props = defineProps({
  modelValue: Boolean,
  fieldId: Number,
  fields: { type: Array, default: () => [] },
  device: { type: Object, default: null },
})
const emit = defineEmits(['update:modelValue', 'saved', 'retired'])

const open = computed({
  get: () => props.modelValue,
  set: value => emit('update:modelValue', value),
})
const editing = computed(() => Boolean(props.device))
const saving = ref(false)
const retiring = ref(false)
const createdCredentials = ref(null)
const createdSn = ref('')

const form = reactive({
  fieldId: undefined,
  accessMode: 'real',
  deviceSn: '',
  deviceName: '',
  zoneCount: 4,
  zoneNames: ['1#东区', '2#西区', '3#南区', '4#北区'],
  maxFlowLmin: 60,
  status: 'active',
  remark: '',
})

function syncZoneNames(count) {
  const n = Math.max(1, Math.min(16, Number(count) || 1))
  const next = []
  for (let i = 0; i < n; i++) {
    next.push(form.zoneNames[i]?.trim() ? form.zoneNames[i] : `分区 ${i + 1}`)
  }
  form.zoneNames = next
}

watch(() => props.modelValue, visible => {
  if (!visible) return
  createdCredentials.value = null
  createdSn.value = ''
  if (props.device) {
    form.fieldId = props.device.fieldId
    form.accessMode = props.device.accessMode || 'real'
    form.deviceSn = props.device.deviceSn || ''
    form.deviceName = props.device.deviceName || ''
    form.zoneCount = props.device.zoneCount || 1
    form.zoneNames = Array.isArray(props.device.zoneNames) && props.device.zoneNames.length
      ? [...props.device.zoneNames]
      : Array.from({ length: form.zoneCount }, (_, i) => `分区 ${i + 1}`)
    form.maxFlowLmin = Number(props.device.maxFlowLmin) || 60
    form.status = props.device.status || 'active'
    form.remark = props.device.remark || ''
  } else {
    form.fieldId = props.fieldId ?? props.fields[0]?.id
    form.accessMode = 'real'
    form.deviceSn = ''
    form.deviceName = ''
    form.zoneCount = 4
    form.zoneNames = ['1#东区', '2#西区', '3#南区', '4#北区']
    form.maxFlowLmin = 60
    form.status = 'active'
    form.remark = ''
  }
})

watch(() => form.zoneCount, value => syncZoneNames(value))

async function copyText(text, label) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label}已复制`)
  } catch {
    ElMessage.info(`请手动复制：${text}`)
  }
}

async function submit() {
  if (saving.value) return
  if (!form.fieldId) {
    ElMessage.warning('请先选择所属地块')
    return
  }
  if (!editing.value && !/^[A-Za-z0-9_-]{1,64}$/.test(form.deviceSn.trim())) {
    ElMessage.warning('设备序列号须为 1–64 位字母、数字、下划线或连字符')
    return
  }
  if (!form.deviceName.trim()) {
    ElMessage.warning('请填写控制器名称')
    return
  }
  const names = form.zoneNames.slice(0, form.zoneCount).map((name, i) => name?.trim() || `分区 ${i + 1}`)
  saving.value = true
  try {
    if (editing.value) {
      const updated = await updateIrrigationDevice(props.device.id, {
        fieldId: form.fieldId,
        deviceName: form.deviceName.trim(),
        zoneCount: form.zoneCount,
        zoneNames: names,
        maxFlowLmin: form.maxFlowLmin,
        status: form.status,
        remark: form.remark.trim() || null,
      })
      ElMessage.success('控制器配置已保存')
      emit('saved', updated)
      open.value = false
    } else {
      const created = await createIrrigationDevice({
        fieldId: form.fieldId,
        deviceSn: form.deviceSn.trim(),
        deviceName: form.deviceName.trim(),
        accessMode: form.accessMode,
        zoneCount: form.zoneCount,
        zoneNames: names,
        maxFlowLmin: form.maxFlowLmin,
        remark: form.remark.trim() || null,
      })
      emit('saved', created)
      if (created.mqttCredentials) {
        createdCredentials.value = created.mqttCredentials
        createdSn.value = created.deviceSn
        ElMessage.success('真实控制器已登记，请妥善保存一次性 MQTT 凭据')
      } else {
        ElMessage.success('模拟水肥控制器已登记，约 1–2 秒后自动上线')
        open.value = false
      }
    }
  } catch (cause) {
    ElMessage.error(await errorMessage(cause))
  } finally {
    saving.value = false
  }
}

async function retire() {
  if (!props.device || retiring.value) return
  try {
    await ElMessageBox.confirm(
      `退役后「${props.device.deviceName}」将停止收发控制指令且不可恢复，历史用水记录会完整保留。`,
      '确认退役水肥控制器？',
      { type: 'warning', confirmButtonText: '确认退役', cancelButtonText: '保留' },
    )
  } catch {
    return
  }
  retiring.value = true
  try {
    await retireIrrigationDevice(props.device.id)
    ElMessage.success('控制器已退役')
    emit('retired', props.device.id)
    open.value = false
  } catch (cause) {
    ElMessage.error(await errorMessage(cause))
  } finally {
    retiring.value = false
  }
}
</script>

<template>
  <el-drawer
    v-model="open"
    :title="editing ? '编辑水肥控制器' : '登记水肥控制器'"
    size="min(100vw, 480px)"
    class="ps-drawer"
  >
    <div v-if="createdCredentials" class="ps-drawer-body">
      <div class="ps-guard" data-level="ok" role="status">
        <CircleCheck aria-hidden="true" />
        <div>
          <strong>控制器已登记成功</strong>
          <p>以下 MQTT 接入密钥仅展示一次，关闭窗口后将无法再次查看完整密码。</p>
        </div>
      </div>

      <div class="irr-cred-box">
        <div class="irr-cred-row">
          <span>Username</span>
          <code>{{ createdCredentials.username }}</code>
          <el-button size="small" :icon="CopyDocument" @click="copyText(createdCredentials.username, 'Username')">复制</el-button>
        </div>
        <div class="irr-cred-row">
          <span>Client ID</span>
          <code>{{ createdCredentials.clientId }}</code>
          <el-button size="small" :icon="CopyDocument" @click="copyText(createdCredentials.clientId, 'Client ID')">复制</el-button>
        </div>
        <div class="irr-cred-row">
          <span>Password</span>
          <code>{{ createdCredentials.password }}</code>
          <el-button size="small" :icon="CopyDocument" @click="copyText(createdCredentials.password, 'Password')">复制</el-button>
        </div>
        <div class="irr-cred-row">
          <span>指令订阅</span>
          <code>irrigation/{{ createdSn }}/cmd</code>
          <el-button size="small" :icon="CopyDocument" @click="copyText(`irrigation/${createdSn}/cmd`, '指令 Topic')">复制</el-button>
        </div>
        <div class="irr-cred-row">
          <span>状态上报</span>
          <code>irrigation/{{ createdSn }}/status</code>
          <el-button size="small" :icon="CopyDocument" @click="copyText(`irrigation/${createdSn}/status`, '状态 Topic')">复制</el-button>
        </div>
      </div>

      <div class="ps-drawer-actions">
        <el-button type="primary" @click="open = false">我已妥善保存，返回控制台</el-button>
      </div>
    </div>

    <form v-else class="ps-drawer-body" @submit.prevent="submit">
      <div v-if="!editing" class="ps-control-label">
        <span>接入方式</span>
        <div class="irr-segmented" role="group" aria-label="水肥控制器接入方式">
          <button type="button" :aria-pressed="form.accessMode === 'real'" @click="form.accessMode = 'real'">真实硬件 (MQTT)</button>
          <button type="button" :aria-pressed="form.accessMode === 'simulated'" @click="form.accessMode = 'simulated'">模拟设备 (本地演练)</button>
        </div>
      </div>

      <label class="ps-control-label">
        <span>所属地块</span>
        <el-select v-model="form.fieldId" class="botanical-select" :persistent="false" filterable aria-label="所属地块">
          <el-option v-for="f in fields" :key="f.id" :value="f.id" :label="f.name" />
        </el-select>
      </label>

      <label v-if="!editing" class="ps-control-label">
        <span>设备序列号 (SN)</span>
        <el-input v-model="form.deviceSn" maxlength="64" placeholder="如 irr-east-01（字母/数字/_/-）" aria-label="设备序列号" />
      </label>

      <div v-else class="ps-control-label">
        <span>设备序列号</span>
        <div class="irr-serial-row">
          <code>{{ device.deviceSn }}</code>
          <el-button :icon="CopyDocument" @click="copyText(device.deviceSn, '设备序列号')">复制</el-button>
        </div>
      </div>

      <label class="ps-control-label">
        <span>控制器名称</span>
        <el-input v-model="form.deviceName" maxlength="100" placeholder="如 东区主站水肥一体机" aria-label="控制器名称" />
      </label>

      <div class="ps-form-grid">
        <label class="ps-control-label">
          <span>电磁阀分区数 (1–16)</span>
          <el-input-number v-model="form.zoneCount" :min="1" :max="16" :step="1" aria-label="电磁阀分区数" />
        </label>
        <label class="ps-control-label">
          <span>单区参考流量 (L/min)</span>
          <el-input-number v-model="form.maxFlowLmin" :min="1" :max="5000" :step="5" :precision="2" aria-label="单区参考流量" />
        </label>
      </div>

      <div class="ps-control-label">
        <span>分区名称配置</span>
        <div class="irr-zone-names-grid">
          <el-input
            v-for="(name, index) in form.zoneNames"
            :key="index"
            v-model="form.zoneNames[index]"
            maxlength="40"
            :placeholder="`分区 ${index + 1}`"
            :aria-label="`第 ${index + 1} 分区名称`"
          >
            <template v-if="!name?.trim() || formatZoneLabel(index + 1, name, false) === name.trim()" #prepend>{{ index + 1 }}#</template>
          </el-input>
        </div>
      </div>

      <label v-if="editing" class="ps-control-label">
        <span>运行状态</span>
        <el-select v-model="form.status" class="botanical-select" :persistent="false" aria-label="运行状态">
          <el-option value="active" :label="deviceStatuses.active" />
          <el-option value="maintenance" :label="deviceStatuses.maintenance" />
          <el-option value="inactive" :label="deviceStatuses.inactive" />
        </el-select>
      </label>

      <label class="ps-control-label">
        <span>设备备注</span>
        <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="500" placeholder="选填：安装位置、首部过滤或管网规格" aria-label="设备备注" />
      </label>

      <div class="ps-drawer-actions" style="justify-content: space-between">
        <el-button
          v-if="editing"
          type="danger"
          text
          :icon="Delete"
          :loading="retiring"
          @click="retire"
        >
          退役此控制器
        </el-button>
        <span v-else></span>
        <div class="ps-inline">
          <el-button @click="open = false">取消</el-button>
          <el-button type="primary" native-type="submit" :loading="saving">
            {{ editing ? '保存配置' : '登记控制器' }}
          </el-button>
        </div>
      </div>
    </form>
  </el-drawer>
</template>
