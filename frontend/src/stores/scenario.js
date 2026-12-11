import { defineStore } from 'pinia'
import { getDemoScenario, setDemoScenario } from '../api/agronomyRadar'

export const useScenarioStore = defineStore('scenario', {
  state: () => ({ scenario: null, revision: 0, busy: false }),
  actions: {
    async load() {
      if (this.busy) return
      const revision = this.revision
      const next = await getDemoScenario()
      if (revision !== this.revision || this.busy) return
      if (this.scenario?.code !== next.code && (this.scenario || next.active)) this.revision++
      this.scenario = next
    },
    async choose(code) {
      if (this.busy || code === this.scenario?.code) return
      this.busy = true
      try {
        this.scenario = await setDemoScenario(code)
        this.revision++
      } finally {
        this.busy = false
      }
    },
  },
})
