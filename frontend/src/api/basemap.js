const token = import.meta.env.VITE_TIANDITU_TOKEN?.trim()
const tianditu = layer => Array.from({length:8},(_,index)=>
  'https://t'+index+'.tianditu.gov.cn/'+layer+'_w/wmts?SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0&LAYER='+
  layer+'&STYLE=default&TILEMATRIXSET=w&FORMAT=tiles&TILEMATRIX={z}&TILEROW={y}&TILECOL={x}&tk='+encodeURIComponent(token))
export const labels = {
  type: 'raster',
  tiles: token
    ? tianditu('cia')
    : ['https://services.arcgisonline.com/ArcGIS/rest/services/Reference/World_Boundaries_and_Places/MapServer/tile/{z}/{y}/{x}'],
  tileSize: 256,
  maxzoom: token ? 18 : 16,
  attribution: token ? '© 天地图' : 'Esri World Boundaries and Places',
}
export const labelLayer = { id: 'place-labels', type: 'raster', source: 'labels' }
export const basemapName = token ? '天地图影像' : '卫星影像'
export const imagery = {
  type: 'raster',
  tiles: token
    ? tianditu('img')
    : ['https://services.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}'],
  tileSize: 256,
  maxzoom: token ? 18 : 19,
  attribution: token ? '© 天地图' : 'Esri, Maxar, Earthstar Geographics, and the GIS User Community',
}
export const street = {
  type:'raster', tileSize:256,maxzoom:token?18:19,attribution:token?'© 天地图':'Esri World Street Map',
  tiles:token?tianditu('vec'):['https://services.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/{z}/{y}/{x}'],
}
export const streetLabels = token ? {...labels,tiles:tianditu('cva')}:null
