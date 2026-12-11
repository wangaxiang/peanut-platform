<script setup>
import { Printer } from '@element-plus/icons-vue'
import { computed } from 'vue'
import { dateTime, levelNames, number, rateFields } from '../api/prescriptions'
const props = defineProps({ modelValue:Boolean, record:Object, context:Object, groups:Array, fieldName:String })
const emit = defineEmits(['update:modelValue'])
const summary = computed(()=>props.record?.summary || {})
const spray = computed(()=>props.record?.mapType==='spray')
const weather = computed(()=>props.context?.weather || {})
const average = (group,key) => group.area ? number(group.sums[key]/group.area,2) : '—'
const printedAt = computed(()=>props.modelValue ? dateTime(new Date()) : '')
const print = () => window.print()
</script>

<template>
  <Teleport to="body">
    <div v-if="modelValue && record" class="ps-print-host">
      <el-dialog :model-value="modelValue" title="A4 施工单预览" width="min(94vw, 850px)" class="ps-print-dialog" align-center
                 @update:model-value="v=>emit('update:modelValue',v)">
        <article class="ps-sheet">
          <header><div><p>精准作业 · #{{ record.id }}</p><h1>{{ spray?'配药施工单':'配肥施工单' }}</h1></div><span>{{ printedAt }}</span></header>
          <dl class="ps-sheet-info">
            <div><dt>地块</dt><dd>{{ fieldName }}</dd></div><div><dt>生育期</dt><dd>{{ record.growthStage || '—' }}</dd></div>
            <div><dt>计划面积</dt><dd>{{ number(summary.total_area_mu,2) }} 亩</dd></div>
            <div><dt>风速／气温</dt><dd>{{ number(weather.wind_speed_m_s) }} m/s · {{ number(weather.temperature_c) }} °C</dd></div>
            <div><dt>降雨概率</dt><dd>{{ number(weather.rain_probability_pct,0) }}%</dd></div>
            <div v-if="spray"><dt>药剂</dt><dd>{{ record.chemicalName || '待核对' }}</dd></div>
          </dl>
          <h2>{{ spray?'配药用量':'商品肥折算' }}</h2>
          <table v-if="spray" class="ps-table"><thead><tr><th>总药量</th><th>总兑水</th><th>估算箱数</th><th>平均每箱加药</th></tr></thead>
            <tbody><tr><td>{{ number(summary.total_dose,2) }} {{ summary.dose_unit?.split('/')[0] }}</td>
              <td>{{ number(summary.total_water_l,2) }} L</td><td>{{ number(summary.tank_count,0) }}</td>
              <td>{{ number(summary.dose_per_tank,2) }} {{ summary.dose_unit?.split('/')[0] }}／{{ number(summary.tank_capacity_l,0) }} L 箱</td></tr></tbody></table>
          <table v-else class="ps-table"><thead><tr><th>品名</th><th>纯养分比例</th><th>全田用量</th><th>参考袋数</th></tr></thead>
            <tbody><tr v-for="p in summary.commercial_fertilizers" :key="p.name"><td>{{ p.name }}</td><td>{{ number(p.nutrient_fraction*100,0) }}%</td>
              <td>{{ number(p.total_kg,2) }} kg</td><td>{{ p.reference_bags }} 袋 × {{ p.bag_kg }} kg</td></tr></tbody></table>
          <h2>按档位施工</h2>
          <table class="ps-table"><thead><tr><th>档位</th><th>面积（亩）</th><th v-for="[key,label] in rateFields[record.mapType]" :key="key">{{ label }}</th></tr></thead>
            <tbody><tr v-for="g in groups" :key="g.level"><td>{{ levelNames[record.mapType][g.level] }}</td><td>{{ number(g.area,2) }}</td>
              <td v-for="[key] in rateFields[record.mapType]" :key="key">{{ average(g,key) }} {{ g.area ? key==='dose_per_mu'?summary.dose_unit:key==='water_l_per_mu'?'L/亩':'kg/亩' : '' }}</td></tr></tbody></table>
          <h2>作业安全与签字</h2>
          <ul class="ps-print-rules"><li v-for="(g,i) in record.guardrails" :key="i">{{ g.message }}</li>
            <li v-if="spray">安全间隔期按已核对的登记标签填写：______ 天。配药时穿戴标签要求的防护用品。</li>
            <li v-else>按实测土壤状况复核用量，装料与撒施时佩戴适当防护用品。</li>
          </ul>
          <div class="ps-signatures"><span>审核人 __________________</span><span>作业人 __________________</span><span>日期 ________________</span></div>
        </article>
        <template #footer><el-button @click="emit('update:modelValue',false)">关闭预览</el-button><el-button type="primary" :icon="Printer" @click="print">打印 A4 施工单</el-button></template>
      </el-dialog>
    </div>
  </Teleport>
</template>
