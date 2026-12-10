import maplibre from 'maplibre-gl'

function coordinates(row) {
  if (!row || row.lng == null || row.lat == null || row.lng === '' || row.lat === '') return null
  const lng = Number(row.lng), lat = Number(row.lat)
  return Number.isFinite(lng) && Number.isFinite(lat) && Math.abs(lng) <= 180 && Math.abs(lat) <= 90 ? [lng, lat] : null
}
function popup(title, lines, onChange, link) {
  const card = document.createElement('article')
  card.className = 'pest-map-popup pest-risk-popup'
  const heading = document.createElement('strong')
  heading.textContent = title
  card.append(heading)
  for (const line of lines.filter(Boolean)) {
    const item = document.createElement('span')
    item.textContent = line
    card.append(item)
  }
  if (link) {
    const anchor = document.createElement('a')
    anchor.href = link
    anchor.textContent = '上传近景复核照 →'
    card.append(anchor)
  }
  const instance = new maplibre.Popup({ offset: 18, maxWidth: '216px', className: 'pest-map-popup-shell' }).setDOMContent(card)
  instance.on('open', () => onChange?.(instance, true))
  instance.on('close', () => onChange?.(instance, false))
  return instance
}
export function addPestStressMarkers(map, rows, onChange) {
  if (!map || !Array.isArray(rows)) return []
  const occupied = new Map()
  return rows.flatMap(row => {
    const point = coordinates(row)
    if (!point) return []
    const key = point.join(',')
    const index = occupied.get(key) ?? 0
    occupied.set(key, index + 1)
    const radius = Math.ceil(index / 8) * 56
    const angle = (index - 1) * Math.PI / 4
    const button = document.createElement('button')
    button.type = 'button'
    button.className = 'pest-map-marker pest-stress-marker'
    const query = new URLSearchParams({ capture: '1', fieldId: row.fieldId ?? row.field_id, lng: point[0], lat: point[1] })
    const ndvi = row.meanNdvi ?? row.mean_ndvi
    const area = row.areaMu ?? row.area_mu
    const detail = popup('待地面复核', [
      ndvi != null && '平均 NDVI ' + Number(ndvi).toFixed(2),
      area != null && '胁迫面积 ' + Number(area).toFixed(2) + ' 亩',
    ], onChange, '#/pest?' + query)
    const marker = new maplibre.Marker({ element: button, offset: [Math.cos(angle) * radius, Math.sin(angle) * radius] })
      .setLngLat(point).setPopup(detail).addTo(map)
    button.setAttribute('aria-label', '待地面复核')
    return [marker]
  })
}

function destination([lng, lat], bearing, meters) {
  const rad = Math.PI / 180
  const range = meters / 6371008.8
  const b = bearing * rad, start = lat * rad
  const end = Math.asin(Math.sin(start) * Math.cos(range) + Math.cos(start) * Math.sin(range) * Math.cos(b))
  const offset = Math.atan2(Math.sin(b) * Math.sin(range) * Math.cos(start), Math.cos(range) - Math.sin(start) * Math.sin(end))
  return [lng + offset / rad, end / rad]
}
export function addPestSpread(map, sectors, onChange) {
  if (!map || !Array.isArray(sectors)) return () => {}
  const source = 'pest-spread', fill = source + '-fill', border = source + '-border'
  const features = sectors.flatMap((row, index) => {
    const point = coordinates(row)
    if (!point || ![row.centerAngle, row.angle, row.radiusMeters].every(Number.isFinite) || row.radiusMeters<=0) return []
    const arc = Array.from({ length: 17 }, (_, step) => destination(point,
      row.centerAngle + row.angle * (step / 16 - 0.5), row.radiusMeters))
    return [{ type: 'Feature', properties: { index }, geometry: { type: 'Polygon', coordinates: [[point, ...arc, point]] } }]
  })
  map.addSource(source, { type: 'geojson', data: { type: 'FeatureCollection', features } })
  map.addLayer({ id: fill, type: 'fill', source, paint: { 'fill-color': '#d97706', 'fill-opacity': .22 } })
  map.addLayer({ id: border, type: 'line', source, paint: { 'line-color': '#d97706', 'line-width': 2, 'line-dasharray': [2, 2] } })
  let open
  function click(event) {
    const row = sectors[event.features?.[0]?.properties.index]
    if (!row) return
    open?.remove()
    open = popup(row.pest_name + ' · 下风向排查', [
      '来向 ' + row.windDirectionDegrees + '° · ' + row.windSpeedKmh + ' km/h',
      '风险半径 ' + row.radiusMeters + ' m',
      row.recommendation,
    ], onChange).setLngLat(event.lngLat).addTo(map)
  }
  map.on('click', fill, click)
  return () => {
    open?.remove()
    map.off('click', fill, click)
    for (const layer of [border, fill]) if (map.getLayer(layer)) map.removeLayer(layer)
    if (map.getSource(source)) map.removeSource(source)
  }
}
