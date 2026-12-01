<script setup>
import { ref } from 'vue'
import { ArrowRight, Location } from '@element-plus/icons-vue'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const username = ref('')
const password = ref('')
const error = ref('')
const busy = ref(false)
async function submit() {
  busy.value = true
  error.value = ''
  try {
    await auth.login(username.value, password.value)
    password.value = ''
  } catch (cause) {
    error.value = cause.response?.data?.msg || '登录服务暂不可用'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <main class="login-page">
    <aside class="login-brand">
      <Location aria-hidden="true" />
      <p>花生种植精准服务平台</p>
      <h1>农田管理与监测</h1>
    </aside>
    <form class="login-form" @submit.prevent="submit">
      <h2>登录工作台</h2>
      <label for="login-user">用户名</label>
      <input id="login-user" v-model.trim="username" autocomplete="username" required maxlength="80">
      <label for="login-password">密码</label>
      <input id="login-password" v-model="password" type="password" autocomplete="current-password" required maxlength="72">
      <p v-if="error" role="alert">{{ error }}</p>
      <button class="primary-action" :disabled="busy" type="submit">
        {{ busy ? '正在登录' : '登录' }} <ArrowRight aria-hidden="true" />
      </button>
    </form>
  </main>
</template>
