import { onBeforeUnmount, ref } from 'vue'
import maplibre from 'maplibre-gl'
import 'maplibre-gl/dist/maplibre-gl.css'

export function mapMotion() {
  return matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 650
}
export function addMetricScale(map, position = 'bottom-right') {
  map.addControl(new maplibre.ScaleControl({ unit: 'metric' }), position)
}
export function useMapPosition(getMap) {
  const positionMessage = ref(''), positionPending = ref(false)
  let marker, active = true
  function locatePosition() {
    if (!navigator.geolocation) {
      positionMessage.value = '当前浏览器无法定位，请使用农田一张图的地点搜索。'
      return
    }
    positionPending.value = true
    positionMessage.value = '正在获取位置…'
    navigator.geolocation.getCurrentPosition(({ coords }) => {
      if (!active) return
      positionPending.value = false
      const map = getMap()
      if (!map) return
      const point = [coords.longitude, coords.latitude]
      positionMessage.value = '定位精度约 ' + Math.round(coords.accuracy) + ' 米'
      if (!marker) {
        const dot = document.createElement('span')
        dot.className = 'map-position-dot'
        dot.setAttribute('role', 'img')
        marker = new maplibre.Marker({ element: dot }).setLngLat(point).addTo(map)
      } else marker.setLngLat(point)
      marker.getElement().setAttribute('aria-label', positionMessage.value)
      marker.getElement().title = positionMessage.value
      map.flyTo({ center: point, zoom: Math.max(map.getZoom(), 15), duration: mapMotion() })
    }, error => {
      if (!active) return
      positionPending.value = false
      positionMessage.value = (error.code === 1 ? '浏览器未授予定位权限。' : '设备暂时无法提供位置。')
        + '请使用农田一张图的地点搜索。'
    }, { enableHighAccuracy: true, timeout: 10000, maximumAge: 0 })
  }
  onBeforeUnmount(() => { active = false; marker?.remove() })
  return { locatePosition, positionMessage, positionPending }
}
