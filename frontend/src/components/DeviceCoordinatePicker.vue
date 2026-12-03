<script setup>
import { computed, ref, watch } from 'vue'
import { getField } from '../api/fields'
import DeviceLocationMap from './DeviceLocationMap.vue'

const props = defineProps({ fieldId: { type: Number, required: true } })
const longitude = defineModel('longitude', { type: Number })
const latitude = defineModel('latitude', { type: Number })
const visible = ref(false)
const field = ref(null)
const error = ref('')
let request = 0

watch([visible, () => props.fieldId], async ([open, id]) => {
  const current = ++request
  field.value = null
  error.value = ''
  if (!open) return
  try {
    const value = await getField(id)
    if (current === request) field.value = value
  } catch {
    if (current === request) error.value = '无法加载地块地图，请重试或手动输入坐标'
  }
})
const pin = computed(() => Number.isFinite(longitude.value) && Number.isFinite(latitude.value) ?
  [{ id: -1, name: '安装位置', longitude: longitude.value, latitude: latitude.value, locationSource: 'device' }] : [])
function pick(point) {
  longitude.value = Number(point.lng.toFixed(6))
  latitude.value = Number(point.lat.toFixed(6))
}
</script>

<template>
  <div class="device-coordinate-picker">
    <el-button size="small" :aria-expanded="visible" @click="visible=!visible">{{ visible ? '收起位置地图' : '地图拾取安装位置' }}</el-button>
    <span v-if="pin.length">{{ longitude }}, {{ latitude }}</span>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="visible&&field">
      <small>点击地图设置经纬度</small>
      <DeviceLocationMap :fields="[field]" :devices="pin" pickable @pick="pick" />
    </template>
  </div>
</template>
