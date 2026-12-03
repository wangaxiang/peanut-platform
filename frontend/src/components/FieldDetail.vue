<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { getIotOverview } from '../api/iot'
import { soilMoistureStatus } from '../api/agronomy'

const props=defineProps({ field: Object, events: Array, total: Number, page: Number, loading: Boolean, error: String, canWrite: Boolean, canDelete: Boolean })
defineEmits(['close', 'edit', 'add-event', 'change-page', 'delete', 'edit-event', 'delete-event', 'copilot'])

const snapshot=ref(null)
const unavailable=ref(false)
let request=0, timer
const moisture=computed(()=>{
  const metric=snapshot.value?.metrics.find(item=>item.code==='soil_moisture_vwc_pct')
  return metric && soilMoistureStatus(metric.reading.value,props.field?.fieldCapacityVwc)
})
async function refresh() {
  const current=++request
  const id=props.field?.id
  if (!id) return
  try {
    const result=await getIotOverview({fieldId:id})
    if (current===request) {snapshot.value=result;unavailable.value=false}
  } catch {if (current===request) unavailable.value=true}
}
watch(()=>props.field?.id,()=>{snapshot.value=null;unavailable.value=false;refresh()},{immediate:true})
onMounted(()=>{timer=setInterval(()=>{if(!document.hidden) refresh()},30000)})
onBeforeUnmount(()=>{request++;clearInterval(timer)})

const types = {
  sow: { text: '播种', icon: '●' },
  fertilize: { text: '施肥', icon: '✚' },
  spray: { text: '打药', icon: '✦' },
  harvest: { text: '收获', icon: '◆' },
  irrigate: { text: '灌溉', icon: '◉' },
}
</script>

<template>
  <aside v-if="field" class="field-detail" aria-label="地块详情">
    <div class="detail-header">
      <div><span class="detail-caption">地块档案</span><h2>{{ field.name }}</h2></div>
      <button class="icon-button" type="button" aria-label="关闭地块详情" @click="$emit('close')">×</button>
    </div>
    <div class="detail-body">
      <div class="detail-actions">
        <button v-if="canWrite" class="text-button edit-field" type="button" @click="$emit('edit')">编辑档案</button>
        <el-button v-if="canDelete" type="danger" link @click="$emit('delete')">删除地块</el-button>
      </div>
      <dl class="field-facts">
        <div><dt>面积</dt><dd>{{ Number(field.areaMu).toLocaleString('zh-CN') }} 亩</dd></div>
        <div><dt>土壤</dt><dd>{{ field.soilType || '未填写' }}</dd></div>
        <div><dt>品种</dt><dd>{{ field.variety || '未填写' }}</dd></div>
        <div><dt>负责人</dt><dd>{{ field.ownerName || '未填写' }}</dd></div>
        <div><dt>备注</dt><dd>{{ field.remark || '未填写' }}</dd></div>
        <div><dt>播种日期</dt><dd>{{ field.sowDate || '未填写' }}</dd></div>
        <div><dt>生育期</dt><dd>{{ field.currentGrowthStage }}</dd></div>
        <div v-if="field.daysAfterSow >= 0 && field.daysAfterSow !== null">
          <dt>播后天数</dt><dd>{{ field.daysAfterSow }} 天</dd>
        </div>
      </dl>
      <section class="field-live-panel" aria-label="田间实时微看板">
        <h3>田间实时微看板</h3>
        <p v-if="unavailable" class="ops-muted">暂时无法读取田间数据 <button type="button" class="text-button" @click="refresh">重试</button></p>
        <dl>
          <div><dt>在线设备</dt><dd>{{ snapshot ? snapshot.online + ' 台' : '—' }}</dd></div>
          <div><dt>最新墒情</dt><dd><span v-if="moisture" class="soil-status" :data-tone="moisture.tone">{{ moisture.label }} · {{ moisture.percent }}% FC</span><span v-else>暂无</span></dd></div>
          <div><dt>未处理告警</dt><dd>{{ snapshot ? snapshot.activeAlerts + ' 条' : '—' }}</dd></div>
        </dl>
        <nav class="field-live-links" aria-label="地块快捷操作">
          <a :href="'#/patrol/devices?fieldId='+field.id">设备台账</a>
          <a :href="'#/patrol/analytics?fieldId='+field.id">环境曲线</a>
          <a :href="'#/patrol/missions?fieldId='+field.id">无人机巡田</a>
          <button type="button" @click="$emit('copilot')">Copilot 诊断</button>
        </nav>
      </section>
      <div class="timeline-heading">
        <h3>农事记录</h3>
        <button v-if="canWrite" class="text-button" type="button" @click="$emit('add-event')">＋ 记录农事</button>
      </div>
      <p v-if="error" class="inline-error" role="alert">{{ error }}</p>
      <p v-else-if="loading" class="timeline-empty" role="status">正在加载记录…</p>
      <p v-else-if="!events.length" class="timeline-empty">暂无农事记录</p>
      <ol v-else class="timeline">
        <li v-for="event in events" :key="event.id">
          <span class="timeline-icon" :class="event.eventType" aria-hidden="true">{{ types[event.eventType]?.icon }}</span>
          <div>
            <strong>{{ types[event.eventType]?.text }}</strong>
            <p v-if="event.amount != null">{{ event.amount }} {{ event.unit }}</p>
            <p v-if="event.operator">{{ event.operator }}</p>
            <p v-if="event.remark">{{ event.remark }}</p>
            <div v-if="canWrite">
              <el-button link @click="$emit('edit-event', event)">编辑</el-button>
              <el-button type="danger" link @click="$emit('delete-event', event)">删除</el-button>
            </div>
          </div>
          <time :datetime="event.eventDate">{{ event.eventDate }}</time>
        </li>
      </ol>
      <el-pagination v-if="total > 20" small layout="prev, pager, next" :page-size="20" :total="total"
        :current-page="page + 1" :pager-count="5" @current-change="$emit('change-page', $event - 1)" />
    </div>
  </aside>
</template>
