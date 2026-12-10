import { h, render } from 'vue'
import { Aim, Box, Cloudy, Monitor, Odometer } from '@element-plus/icons-vue'
import maplibre from 'maplibre-gl'
import { validCoordinate } from '../composables/fieldGeometry'

const icons = { drone: Aim, dock: Box, weather_station: Cloudy }

export function addDeviceMarkers(map, devices, activate) {
  if (!map || !Array.isArray(devices)) return []
  const counts = new Map()
  return devices.filter(row => row && validCoordinate([row.longitude,row.latitude])).map(row => {
    const coordinates = [row.longitude, row.latitude]
    const key = coordinates.join(',')
    const index = counts.get(key) ?? 0
    counts.set(key, index + 1)
    const button = document.createElement('button')
    button.type = 'button'
    button.className = 'iot-map-marker'
    button.dataset.deviceId = row.id
    button.dataset.online = row.online
    button.dataset.source = row.locationSource
    button.dataset.access = row.source ?? row.accessMode ?? 'real'
    const name=row.name ?? row.deviceName ?? row.serial
    button.title = name
    button.setAttribute('aria-label', name + ' · ' + (row.online ? '在线' : '离线'))
    button.addEventListener('click', event => {
      event.stopPropagation()
      activate(row, coordinates)
    })
    const icon = icons[row.type] ?? (row.type?.includes('sensor') ? Odometer : Monitor)
    render(h(icon, { width: 18, height: 18, 'aria-hidden': true }), button)
    const radius = index ? Math.ceil(index / 8) * 31 : 0
    const angle = (index - 1) * Math.PI / 4
    const marker = new maplibre.Marker({ element: button, offset: [Math.cos(angle) * radius, Math.sin(angle) * radius] })
      .setLngLat(coordinates).addTo(map)
    return { marker, button, row }
  })
}

export function removeDeviceMarkers(markers) {
  for (const { marker, button } of markers) {
    render(null, button)
    marker.remove()
  }
}
