import { Client } from '@stomp/stompjs'
import { useAuthStore } from '../stores/auth'
import { telemetryHeaders } from '../api/iot'

export function useStompClient(topics, onMessage, onState = () => {}) {
  const auth = useAuthStore()
  const client = new Client({
    brokerURL: new URL('/ws/iot', location.origin.replace(/^http/, 'ws')).href,
    reconnectDelay: 3000,
    heartbeatIncoming: 0,
    heartbeatOutgoing: 0,
    beforeConnect: () => {
      const sent = auth.accessToken
      const expiry = sent ? JSON.parse(atob(sent.split('.')[1].replace(/-/g, '+').replace(/_/g, '/'))).exp : null
      const headers = () => {
        client.connectHeaders = telemetryHeaders()
        onState('connecting')
      }
      return expiry !== null && expiry * 1000 <= Date.now() + 5000 ? auth.refresh().then(headers).catch(() => {
        headers()
        onState('fallback')
      }) : headers()
    },
    onConnect: () => {
      onState('live')
      topics.forEach(topic => client.subscribe(topic, onMessage))
    },
    onWebSocketClose: () => onState('fallback'),
    onStompError: () => onState('fallback'),
  })
  return client
}
