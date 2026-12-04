<script setup>
import { computed, h, ref } from 'vue'
import { ElCheckbox, ElMessage, ElMessageBox } from 'element-plus'
import { changeDeviceStatus, purgeDevice, reactivateDevice, retireDevice } from '../api/devices'
import { canEditIot, isIotAdmin } from '../api/iot'
import { requestMessage } from '../api/patrol'

const props = defineProps({ device: { type: Object, required: true }, drawer: Boolean, hideEdit: Boolean })
const emit = defineEmits(['edit', 'changed', 'removed'])
const busy = ref(false)
const retired = computed(() => props.device.status === 'retired')
const writable = computed(() => canEditIot.value &&
  (props.device.accessMode !== 'simulated' || isIotAdmin.value))

async function run(action) {
  if (busy.value) return
  const row = props.device
  let unbind = false
  busy.value = true
  try {
    if (action === 'retire' || action === 'purge') {
      const title = action === 'purge' ? '彻底删除' : '退役'
      const detail = action === 'purge'
        ? (row.accessMode==='simulated'?'模拟设备、告警和相关模拟巡田资料将永久删除。':'设备及运维数据将永久删除，有历史飞行或已完成维保的设备须退役。')
        : '设备将移入归档，现有接入凭证会失效。'
      const text = '「'+row.deviceName+'」'+detail
      const message = action==='retire' ? h('div', [h('p',text), h(ElCheckbox, {
        'onUpdate:modelValue': value => { unbind = value },
      }, () => '无运行航班时，暂停并解绑关联任务')]) : text
      const confirmed = await ElMessageBox.confirm(message,title,
        { type:'warning', confirmButtonText:'确认'+title, cancelButtonText:'取消' }).then(()=>true,()=>false)
      if (!confirmed) return
    }
    switch (action) {
      case 'retire': await retireDevice(row.id, unbind); break
      case 'reactivate': await reactivateDevice(row.id); break
      case 'purge': await purgeDevice(row.id); break
      case 'toggle': await changeDeviceStatus(row.id, row.status === 'active' ? 'inactive' : 'active'); break
    }
    emit(action === 'purge' ? 'removed' : 'changed')
    ElMessage.success(action === 'purge' ? '已彻底删除设备' : action === 'reactivate' ? '设备已恢复到停用，可按需启用' : '设备状态已更新')
  } catch(error) { ElMessage.error(requestMessage(error,'设备操作失败')) }
  finally { busy.value = false }
}
</script>

<template>
  <div v-if="writable" class="device-row-actions">
    <template v-if="retired">
      <el-button v-if="isIotAdmin" link type="primary" :disabled="busy" @click="run('reactivate')">恢复启用</el-button>
    </template>
    <template v-else>
      <el-button v-if="!hideEdit" link type="primary" :disabled="busy" @click="emit('edit')">编辑</el-button>
      <el-button link :disabled="busy" @click="run('toggle')">{{ device.status === 'active' ? '停用' : '启用' }}</el-button>
      <el-button v-if="isIotAdmin" link :disabled="busy" @click="run('retire')">{{ drawer ? '退役设备' : '退役' }}</el-button>
    </template>
    <el-button v-if="isIotAdmin" link type="danger" :disabled="busy" @click="run('purge')">{{ retired || drawer ? '彻底删除' : '删除' }}</el-button>
  </div>
</template>
