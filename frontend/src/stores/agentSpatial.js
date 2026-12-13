import { defineStore } from 'pinia'

export const useAgentSpatial = defineStore('agentSpatial', {
  state: () => ({ spatialDirective: null, pendingPrompt: null, revision: 0 }),
  actions: {
    locate(directive) {
      if (directive?.flyToFieldId) this.spatialDirective = { ...directive, id: ++this.revision, ts: Date.now() }
    },
  },
})
