const radians = Math.PI/180
const earthRadius = 6371008.8

export function validCoordinate(point) {
  return Array.isArray(point) && Number.isFinite(point[0]) && Number.isFinite(point[1])
    && Math.abs(point[0])<=180 && Math.abs(point[1])<=90
}

export function outerRing(geometry) {
  const ring=geometry?.type==='Polygon'?geometry.coordinates?.[0]:null
  return ring?.length>=4 && ring.every(validCoordinate)?ring:null
}

export function estimateAreaMu(rings) {
  if (!Array.isArray(rings) || !rings.length) return null
  let area=0
  for(const [index,ring] of rings.entries()) {
    if(!Array.isArray(ring) || ring.length<3 || !ring.every(validCoordinate)) return null
    let sum=0
    for(let i=0;i<ring.length;i++) {
      const [lng,lat]=ring[i], [nextLng,nextLat]=ring[(i+1)%ring.length]
      const delta=((nextLng-lng+540)%360-180)*radians
      sum+=delta*(Math.sin(lat*radians)+Math.sin(nextLat*radians))
    }
    area+=(index===0?1:-1)*Math.abs(sum)
  }
  return Math.max(0,area)*earthRadius**2/2/666.6667
}
