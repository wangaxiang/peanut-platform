<script setup>
import { ref, watch } from 'vue'
import { Picture } from '@element-plus/icons-vue'
import { pestImageUrl } from '../api/pest'

const props = defineProps({ path: String, alt: String })
const src = ref(null)
const failed = ref(false)
watch(() => props.path, async (path, _, cleanup) => {
  const request = new AbortController()
  let objectUrl
  cleanup(() => {
    request.abort()
    if (objectUrl) URL.revokeObjectURL(objectUrl)
  })
  src.value = null
  failed.value = false
  if (!path) return
  try {
    const url = await pestImageUrl(path, request.signal)
    if (request.signal.aborted) {
      if (url) URL.revokeObjectURL(url)
      return
    }
    objectUrl = url
    src.value = url
    failed.value = !url
  } catch {
    if (!request.signal.aborted) failed.value = true
  }
}, { immediate: true })
</script>

<template>
  <img v-if="src && !failed" :src="src" :alt="alt || '识别图片'" @error="failed = true" />
  <span v-else class="pest-photo-placeholder" role="img" :aria-label="failed ? '图片暂不可用' : '加载识别图片'">
    <Picture aria-hidden="true" /><template v-if="failed">图片暂不可用</template>
  </span>
</template>
