<script setup>
import { reactive, ref } from 'vue'
import { Search } from '@element-plus/icons-vue'
import { ElDrawer, ElEmpty, ElProgress, ElTag } from 'element-plus'
import { searchKnowledge } from '../api/knowledge'

const props = defineProps({ token: String })
const open = defineModel({ type: Boolean, default: false })
const form = reactive({ question: '', variety: '', growthStage: '' })
const stages = ['苗期', '花针期', '结荚期', '饱果期', '收获期']
const hits = ref(null)
const loading = ref(false)
const error = ref('')
const matcher = ref(null)
const segmenter = new Intl.Segmenter('zh-CN', { granularity: 'word' })

function mark(content) {
  if (!matcher.value) return [{ text: content, hit: false }]
  return content.split(matcher.value).map((text, index) => ({ text, hit: index % 2 === 1 }))
}

async function search() {
  if (loading.value || !form.question.trim()) return
  loading.value = true
  error.value = ''
  try {
    const query = { ...form, question: form.question.trim() }
    const terms = [...new Set([...segmenter.segment(query.question)]
      .filter(item => item.isWordLike && item.segment.length >= 2).map(item => item.segment)
      .concat([query.variety, query.growthStage]).filter(Boolean))]
    matcher.value = terms.length ? new RegExp('(' + terms.sort((a, b) => b.length - a.length)
      .map(word => word.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|') + ')', 'i') : null
    hits.value = (await searchKnowledge(query, props.token)).hits
  } catch (failure) {
    error.value = failure.response?.data?.msg || '检索失败，请重试'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <el-drawer v-model="open" title="检索命中测试沙盒" size="min(660px, 100vw)" append-to-body>
    <form class="retrieve-form" @submit.prevent="search">
      <el-input v-model="form.question" type="textarea" :rows="3" maxlength="2000" aria-label="农艺测试问题"
        placeholder="例如：花生花针期的田间持水量怎么管理？" />
      <div class="retrieve-fields">
        <el-input v-model="form.variety" maxlength="100" clearable placeholder="模拟品种（可选）" aria-label="模拟品种" />
        <el-select v-model="form.growthStage" clearable placeholder="模拟生育期（可选）" aria-label="模拟生育期">
          <el-option v-for="value in stages" :key="value" :label="value" :value="value" />
        </el-select>
        <el-button type="primary" native-type="submit" :icon="Search" :loading="loading">测试检索</el-button>
      </div>
    </form>
    <p v-if="error" class="knowledge-error" role="alert">{{ error }}</p>
    <section v-if="hits" class="retrieve-results" aria-label="向量检索结果">
      <h3>命中切片 <el-tag effect="plain" round>{{ hits.length }} / 5</el-tag></h3>
      <el-empty v-if="!hits.length" description="知识库暂无可检索切片" />
      <article v-for="hit in hits" :key="hit.id">
        <h4>{{ hit.sourceTitle || '未命名资料' }}</h4>
        <div class="score">
          <el-progress :percentage="Math.max(0, Math.min(100, Math.round(hit.score * 100)))" :show-text="false" />
          <small>余弦相似度 {{ (hit.score * 100).toFixed(1) }}%</small>
        </div>
        <p><template v-for="(part, index) in mark(hit.content)" :key="index"><mark v-if="part.hit">{{ part.text }}</mark><template v-else>{{ part.text }}</template></template></p>
      </article>
    </section>
  </el-drawer>
</template>

<style scoped>
.retrieve-form, .retrieve-results { display: grid; gap: 12px; }
.retrieve-fields { display: grid; grid-template-columns: 1fr 1fr auto; gap: 8px; }
.retrieve-results { margin-top: 20px; }
.retrieve-results h3, .retrieve-results h4 { margin: 0; }
.retrieve-results article { padding: 14px; border: 1px solid #e5ece8; border-radius: 16px; }
.retrieve-results article p { margin-bottom: 0; line-height: 1.6; white-space: pre-wrap; overflow-wrap: anywhere; }
.score { display: flex; align-items: center; gap: 10px; margin-top: 8px; }
.score .el-progress { flex: 1; }
mark { color: #623a0d; background: #fbe8bb; border-radius: 3px; padding-inline: 2px; }
@media (max-width: 520px) {
  .retrieve-fields { grid-template-columns: 1fr 1fr; }
  .retrieve-fields :deep(.el-input__wrapper), .retrieve-fields :deep(.el-select__wrapper),
  .retrieve-fields .el-button { min-height: 44px; }
  .retrieve-form :deep(.el-input__inner), .retrieve-form :deep(.el-textarea__inner) { font-size: 16px; }
}
</style>
