<script setup>
import { ref } from 'vue'
import { Lock } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { iotSession, showIotAccess } from '../api/iot'
import { requestMessage } from '../api/patrol'

const emit=defineEmits(['changed'])
const open=ref(false)
const token=ref('')
const error=ref('')
const waiting=ref(false)
function show() { error.value=''; open.value=true }
defineExpose({show})
async function apply() {
  error.value=''
  waiting.value=true
  try {
    await iotSession(token.value)
    token.value=''
    open.value=false
    emit('changed')
    ElMessage.success('设备访问权限已更新')
  } catch (e) { error.value=requestMessage(e,'无法验证访问令牌') }
  finally { waiting.value=false }
}
</script>

<template>
  <div v-if="showIotAccess" class="iot-access">
    <button class="bp-control" type="button" aria-haspopup="dialog" @click="show"><Lock aria-hidden="true" />设备访问</button>
  </div>
  <el-dialog v-model="open" title="设备访问权限" width="min(520px, 92vw)" align-center append-to-body>
    <form class="dialog-form" @submit.prevent="apply">
      <label for="iot-token">访问令牌</label>
      <el-input id="iot-token" v-model="token" type="password" autocomplete="off" />
      <small>由平台管理员提供。留空可恢复本机默认权限。</small>
      <p v-if="error" role="alert" class="monitor-error">{{ error }}</p>
      <div class="dialog-actions"><el-button native-type="submit" type="primary" :loading="waiting">应用权限</el-button></div>
    </form>
  </el-dialog>
</template>
