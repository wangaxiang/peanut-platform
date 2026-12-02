const EPS=1e-9
const close=(a,b)=>Math.hypot(a[0]-b[0],a[1]-b[1])<EPS
const cross=(a,b)=>a[0]*b[1]-a[1]*b[0]
const delta=(a,b)=>[b[0]-a[0],b[1]-a[1]]
const along=(a,v,t)=>[a[0]+v[0]*t,a[1]+v[1]*t]
const edges=polygon=>polygon.coordinates.flatMap(ring=>ring.slice(1).map((point,index)=>[ring[index],point]))

export function inField(point,polygon) {
  if(polygon?.type!=='Polygon') return false
  let inside=false
  for(const [a,b] of edges(polygon)) {
    const direction=delta(a,b)
    if(!close(a,b)&&Math.abs(cross(direction,delta(a,point)))<=EPS*Math.hypot(...direction)
      && point.every((v,i)=>v>=Math.min(a[i],b[i])-EPS&&v<=Math.max(a[i],b[i])+EPS)) return true
    if((a[1]>point[1])!==(b[1]>point[1])
      && point[0]<a[0]+(b[0]-a[0])*(point[1]-a[1])/(b[1]-a[1])) inside=!inside
  }
  return inside
}
export function insideSegment(a,b,polygon) {
  if(!inField(a,polygon)||!inField(b,polygon)) return false
  const v=delta(a,b)
  const splits=[0,1]
  for(const [p,q] of edges(polygon)) {
    const w=delta(p,q)
    const determinant=cross(v,w)
    if(Math.abs(determinant)<1e-18) continue
    const t=cross(delta(a,p),w)/determinant
    const u=cross(delta(a,p),v)/determinant
    if(t>0&&t<1&&u>=0&&u<=1) splits.push(t)
  }
  splits.sort((x,y)=>x-y)
  return splits.slice(1).every((t,i)=>inField(along(a,v,(t+splits[i])/2),polygon))
}
function connect(a,b,polygon) {
  if(insideSegment(a,b,polygon)) return [b]
  const nodes=[a,b,...polygon.coordinates.flatMap(ring=>ring.slice(0,-1))]
  const distance=nodes.map((_,i)=>i===0?0:Infinity), previous=nodes.map(()=>-1)
  const pending=new Set(nodes.keys())
  while(pending.size) {
    let best=-1
    for(const i of pending) if(best<0||distance[i]<distance[best]) best=i
    if(!Number.isFinite(distance[best])||best===1) break
    pending.delete(best)
    for(const i of pending) {
      const d=distance[best]+Math.hypot(...delta(nodes[best],nodes[i]))
      if(d<distance[i]&&insideSegment(nodes[best],nodes[i],polygon)) {
        distance[i]=d
        previous[i]=best
      }
    }
  }
  if(previous[1]<0) throw new Error('地块边界无法生成连续航线')
  const path=[]
  for(let at=1;at>0;at=previous[at]) path.unshift(nodes[at])
  return path
}
export function coverageRoute(polygon) {
  if(polygon?.type!=='Polygon') return []
  const boundary=edges(polygon)
  const lats=polygon.coordinates[0].map(point=>point[1])
  const south=Math.min(...lats), north=Math.max(...lats)
  const count=Math.max(2,Math.min(60,Math.ceil((north-south)*111132/28)))
  const points=[]
  for(let row=0;row<count;row++) {
    const y=south+(north-south)*(row+0.5)/count
    const xs=boundary.filter(([a,b])=>(a[1]>y)!==(b[1]>y))
      .map(([a,b])=>a[0]+(b[0]-a[0])*(y-a[1])/(b[1]-a[1])).sort((a,b)=>a-b)
    const lane=(row%2?xs.reverse():xs).map(x=>[x,y])
    for(const point of lane) {
      if(!points.length) points.push(point)
      else if(!close(points.at(-1),point)) points.push(...connect(points.at(-1),point,polygon))
      if(points.length>1000) throw new Error('地块边界过于复杂，请在地图上设置航点')
    }
  }
  return points
}
export const waypointCollection=points=>({type:'FeatureCollection',features:points.map((coordinates,index)=>({
  type:'Feature',geometry:{type:'Point',coordinates},properties:{order:index+1},
}))})
