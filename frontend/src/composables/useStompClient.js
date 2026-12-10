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
      let expiry
      try {
        const payload = auth.accessToken.split('.')[1]
        if (payload) {
          const base64 = payload.replace(/-/g, '+').replace(/_/g, '/')
          expiry = JSON.parse(atob(base64.padEnd(Math.ceil(base64.length / 4) * 4, '='))).exp
        }
      } catch {
        expiry = undefined
      }
      const headers = () => {
        client.connectHeaders = telemetryHeaders()
        onState('connecting')
      }
      return Number.isFinite(expiry) && expiry * 1000 <= Date.now() + 5000 ? auth.refresh().then(headers).catch(() => {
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
