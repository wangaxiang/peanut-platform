import assert from 'node:assert/strict'
import { coverageRoute, insideSegment, inField, waypointCollection } from '../src/composables/patrolRoute.js'

const plot = {
  type: 'Polygon',
  coordinates: [
    [[115,36],[115.004,36],[115.004,36.004],[115.002,36.004],[115.002,36.005],[115,36.005],[115,36]],
    [[115.001,36.001],[115.0025,36.001],[115.0025,36.002],[115.001,36.002],[115.001,36.001]],
  ],
}
const route = coverageRoute(plot)
assert.ok(route.length > 8 && route.length <= 1000)
assert.equal(inField([115.0015,36.0015],plot),false)
assert.equal(insideSegment([115,36.0015],[115.004,36.0015],plot),false)
assert.ok(route.slice(1).every((point,index)=>insideSegment(route[index],point,plot)))
assert.equal(waypointCollection(route).features.length,route.length)
console.log('Coverage stays inside the concave field and routes around a hole.')
