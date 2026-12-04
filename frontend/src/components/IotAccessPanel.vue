<script setup>
import { onMounted, ref } from 'vue'
import { Lock } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { iotRole, iotSession } from '../api/iot'
import { useAuthStore } from '../stores/auth'
import { requestMessage } from '../api/patrol'

const auth=useAuthStore()
const open=ref(false)
const token=ref('')
const error=ref('')
const waiting=ref(false)
const roleLabels={ VIEWER:'只读访问', OPERATOR:'运维权限', ADMIN:'管理员权限' }
onMounted(() => iotSession().catch(() => {}))
function show() { error.value=''; open.value=true }
defineExpose({show})
async function apply() {
  error.value=''
  waiting.value=true
  try {
    await iotSession(token.value)
    token.value=''
    open.value=false
    ElMessage.success('设备访问权限已更新')
  } catch (e) { error.value=requestMessage(e,'无法验证访问令牌') }
  finally { waiting.value=false }
}
</script>

<template>
  <div class="iot-access">
    <button class="bp-control" type="button" aria-haspopup="dialog" @click="show"><Lock aria-hidden="true" />{{ roleLabels[iotRole] || '访问权限' }}</button>
    <el-dialog v-model="open" title="设备访问权限" width="min(430px, 92vw)">
      <p v-if="auth.enabled">当前权限由登录账号决定。请切换到有对应权限的账号，或请管理员调整角色。</p>
      <form v-else class="dialog-form" @submit.prevent="apply">
        <label for="iot-token">访问令牌</label>
        <el-input id="iot-token" v-model="token" type="password" autocomplete="off" />
        <small>由平台管理员提供。留空可恢复本机默认权限。</small>
        <p v-if="error" role="alert" class="monitor-error">{{ error }}</p>
        <div class="dialog-actions"><el-button native-type="submit" type="primary" :loading="waiting">应用权限</el-button></div>
      </form>
    </el-dialog>
  </div>
</template>
