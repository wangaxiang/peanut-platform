import { defineStore } from 'pinia'
import { ref } from 'vue'
import { client, data, sessionRequest } from '../api/client'

export const useAuthStore = defineStore('auth', () => {
  const accessToken = ref('')
  const user = ref(null)
  const enabled = ref(false)
  let pendingRefresh
  let generation = 0

  function accept(session) {
    accessToken.value = session.accessToken
    user.value = session.user
  }

  async function initialize() {
    const configuration = await client.get('/auth/me', sessionRequest).then(data)
    enabled.value = configuration.enabled
    if (enabled.value) await refresh()
  }

  async function login(username, password) {
    generation++
    accept(await client.post('/auth/login', { username, password }, sessionRequest).then(data))
  }

  function refresh() {
    if (pendingRefresh) return pendingRefresh
    const current = generation
    const rotate = async () => {
      if (current !== generation) return
      try {
        const result = await client.post('/auth/refresh', null, sessionRequest).then(data)
        if (current === generation) accept(result)
      } catch (error) {
        if (error.response?.status !== 401) throw error
        if (current === generation) {
          accessToken.value = ''
          user.value = null
        }
      }
    }
    const operation = navigator.locks ? navigator.locks.request('peanut-auth-cookie', rotate) : rotate()
    pendingRefresh = operation.finally(() => { pendingRefresh = undefined })
    return pendingRefresh
  }

  async function logout() {
    generation++
    await pendingRefresh?.catch(() => {})
    await client.post('/auth/logout', null, sessionRequest)
    accessToken.value = ''
    user.value = null
  }

  return { accessToken, user, enabled, initialize, login, refresh, logout }
})
