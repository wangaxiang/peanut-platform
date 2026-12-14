<script setup>
import { Close, Plus, Search } from '@element-plus/icons-vue'
import { ElButton, ElCheckbox, ElInput, ElOption, ElPagination, ElSelect } from 'element-plus'

defineProps({
  metrics: Map,
  fields: { type: Array, required: true },
  selectedId: Number,
  loading: Boolean,
  total: Number,
  page: Number,
  keyword: String,
  stage: String,
  alertsOnly: Boolean,
  canDraw: Boolean,
  hasFields: Boolean,
})
defineEmits(['update:keyword', 'update:page', 'update:stage', 'update:alertsOnly', 'select', 'draw', 'close'])

const stages = {
  未播种: 'pending',
  播种期: 'pending',
  出苗期: 'seedling',
  苗期: 'seedling',
  花针期: 'flowering',
  结荚期: 'pod',
  饱果期: 'mature',
  收获期: 'harvest',
  '已收获/休耕': 'pending',
}
const area = value => Number(value).toLocaleString('zh-CN', { maximumFractionDigits: 2 })
</script>

<template>
  <section class="field-sidebar field-popover" aria-label="地块列表">
    <div class="sidebar-heading">
      <h2>地块列表</h2>
      <div class="sidebar-head-right">
        <span class="record-count">{{ total }} 块</span>
        <button type="button" class="sidebar-close-btn" aria-label="收起地块列表" title="收起地块列表" @click="$emit('close')">
          <Close aria-hidden="true" />
        </button>
      </div>
    </div>
    <el-input
      :model-value="keyword"
      :prefix-icon="Search"
      clearable
      placeholder="搜索地块或品种"
      aria-label="搜索地块或品种"
      @update:model-value="$emit('update:keyword', $event)"
    />
    <div class="field-list-filters">
      <el-select
        :model-value="stage ?? ''"
        placeholder="全部生育期"
        aria-label="筛选生育期"
        :teleported="false"
        @update:model-value="$emit('update:stage', $event ?? '')"
      >
        <el-option label="全部生育期" value="" />
        <el-option v-for="(_, name) in stages" :key="name" :label="name" :value="name" />
      </el-select>
      <el-checkbox :model-value="alertsOnly" @update:model-value="$emit('update:alertsOnly', $event)">仅看告警</el-checkbox>
    </div>
    <div class="field-rows" :aria-busy="loading">
      <p v-if="loading && !fields.length" class="list-message" role="status">正在加载地块…</p>
      <div v-else-if="!fields.length" class="list-empty">
        <span class="empty-symbol" aria-hidden="true">▱</span>
        <strong>{{ keyword || stage || alertsOnly ? '未找到匹配的地块' : '暂无地块' }}</strong>
        <el-button v-if="!hasFields && !keyword && !stage && !alertsOnly && canDraw" type="primary" :icon="Plus" @click="$emit('draw')">
          绘制第一块农田
        </el-button>
      </div>
      <button
        v-for="field in fields"
        :key="field.id"
        type="button"
        class="field-row"
        :class="{ active: field.id === selectedId }"
        :aria-pressed="field.id === selectedId"
        @click="$emit('select', field)"
      >
        <span>
          <strong>{{ field.name }}</strong>
          <span class="field-measure">{{ area(field.areaMu) }} 亩<span v-if="field.variety"> · {{ field.variety }}</span></span>
        </span>
        <i
          v-if="metrics?.get(field.id)?.activeAlertCount"
          class="plot-alert-dot"
          role="img"
          :aria-label="`${metrics.get(field.id).activeAlertCount} 条活动告警`"
          :title="`${metrics.get(field.id).activeAlertCount} 条活动告警`"
        />
        <span
          class="stage-tag"
          :class="stages[field.currentGrowthStage]"
          :title="field.daysAfterSow < 0 ? '计划播种，距播期 ' + (-field.daysAfterSow) + ' 天' : field.currentGrowthStage"
        >
          {{ field.daysAfterSow < 0 ? '距播期 ' + (-field.daysAfterSow) + ' 天' : field.currentGrowthStage === '未播种' ? '待播种' : field.currentGrowthStage }}
        </span>
      </button>
    </div>
    <el-pagination
      v-if="total > 20"
      small
      layout="prev, pager, next"
      :total="total"
      :page-size="20"
      :current-page="page + 1"
      :pager-count="5"
      @current-change="$emit('update:page', $event - 1)"
    />
  </section>
</template>

<style scoped>
.sidebar-heading h2,
.record-count {
  white-space: nowrap;
}
.sidebar-head-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: none;
}
.field-row > span:first-child {
  min-width: 0;
}
.field-row strong,
.field-measure {
  display: block;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.field-row .stage-tag {
  flex: none;
  white-space: nowrap;
}
.field-list-filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 8px;
}
.field-list-filters .el-select {
  flex: 1;
  min-width: 118px;
}
.list-empty .el-button {
  min-height: 40px;
}
.sidebar-close-btn {
  width: 28px;
  height: 28px;
  padding: 0;
  display: grid;
  place-items: center;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: var(--command-muted, #4f6b5d);
  cursor: pointer;
  transition: background 140ms ease, color 140ms ease;
}
.sidebar-close-btn:hover {
  background: rgba(21, 94, 66, 0.1);
  color: #155e42;
}
.sidebar-close-btn svg {
  width: 14px;
  height: 14px;
}
.command-map .stage-tag.harvest { background: #fce8c4; color: #783e07; }
.command-map .stage-tag.pending { background: #e8edf2; color: #384f63; }
.command-map.is-dark .stage-tag.harvest { background: #5e3d19; color: #ffe0a1; }
.command-map.is-dark .stage-tag.pending { background: #344650; color: #d9e9f5; }
.plot-alert-dot {
  width: 8px;
  height: 8px;
  flex: 0 0 8px;
  background: #dc2626;
  border-radius: 50%;
  margin-inline: 4px;
}
</style>
