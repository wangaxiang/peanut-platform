<script setup>
import { ref } from 'vue'
import { ArrowDown, Search } from '@element-plus/icons-vue'
defineProps({
  metrics: Map,
  fields: { type: Array, required: true },
  selectedId: Number,
  loading: Boolean,
  total: Number,
  page: Number,
  keyword: String,
})
defineEmits(['update:keyword', 'update:page', 'select'])
const collapsed = ref(false)
const stages = { 苗期: 'seedling', 花针期: 'flowering', 结荚期: 'pod', 饱果期: 'mature', 收获期: 'harvest', 待播种: 'pending', 未播种: 'pending' }
const area = value => Number(value).toLocaleString('zh-CN', { maximumFractionDigits: 2 })
</script>

<template>
  <aside class="field-sidebar" :class="{ 'is-collapsed': collapsed }" aria-label="地块列表">
    <div class="sidebar-heading">
      <h2>地块列表</h2>
      <div class="sidebar-head-right">
        <span class="record-count">{{ total }} 块</span>
        <button type="button" class="sidebar-collapse-btn" :aria-expanded="!collapsed"
          :aria-label="collapsed ? '展开地块列表' : '收起地块列表'"
          :title="collapsed ? '展开地块列表' : '收起地块列表'"
          @click="collapsed = !collapsed">
          <ArrowDown aria-hidden="true" />
        </button>
      </div>
    </div>
    <template v-if="!collapsed">
      <el-input :model-value="keyword" :prefix-icon="Search" clearable
        placeholder="搜索地块或品种" aria-label="搜索地块或品种" @update:model-value="$emit('update:keyword', $event)" />
      <div class="field-rows" :aria-busy="loading">
        <p v-if="loading && !fields.length" class="list-message" role="status">正在加载地块…</p>
        <div v-else-if="!fields.length" class="list-empty">
          <span class="empty-symbol" aria-hidden="true">▱</span>
          <strong>{{ keyword ? '未找到匹配的地块' : '暂无地块' }}</strong>
          <p v-if="!keyword">在地图上绘制你的第一块农田。</p>
        </div>
        <button v-for="field in fields" :key="field.id" type="button" class="field-row"
          :class="{ active: field.id === selectedId }" :aria-pressed="field.id === selectedId"
          @click="$emit('select', field)">
          <span>
            <strong>{{ field.name }}</strong>
            <span class="field-measure">{{ area(field.areaMu) }} 亩<span v-if="field.variety"> · {{ field.variety }}</span></span>
          </span>
          <i v-if="metrics?.get(field.id)?.activeAlertCount" class="plot-alert-dot" role="img"
            :aria-label="`${metrics.get(field.id).activeAlertCount} 条活动告警`" :title="`${metrics.get(field.id).activeAlertCount} 条活动告警`" />
          <span class="stage-tag" :class="stages[field.currentGrowthStage]">{{ field.daysAfterSow < 0 ? '计划播种 · 距播期 '+(-field.daysAfterSow)+' 天' : field.currentGrowthStage==='未播种'?'待播种':field.currentGrowthStage }}</span>
        </button>
      </div>
      <el-pagination v-if="total > 20" small layout="prev, pager, next" :total="total" :page-size="20"
        :current-page="page + 1" :pager-count="5" @current-change="$emit('update:page', $event - 1)" />
    </template>
  </aside>
</template>

<style scoped>
.sidebar-head-right { display:flex; align-items:center; gap:6px; }
.sidebar-collapse-btn {
  width:28px; height:28px; padding:0; display:grid; place-items:center;
  border:1px solid var(--command-line, #dce6dc); border-radius:8px;
  background:transparent; color:var(--command-muted, #456253); cursor:pointer;
  transition:transform 170ms ease, background 150ms ease;
}
.sidebar-collapse-btn:hover { background:rgba(98, 184, 139, 0.14); }
.sidebar-collapse-btn svg { width:14px; height:14px; transition:transform 180ms ease; transform:rotate(180deg); }
.field-sidebar.is-collapsed { gap:0; padding-block:11px; width:auto; min-width:196px; }
.field-sidebar.is-collapsed .sidebar-collapse-btn svg { transform:rotate(0deg); }
.command-map .stage-tag.harvest { background:#fce8c4; color:#783e07; }
.command-map .stage-tag.pending { background:#e8edf2; color:#384f63; }
.command-map.is-dark .stage-tag.harvest { background:#5e3d19; color:#ffe0a1; }
.command-map.is-dark .stage-tag.pending { background:#344650; color:#d9e9f5; }
.plot-alert-dot { width:8px; height:8px; flex:0 0 8px; background:#dc2626; border-radius:50%; margin-inline:4px; }
</style>
