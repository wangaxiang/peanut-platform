<script setup>
import { computed, ref, watch } from 'vue'
import { pestImageUrl, severity } from '../api/pest'

const props = defineProps({ vision:{ type:Object, required:true } })
const image = ref(), lightbox = ref(), failed = ref(false)
const names = computed(() => [...new Set(props.vision.detections.map(b => b.name))].join('、'))
const confidence = computed(() => Math.max(...props.vision.detections.map(b => b.confidence).filter(Number.isFinite)))
watch(() => props.vision.imageUrl, async (path,_,cleanup) => {
  const controller = new AbortController()
  let url
  cleanup(() => { controller.abort(); if (url) URL.revokeObjectURL(url) })
  image.value = null
  failed.value = false
  try {
    url = await pestImageUrl(path,controller.signal)
    if (controller.signal.aborted) URL.revokeObjectURL(url)
    else { image.value = url; failed.value = !url }
  } catch {
    if (!controller.signal.aborted) failed.value = true
  }
}, { immediate:true })
</script>

<template>
  <section class="vision">
    <button type="button" aria-label="放大诊断叶图" :disabled="!image" @click="lightbox.showModal()">
      <svg v-if="image" :viewBox="[0,0,vision.imageWidth,vision.imageHeight].join(' ')">
        <image :href="image" width="100%" height="100%" />
        <rect v-for="({bbox},i) in vision.detections" :key="i" :x="bbox[0]" :y="bbox[1]"
          :width="bbox[2]-bbox[0]" :height="bbox[3]-bbox[1]" stroke="#ffe192" fill="none" stroke-width="2" vector-effect="non-scaling-stroke" />
      </svg>
      <span v-else>{{ failed?'原图不可用':'正在读取叶图' }}</span>
    </button>
    <div>
      <strong>{{ names || '未检出明确目标' }}</strong>
      <span>{{ severity[vision.severity] }}</span>
      <div v-if="vision.detections.length">检出 {{ vision.detections.length }} 个目标</div>
      <div v-if="Number.isFinite(confidence)">最高置信度 {{ (confidence*100).toFixed(1) }}%</div>
    </div>
    <aside v-if="vision.intervals.length">
      <b>防抗性提醒 · 复核用药间隔与轮换要求</b>
      <div v-for="(item,i) in vision.intervals" :key="i">{{ item }}</div>
    </aside>
    <dialog ref="lightbox" aria-label="叶图标注" @click="lightbox.close()">
      <svg v-if="image" :viewBox="[0,0,vision.imageWidth,vision.imageHeight].join(' ')">
        <image :href="image" width="100%" height="100%" />
        <rect v-for="({bbox},i) in vision.detections" :key="i" :x="bbox[0]" :y="bbox[1]"
          :width="bbox[2]-bbox[0]" :height="bbox[3]-bbox[1]" stroke="#ffe192" fill="none" stroke-width="2" vector-effect="non-scaling-stroke" />
      </svg>
      <button type="button">关闭大图</button>
    </dialog>
  </section>
</template>

<style scoped>
.vision { display:grid; grid-template-columns:35% 1fr; align-items:center; gap:12px; padding:12px; margin:12px 0; background:white; border-radius:16px; border:1px solid #dce8e0; color:#385648; font-size:13px; line-height:1.9; font-variant-numeric:tabular-nums }
strong { display:block; font-size:15px }
span,aside { padding:3px 9px; background:#edf6ef; color:#155e42; border-radius:10px }
aside { grid-column:1/-1; background:#fff7e9; color:#b86b11; padding:10px }
button,dialog { border:0; background:#f6f9f6; padding:0; border-radius:10px; cursor:zoom-in; overflow:hidden }
svg { width:100%; display:block; max-height:160px }
dialog { width:min(960px,92vw); margin:auto; cursor:zoom-out; text-align:center }
dialog::backdrop { background:#102b20aa }
dialog svg { max-height:80vh }
dialog button { cursor:pointer; min-height:44px; color:#155e42 }
</style>
