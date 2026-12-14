<script setup>
import { ref, watch, onMounted, onBeforeUnmount } from 'vue'
import { ArrowUp } from '@element-plus/icons-vue'
const props = defineProps({ briefing:Object, compact:Boolean })
const emit = defineEmits(['consult','height'])
const root = ref(), expanded = ref(false)
const observer = new ResizeObserver(([entry]) => emit('height',entry.target.offsetHeight))
onMounted(() => observer.observe(root.value))
onBeforeUnmount(() => { observer.disconnect(); emit('height',0) })
watch([()=>props.briefing.scenario.code,()=>props.briefing.calm,()=>props.compact],() => {
  expanded.value = !props.compact && !props.briefing.calm && !matchMedia('(max-width:760px)').matches
},{immediate:true})
</script>

<template>
  <div ref="root" class="briefing">
    <Transition name="agent-fade" mode="out-in">
      <button v-if="!expanded" class="brief-pill" :class="{risk:!briefing.calm}" @click="expanded=true">
        <i />{{ briefing.calm?'全基地农情平稳':briefing.riskFieldCount+' 块田需关注' }}
      </button>
      <section v-else class="brief-card">
        <header><strong>今日农情晨报</strong><small>{{ briefing.scenario.name }}</small>
          <button aria-label="收起晨报" @click="expanded=false"><ArrowUp /></button>
        </header>
        <p v-if="briefing.calm">已巡查 {{ briefing.totalFieldCount }} 块田，当前没有达到提醒条件的风险。</p>
        <article v-for="item in briefing.items" :key="item.fieldId">
          <strong>{{ item.fieldName }}</strong> <small>{{ item.growthStage }}</small>
          <p>{{ item.headline }}</p>
          <footer>
            <b v-if="item.avoidableLossYuanPerMu>0">7 日风险 ¥{{ item.avoidableLossYuanPerMu.toFixed(2) }}/亩</b>
            <small v-else-if="item.unreadWatchdogs">{{ item.unreadWatchdogs }} 条哨兵提醒</small>
            <button @click="expanded=false; emit('consult',item)">召专家出方案</button>
          </footer>
        </article>
      </section>
    </Transition>
  </div>
</template>

<style scoped>
.briefing { position:absolute; top:16px; right:16px; z-index:5; font:13px/1.5 system-ui; color:#234736; font-variant-numeric:tabular-nums }
.brief-pill,.brief-card { background:rgba(255,255,255,.95); backdrop-filter:blur(12px); border:1px solid #dce8e0; box-shadow:0 8px 24px rgba(15,42,30,.12),0 1px 3px rgba(15,42,30,.06) }
.brief-card { width:min(330px,calc(100vw - 80px)); box-sizing:border-box; border-radius:18px; padding:12px 16px; max-height:min(45dvh,460px); overflow:auto }
header,footer,button { display:flex; align-items:center; gap:7px }
button { border:0; border-radius:18px; color:#155e42; font:inherit; cursor:pointer; min-height:30px; padding:4px 10px; background:#f6f9f6 }
header strong { font-size:15px }
header button { margin-left:auto; padding:7px }
svg { width:15px }
.brief-pill { background:white; min-height:36px; padding-inline:13px }
i { width:7px; height:7px; background:#155e42; border-radius:50% }
.risk i { background:#b86b11 }
article { border-top:1px solid #dce8e0; margin-top:9px; padding-top:10px }
p { margin:4px 0 8px }
small { font-size:12px; color:#657a6f }
footer { flex-wrap:wrap; justify-content:space-between; color:#b86b11 }
footer button { background:#155e42; color:white }
@media(max-width:760px),(pointer:coarse){button,.brief-pill { min-height:44px; min-width:44px }}
@media(max-width:760px){.briefing { top:68px; right:12px }.brief-card { max-height:32dvh }}
@media(prefers-reduced-motion:no-preference){button { transition:transform 150ms }button:active { transform:scale(.97) }}
</style>
