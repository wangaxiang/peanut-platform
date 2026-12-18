import { client, data } from './client'
import { streamEvents } from './knowledge'

export const getAgentStatus = () => client.get('/agent/status').then(data)
export const listAgentSessions = fieldId => client.get('/agent/sessions', { params: { fieldId } }).then(data)
export const getAgentTurns = id => client.get('/agent/sessions/' + id + '/turns').then(data)
export const approveAgentAction = (id, finalPayload) => client.post('/agent/actions/' + id + '/approve', { finalPayload }).then(data)
export const rejectAgentAction = (id, reason) => client.post('/agent/actions/' + id + '/reject', { reason }).then(data)
export const listAgentActions = fieldId => client.get('/agent/actions', { params: { fieldId } }).then(data)
export const visionDiagnoseAgent = (formData, signal) => client.post('/agent/vision-diagnose', formData, { signal, timeout: 300000 }).then(data)

const autonomy = '/agent/autonomy'
export const getAutonomyBroadcasts = fieldId => client.get('/agent/autonomy/recent-broadcasts', { params: fieldId ? { fieldId } : {} }).then(data)
export const getAutonomyInbox = fieldId => client.get(autonomy + '/inbox', { params: { fieldId } }).then(data)
export const updateAutonomyPolicy = (fieldId, body) => client.put(autonomy + '/policy/' + fieldId, body).then(data)
export const patrolAutonomyNow = body => client.post(autonomy + '/patrol-now', body).then(data)
export const simulateAutonomyDay = body => client.post(autonomy + '/simulate-day', body).then(data)
export const batchApproveAgentActions = actionIds => client.post('/agent/actions/batch-approve', { actionIds }).then(data)

const watchdogs = '/agent/watchdogs'
const memories = fieldId => '/agent/fields/' + fieldId + '/memories'
export const getAgentBriefing = () => client.get('/agent/briefing', { timeout:60000 }).then(data)
export const listFieldMemories = fieldId => client.get(memories(fieldId)).then(data)
export const createFieldMemory = (fieldId, body) => client.post(memories(fieldId), body).then(data)
export const toggleFieldMemory = (fieldId, id, body) => client.patch(memories(fieldId) + '/' + id, body).then(data)
export const deleteFieldMemory = (fieldId, id) => client.delete(memories(fieldId) + '/' + id).then(data)
export const runFieldReflections = fieldId => client.post('/agent/fields/' + fieldId + '/reflections/run').then(data)
export const getAgentValueAudit = fieldId => client.get('/agent/value-audit', { params:{ fieldId } }).then(data)
export const listAgentWatchdogs = fieldId => client.get(watchdogs, { params: { fieldId } }).then(data)
export const createAgentWatchdog = body => client.post(watchdogs, body).then(data)
export const toggleAgentWatchdog = (id, enabled) => client.patch(watchdogs + '/' + id, { enabled }).then(data)
export const deleteAgentWatchdog = id => client.delete(watchdogs + '/' + id).then(data)
export const evaluateAgentWatchdogs = () => client.post(watchdogs + '/evaluate').then(data)
export const acknowledgeWatchdogEvent = id => client.post(watchdogs + '/events/' + id + '/acknowledge').then(data)

export async function streamAgentChat(body, signal, onEvent) {
  // streamEvents 逐帧透传 fleet_plan、actions、spatial 等事件，仅 done 作为返回值交付。
  const done = await streamEvents('/api/agent/chat/stream', body, signal, onEvent)
  onEvent('done', done)
  return done
}
