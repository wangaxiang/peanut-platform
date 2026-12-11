import { client } from './client'
import { useAuthStore } from '../stores/auth'
import { computed, ref } from 'vue'

const role = ref('')
const fields = ref(null)
const accessRequired = ref(false)
const usingStaticToken = ref(false)
let accessToken = ''
let sessionRequest
let sessionKey
let sessionVersion = 0
export const iotRole = computed(() => role.value)
export const iotFields = computed(() => fields.value)
export const showIotAccess = computed(() => accessRequired.value || usingStaticToken.value)
export const isIotAdmin = computed(() => role.value === 'ADMIN')
export const canEditIot = computed(() => ['ADMIN', 'OPERATOR'].includes(role.value))
export const iotConfig = () => ({ headers: telemetryHeaders() })
const data = response => response.data.data
export function iotSession(token = accessToken) {
  const key = useAuthStore().accessToken || token.trim()
  if (sessionRequest && sessionKey === key) return sessionRequest
  const previous = accessToken
  const version = ++sessionVersion
  accessToken = token.trim()
  sessionKey = key
  sessionRequest = client.get('/iot/session', iotConfig()).then(data).then(session => {
    if (version === sessionVersion) {
      role.value = session.role
      fields.value = session.fields
      accessRequired.value = false
      usingStaticToken.value = !useAuthStore().enabled && Boolean(accessToken)
    }
    return session
  }).catch(error => {
    if (version === sessionVersion) accessToken = previous
    throw error
  }).finally(() => {
    if (version === sessionVersion) sessionRequest = undefined
  })
  return sessionRequest
}
export const getDeviceTypes = () => client.get('/patrol/device-types').then(data)
export const saveDeviceType = (body, editing) => (editing
  ? client.put('/patrol/device-types/' + body.code, body) : client.post('/patrol/device-types', body)).then(data)
export const getMetricDefinitions = () => client.get('/iot/metrics').then(data)
export const saveMetricDefinition = (body, editing) => (editing
  ? client.put('/iot/metrics/' + body.code, body) : client.post('/iot/metrics', body)).then(data)
export const getGroups = () => client.get('/patrol/device-groups').then(data)
export const saveGroup = (id, body) => (id
  ? client.put('/patrol/device-groups/' + id, body) : client.post('/patrol/device-groups', body)).then(data)
export const removeGroup = id => client.delete('/patrol/device-groups/' + id).then(data)
export const setGroupMembers = (id, deviceIds) => client.put('/patrol/device-groups/' + id + '/members', { deviceIds }).then(data)
export const previewDevicesCsv = file => {
  const form = new FormData()
  form.append('file', file)
  return client.post('/patrol/devices/import/preview', form).then(data)
}
export const executeDevicesCsv = jobId => client.post('/patrol/devices/import/execute', { jobId }, { timeout: 60000 }).then(data)
export const deviceCsvTemplate = () => client.get('/patrol/devices/import/template',{responseType:'blob'}).then(response=>response.data)
export const exportDevicesCsv = params => client.get('/patrol/devices/export', { params, responseType: 'blob' })
export const getSimulators = () => client.get('/iot/simulator/devices').then(data)
export const createSimulator = body => client.post('/iot/simulator/devices', body).then(data)
export const getSimulatorTemplates = () => client.get('/iot/simulator/templates').then(data)
export const getSimulatorPreview = id => client.get('/iot/simulator/devices/' + id + '/preview').then(data)
export const saveSimulatorProfile = (id, body) => client.put('/iot/simulator/devices/' + id + '/profile', body).then(data)
export const controlSimulator = (id, action, body = {}) => client.post('/iot/simulator/devices/' + id + '/' + action, body).then(data)

export const latestTelemetry = params => client.get('/iot/telemetry/latest', { params }).then(data)
export const compareTelemetry = params => client.get('/iot/telemetry/compare', { params }).then(data)
export const telemetryTable = params => client.get('/iot/telemetry/table', { params }).then(data)
export const exportTelemetry = params => client.get('/iot/telemetry/export', { params, responseType: 'blob' })
export const telemetryHeaders = () => {
  const token = useAuthStore().accessToken || accessToken
  return token ? { Authorization: 'Bearer ' + token } : {}
}
const iotEndpoint = /^\/(iot|patrol\/(devices|device-types|device-groups|maintenance|tasks|flights))(\/|$)/
client.interceptors.request.use(config => {
  if (!config.sessionRequest && iotEndpoint.test(config.url)) {
    Object.assign(config.headers, telemetryHeaders())
  }
  return config
})
client.interceptors.response.use(undefined, error => {
  if (!useAuthStore().enabled && iotEndpoint.test(error.config?.url) && [401, 403].includes(error.response?.status)) {
    accessRequired.value = true
  }
  return Promise.reject(error)
})

export const getNotifications = params => client.get('/iot/notifications',{params}).then(data)
export const getAlerts = params => client.get('/iot/alerts',{params}).then(data)
export const alertStats = params => client.get('/iot/alerts/stats',{params}).then(data)
export const getAlert = id => client.get('/iot/alerts/'+id).then(data)
export const actOnAlert = (id,action,note) => client.post('/iot/alerts/'+id+'/'+action,{note}).then(data)
export const getAlertRules = () => client.get('/iot/alert-rules').then(data)
export const saveAlertRule = (id,rule) => (id?client.put('/iot/alert-rules/'+id,rule):client.post('/iot/alert-rules',rule)).then(data)
export const toggleAlertRule = (id,enabled) => client.post('/iot/alert-rules/'+id+(enabled?'/enable':'/disable')).then(data)
export const previewAlertRule = body => client.post('/iot/alert-rules/preview',body).then(data)
export const getIotOverview = params => client.get('/iot/overview',{params}).then(data)
export const getDeviceMap = params => client.get('/iot/devices/map',{params}).then(data)
export const getDeviceDetail = id => client.get('/iot/devices/'+id+'/detail').then(data)
export const getDeviceRaw = (id,page) => client.get('/iot/devices/'+id+'/telemetry/raw',{params:{page}}).then(data)
export const getDeviceEvents = (id,page) => client.get('/iot/devices/'+id+'/events',{params:{page}}).then(data)
export const applyDeviceBatch = body => client.post('/patrol/devices/batch',body).then(data)
export const rotateDeviceCredential = (id, initialOnly = false) =>
  client.post('/patrol/devices/'+id+'/credentials/rotate', null, { params: { initialOnly } }).then(data)

export function resetIotSession() {
  sessionVersion++
  sessionRequest = undefined
  role.value = ''
  fields.value = null
  accessRequired.value = false
  usingStaticToken.value = false
  accessToken = ''
}
export const clearSimulatorKit = fieldId => client.delete('/iot/simulator/kits/' + fieldId).then(data)
export const deploySimulatorKit = fieldId => client.post('/iot/simulator/kits/' + fieldId).then(data)
export const getDeviceConnection = id => client.get('/patrol/devices/' + id + '/connection').then(data)
