<script setup>
import { computed, ref } from 'vue'
import { ArrowDown, Compass } from '@element-plus/icons-vue'
import { ElButton, ElPopover } from 'element-plus'
import { useScenarioStore } from '../stores/scenario'

const store = useScenarioStore()
const open = ref(false)
const error = ref('')
const shortNames = {
  flowering_drought: '花针干旱',
  pod_rain_lodging: '结荚连雨',
  filling_aflatoxin_harvest: '饱果防霉',
}
const fullLabel = computed(() => store.scenario?.active ? '演练 · ' + store.scenario.name : '情景沙盒')
const label = computed(() => store.scenario?.active
  ? '演练 · ' + (shortNames[store.scenario.code] || store.scenario.name)
  : '情景沙盒')
async function choose(code) {
  error.value = ''
  try {
    await store.choose(code)
    open.value = false
  } catch {
    error.value = '情景切换失败，请重试。'
  }
}
</script>

<template>
  <el-popover v-model:visible="open" popper-class="bp-scenario-popover" trigger="click" placement="bottom-end"
    :width="360" :show-arrow="false">
    <template #reference>
      <button type="button" class="bp-control bp-weather scenario-capsule" :class="{ 'is-active': store.scenario?.active }"
        :aria-label="fullLabel" :title="fullLabel" :aria-expanded="open" aria-haspopup="dialog">
        <Compass aria-hidden="true" /><span>{{ label }}</span><ArrowDown aria-hidden="true" />
      </button>
    </template>
    <section class="scenario-menu" aria-label="时空情景演练">
      <header>
        <strong>情景沙盒</strong>
        <small v-if="store.scenario?.active">演练日期 {{ store.scenario.simulatedDate }}</small>
        <el-button v-if="store.scenario?.active" text :disabled="store.busy" @click="choose('live')">恢复真实实况</el-button>
      </header>
      <button v-for="option in store.scenario?.options" v-show="option.code !== 'live' || !store.scenario.active"
        :key="option.code" type="button" class="scenario-choice" :aria-pressed="option.code === store.scenario.code"
        :disabled="store.busy" @click="choose(option.code)">
        <strong>{{ option.name }}</strong><small>{{ option.description }}</small>
      </button>
      <p v-if="error" role="alert">{{ error }}</p>
    </section>
  </el-popover>
</template>

<style>
.scenario-capsule { min-width:0; max-width:clamp(100px, 14vw, 215px); }
.scenario-capsule > span { min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
.scenario-capsule > svg { flex:none; }
.scenario-capsule.is-active { color:#655a28; border-color:#e5d9ad; background:#faf6e8; }
.el-popper.bp-scenario-popover { max-width:calc(100vw - 20px); background:#ffffff !important; border:1px solid #dce8e0 !important; border-radius:14px !important; box-shadow:0 10px 30px rgba(14, 42, 30, 0.12) !important; }
.scenario-menu { display:grid; gap:7px; font-variant-numeric:tabular-nums; }
.scenario-menu header { display:flex; align-items:center; flex-wrap:wrap; gap:4px 9px; padding:2px 3px 6px; }
.scenario-menu header > strong { margin-right:auto; }
.scenario-menu p { margin:0; color:#98483c; }
.scenario-choice { display:grid; gap:3px; min-height:44px; padding:8px 10px; text-align:left; border:1px solid #deebe2; border-radius:9px; background:#fff; color:#284738; font:inherit; cursor:pointer; }
.scenario-choice small { color:#52665a; line-height:1.35; }
.scenario-choice[aria-pressed=true], .scenario-choice:hover { border-color:#9bc5ac; background:#f0f7f2; }
@media(prefers-reduced-motion:no-preference) {
  .scenario-choice { transition:transform 140ms ease; }
  .scenario-choice:active { transform:scale(.99); }
}
@media(max-width:660px) { .scenario-capsule { padding-inline:6px; width:auto; max-width:112px; } .scenario-capsule > svg:last-child { display:none; } }
</style>
