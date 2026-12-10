import { h, render } from 'vue'
import maplibre from 'maplibre-gl'
import PestPhoto from '../components/PestPhoto.vue'
import { percent, pestTime, severity } from '../api/pest'

export function addPestMarkers(map, rows, onPopupChange) {
  const occupied = new Map()
  return rows.filter(row => Number.isFinite(row.lat) && Number.isFinite(row.lng)
    && Math.abs(row.lat) <= 90 && Math.abs(row.lng) <= 180).map(row => {
    const coordinates = [row.lng, row.lat]
    const key = coordinates.join(',')
    const index = occupied.get(key) || 0
    occupied.set(key, index + 1)
    const radius = index ? Math.ceil(index / 8) * 30 : 0
    const angle = (index - 1) * Math.PI / 4
    const button = document.createElement('button')
    button.type = 'button'
    button.className = 'pest-map-marker ' + (row.pest_type === 'insect' ? 'insect' : 'disease')
    button.setAttribute('aria-expanded', 'false')
    const host = document.createElement('div')
    const popup = new maplibre.Popup({ closeButton: true, offset: 18, maxWidth: '216px', className: 'pest-map-popup-shell' }).setDOMContent(host)
    popup.on('open', () => {
      onPopupChange(popup, true)
      button.setAttribute('aria-expanded', 'true')
      const fieldId=row.field_id??row.fieldId
      render(h('article', { class: 'pest-map-popup' }, [
        h(PestPhoto, { path: row.image_url, alt: row.pest_name + '缩略图' }),
        h('strong', row.pest_name),
        h('div', { class: 'pest-actions' }, [
          h('span', { class: 'pest-badge', 'data-severity': row.severity }, severity[row.severity]),
          row.is_simulated && h('span', { class: 'pest-badge is-simulated' }, '演示数据'),
        ]),
        h('span', '置信度 ' + percent(row.confidence)),
        h('small', pestTime(row.created_at)),
        h('a', { href: '#/pest?detectionId=' + row.id+(fieldId?'&fieldId='+fieldId:'') }, '查看诊断详情 →'),
      ]), host)
    })
    popup.on('close', () => {
      onPopupChange(popup, false)
      button.setAttribute('aria-expanded', 'false')
      render(null, host)
    })
    const marker = new maplibre.Marker({ element: button, offset: [Math.cos(angle) * radius, Math.sin(angle) * radius] })
      .setLngLat(coordinates).setPopup(popup).addTo(map)
    button.setAttribute('aria-label', '病虫害标记 · ' + row.pest_name)
    button.addEventListener('keypress', event => {
      if (event.key === 'Enter' || event.key === ' ') event.preventDefault()
    })
    return marker
  })
}
