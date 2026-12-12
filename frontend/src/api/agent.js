import { client, data } from './client'
import { streamEvents } from './knowledge'

export const getAgentStatus = () => client.get('/agent/status').then(data)
export const listAgentSessions = fieldId => client.get('/agent/sessions', { params: { fieldId } }).then(data)
export const getAgentTurns = id => client.get('/agent/sessions/' + id + '/turns').then(data)
export async function streamAgentChat(body, signal, onEvent) {
  const done = await streamEvents('/api/agent/chat/stream', body, signal, onEvent)
  onEvent('done', done)
  return done
}
