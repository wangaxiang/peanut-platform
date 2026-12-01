import axios from 'axios'
import { useAuthStore } from '../stores/auth'

export const client = axios.create({ baseURL: '/api', timeout: 20000 })

client.interceptors.request.use(config => {
  const auth = useAuthStore()
  if (!config.sessionRequest && auth.accessToken) {
    config.headers.set('Authorization', 'Bearer ' + auth.accessToken)
    config.sentAccessToken = auth.accessToken
  }
  return config
})

client.interceptors.response.use(response => response, async error => {
  const request = error.config
  if (error.response?.status !== 401 || !request || request.sessionRequest || request.retried) throw error
  const auth = useAuthStore()
  if (!auth.enabled || !request.sentAccessToken) throw error
  request.retried = true
  if (auth.accessToken === request.sentAccessToken) await auth.refresh()
  if (!auth.accessToken) throw error
  return client(request)
})

export const data = response => response.data.data
export const sessionRequest = { sessionRequest: true, headers: { 'X-Peanut-Auth': '1' } }
