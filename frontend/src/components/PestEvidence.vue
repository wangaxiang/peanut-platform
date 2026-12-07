<script setup>
import { percent, pestMapLink } from '../api/pest'

const props = defineProps({ detail: Object, frame: Object })
defineEmits(['frame', 'detail'])

const indicators = [
  ['temperatureC', '气温', ' °C'], ['humidityPct', '相对湿度', '%'],
  ['leafWetnessPct', '叶面湿度', '%'], ['rainForecast', '降雨预报', ''], ['consecutiveRain', '连阴雨', ''],
  ['insectCount', '虫口', ''], ['sporeCount', '孢子', ''],
]
function age(key) {
  const value = props.detail.envSnapshot?.sensorAgeMinutes?.[key]
  return Number.isFinite(value) ? value : null
}
function observation(key, unit) {
  const value = props.detail.envSnapshot?.[key]
  if (props.detail.envSnapshot?.missingFlags?.[key] === true) return age(key) == null ? '缺测' : '数据过期'
  if (typeof value === 'boolean') return value ? '有' : '无'
  return value == null ? '缺测' : value + unit
}
</script>

<template>
  <section v-if="detail.videoSummary" class="pest-evidence">
    <h3>短视频巡田摘要</h3>
    <p class="pest-facts">时长 {{ detail.videoSummary.durationSec }} 秒 · 抽帧 {{ detail.videoSummary.sampledFrames }} 张 · 发生率 {{ percent(detail.videoSummary.infectionRate) }}</p>
    <div v-if="detail.videoSummary.keyFrames?.length" class="pest-keyframes">
      <el-button size="small" :aria-pressed="!frame" @click="$emit('frame', null)">主帧与检测框</el-button>
      <button v-for="keyFrame in detail.videoSummary.keyFrames" :key="keyFrame.timestampSec" type="button"
        :aria-pressed="frame === keyFrame" @click="$emit('frame', keyFrame)">
        <img :src="'data:image/jpeg;base64,' + keyFrame.thumbnailBase64" alt="" />
        <span>{{ keyFrame.timestampSec }} 秒</span>
        <small v-if="keyFrame.name">{{ keyFrame.name }} {{ percent(keyFrame.confidence) }}</small>
      </button>
    </div>
  </section>
  <section v-if="detail.envSnapshot || detail.fusionResult" class="pest-evidence">
    <h3>视觉与农艺融合</h3>
    <p v-if="detail.fusionResult?.agronomicConflict" class="pest-warning" role="status">
      视觉证据强烈但与当前农艺环境反常，已保留检测框并建议专家复核。
    </p>
    <div class="pest-evidence-grid">
      <div v-if="detail.envSnapshot">
        <h4>拍摄时刻环境快照</h4>
        <dl class="pest-evidence-facts">
          <div><dt>生育期</dt><dd>{{ detail.envSnapshot.growthStage || '缺测' }}</dd></div>
          <div v-for="[key, label, unit] in indicators" :key="key">
            <dt>{{ label }}</dt><dd>{{ observation(key, unit) }}
              <small v-if="age(key) != null" class="pest-muted"> · {{ Math.max(0, Math.round(age(key))) }} 分钟前</small>
            </dd>
          </div>
        </dl>
      </div>
      <div v-if="detail.fusionResult">
        <h4>融合评分对比</h4>
        <p class="pest-muted">{{ detail.fusionResult.summary ?? detail.fusionResult.explanation }}</p>
        <ul v-if="detail.fusionResult.candidates?.length" class="pest-evidence-list">
          <li v-for="(item, i) in detail.fusionResult.candidates" :key="i">
            <strong>{{ item.name }}</strong>
            <span class="pest-facts">视觉 {{ percent(item.visionConf) }} → 融合 {{ percent(item.fusedConf) }}</span>
            <small v-if="item.reason">{{ item.reason }}</small>
          </li>
        </ul>
      </div>
    </div>
  </section>
  <section v-if="detail.efficacy" class="pest-evidence">
    <h3>施药防效量化对比</h3>
    <p class="pest-facts">施药前 {{ percent(detail.efficacy.beforeAreaRatio) }} → {{ detail.efficacy.daysAfterTreatment }} 天后 {{ percent(detail.efficacy.afterAreaRatio) }}
      <span class="pest-badge" :data-severity="detail.efficacy.reductionPct >= 20 ? 'none' : 'medium'">压减率 {{ percent(detail.efficacy.reductionPct / 100) }}</span>
    </p>
    <p>{{ detail.efficacy.comment }}</p>
    <el-button v-if="detail.efficacy.baselineDetectionId" size="small" @click="$emit('detail', detail.efficacy.baselineDetectionId)">查看基线记录</el-button>
  </section>
  <section v-if="detail.ndviStressZones?.length" class="pest-evidence">
    <h3>航拍 NDVI 胁迫斑块</h3>
    <ul class="pest-evidence-list">
      <li v-for="(zone, i) in detail.ndviStressZones" :key="i">
        <strong>斑块 {{ i + 1 }}<span v-if="zone.needsGroundCheck" class="pest-badge" data-severity="medium">待地面复核</span></strong>
        <span class="pest-facts">NDVI {{ zone.meanNdvi?.toFixed(2) }}<template v-if="Number.isFinite(zone.areaMu)"> · {{ zone.areaMu.toFixed(2) }} 亩</template></span>
        <a v-if="zone.geoLocation" class="pest-link" :href="pestMapLink(detail.detection.fieldId, zone.geoLocation)">地图定位核查</a>
      </li>
    </ul>
  </section>
</template>
