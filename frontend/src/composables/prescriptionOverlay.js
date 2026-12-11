import maplibre from 'maplibre-gl'
import { levels, palettes, levelNames, number, rateFields, operationsLink } from '../api/prescriptions'

const layer = 'prescription-field-fill'
const empty = { type:'FeatureCollection', features:[] }

export function prescriptionOverlay(map) {
  const popup = new maplibre.Popup({ offset:10, maxWidth:'240px', closeButton:true, closeOnClick:false,
    className:'field-prescription-popup' })
  let record, zoneId
  map.addSource(layer,{type:'geojson',data:empty})
  map.addLayer({id:layer,source:layer,type:'fill',paint:{'fill-opacity':.66,'fill-color':palettes.fertilize[0]}},'field-selected-line')
  map.addLayer({id:layer+'-line',source:layer,type:'line',paint:{'line-width':.8,'line-color':'#214a38','line-opacity':.65}},'field-selected-line')
  const hit = point => Boolean(record && map.queryRenderedFeatures(point,{layers:[layer]}).length)
  function show(event) {
    const p=event.features?.[0]?.properties
    if(!record || !p || zoneId===p.zone_id && popup.isOpen()) return
    zoneId=p.zone_id
    const card=document.createElement('div')
    const title=document.createElement('strong')
    title.textContent='分区 #'+p.zone_id+' · '+(levelNames[record.mapType][p.rate_level] || '处方')
    card.append(title)
    const area=document.createElement('p')
    area.textContent='面积 '+number(p.area_mu,3)+' 亩'
    card.append(area)
    const lines=rateFields[record.mapType].map(([key,label])=>label+' '+number(p[key],2)+
      (key==='dose_per_mu'?' '+p.dose_unit:key==='water_l_per_mu'?' L/亩':' kg/亩'))
    const rates=document.createElement('p')
    rates.textContent=lines.join(' · ')
    card.append(rates)
    const link=document.createElement('a')
    link.href=operationsLink(record.fieldId,{prescriptionId:record.id})
    link.textContent='查看处方详情'
    card.append(link)
    popup.setLngLat(event.lngLat).setDOMContent(card).addTo(map)
  }
  map.on('mousemove',layer,show)
  map.on('click',layer,show)
  function update(row) {
    popup.remove()
    zoneId=undefined
    record=row?.zones?.features?.length?row:undefined
    const palette=record && palettes[record.mapType]
    if(palette) map.setPaintProperty(layer,'fill-color',['match',['get','rate_level'],...levels.flatMap((level,i)=>[level,palette[i]]),palette[0]])
    map.getSource(layer).setData(record?.zones || empty)
  }
  return {update,hit,close:()=>popup.remove()}
}
