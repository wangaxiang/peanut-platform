import { client, data } from './client'

export const getAgronomyRadar = (id, signal) =>
  client.get('/fields/' + id + '/agronomy-radar', { signal }).then(data)
export const getDemoScenario = () => client.get('/demo/scenario').then(data)
export const setDemoScenario = code => client.put('/demo/scenario', { code }).then(data)
