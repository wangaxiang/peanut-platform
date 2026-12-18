import { defineStore } from 'pinia'
import { listAgentWatchdogs } from '../api/agent'

export const useAgentSpatial = defineStore('agentSpatial', {
  state: () => ({
    autonomyByField: {},
    contextRevision: 0, drawerTab: 'expert',
    spatialDirective: null, pendingPrompt: null, revision: 0, priorityPins: [],
    watchdogOpen: false, rules: [], activeWatchdogAlerts: [], watchdogRevision: 0,
    watchdogError: '', notifyWatchdog: false,
  }),
  actions: {
    setAutonomy(fieldId, inbox) {
      this.autonomyByField[fieldId] = { mode:inbox.policy?.mode, pending:inbox.pendingActions?.length ?? 0 }
    },
    locate(directive) {
      if (directive?.priorityPins) this.priorityPins = directive.priorityPins
      if (directive?.flyToFieldId) this.spatialDirective = { ...directive, id: ++this.revision, ts: Date.now() }
    },
    clearPriorityPins() {
      this.priorityPins = []
      if (this.spatialDirective?.priorityPins) this.spatialDirective = null
    },
    async refreshWatchdogs() {
      const version = ++this.watchdogRevision
      try {
        const { rules, events } = await listAgentWatchdogs()
        if (version !== this.watchdogRevision) return
        const known = new Map(this.activeWatchdogAlerts.map(event => [event.id,event]))
        if (!events.length || this.watchdogOpen) this.notifyWatchdog = false
        else if (events.some(event => !known.has(event.id))) this.notifyWatchdog = true
        this.activeWatchdogAlerts = events.map(event => {
          const previous = known.get(event.id)
          return previous?.action?.status==='PENDING' && event.action?.status==='PENDING' ? previous : event
        })
        this.rules = rules
        this.watchdogError = ''
      } catch (error) {
        if (version === this.watchdogRevision) this.watchdogError = error.response?.data?.msg ?? error.message
      }
    },
  },
})
