<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ApiError } from '../api'
import { authenticatedRequest, session } from '../auth'
import { discardEditable, drafts } from './drafts'
import { categories, priorities, localTime } from './tickets'

const router = useRouter()
const draft = drafts.get(Number(useRoute().params.key))!
const fields = draft.fields
const form = ref<HTMLFormElement>()
const issue = ref('')
const reviewLink = { path: '/tickets', query: { review: String(draft.key) } }
onBeforeRouteLeave(() => !session.value || draft.state !== 'sending')
onBeforeUnmount(() => {
  if (draft.origin === '/tickets') discardEditable(draft.key)
})

async function submit() {
  if (draft.state !== 'editing' || !form.value?.reportValidity()) return
  const owner = session.value
  draft.state = 'sending'
  draft.attemptedAt = new Date().toISOString()
  issue.value = ''
  const { product, category, title, description, priority, categoryCustomName } = fields
  const payload = { product, category, title, description, priority,
    ...(category === 'OTHER' ? { categoryCustomName } : {}) }
  let id: number
  try {
    const response = await authenticatedRequest('/tickets', {
      method: 'POST', body: JSON.stringify(payload), signal: AbortSignal.timeout(30_000),
    })
    const created = await response.json()
    if (response.status !== 201 || !Number.isSafeInteger(created.id) || created.id <= 0) {
      throw new Error('未取得有效的建单回执')
    }
    id = created.id
  } catch (error) {
    if (session.value !== owner) return
    if (error instanceof ApiError && error.status >= 400 && error.status < 500 && error.status !== 408) {
      draft.state = 'editing'
      issue.value = (error.status === 400 ? '请修正表单后提交。' : '') + error.message
    } else {
      draft.state = 'uncertain'
    }
    return
  }
  if (session.value !== owner) return
  draft.state = 'editing'
  drafts.delete(draft.key)
  await router.replace('/tickets/' + id)
}
</script>

<template>
  <div class="page-heading">
    <h1>提交工单</h1>
    <button type="button" class="secondary" :disabled="draft.state === 'sending'" @click="router.push(draft.origin)">返回</button>
  </div>
  <form ref="form" class="panel ticket-form" @submit.prevent>
    <fieldset :disabled="draft.state !== 'editing'">
      <label>产品<input v-model="fields.product" required maxlength="100" /></label>
      <div class="ticket-field">
        <label for="ticket-category">分类</label>
        <select id="ticket-category" v-model="fields.category" required>
          <option value="" disabled>请选择分类</option>
          <option v-for="(label, code) in categories" :key="code" :value="code">{{ label }}</option>
        </select>
      </div>
      <label v-if="fields.category === 'OTHER'">自定义分类名称<input v-model="fields.categoryCustomName" required /></label>
      <label>标题<input v-model="fields.title" required maxlength="200" /></label>
      <label>问题描述<textarea v-model="fields.description" required maxlength="10000" rows="5"></textarea></label>
      <div class="ticket-field">
        <label for="ticket-priority">优先级</label>
        <select id="ticket-priority" v-model="fields.priority" required>
          <option v-for="(label, code) in priorities" :key="code" :value="code">{{ label }}</option>
        </select>
      </div>
    </fieldset>
    <p v-if="issue" class="error" role="alert">{{ issue }}</p>
    <div v-if="draft.state === 'uncertain'" class="review-note" role="status">
      <h2>提交结果待核对</h2>
      <p>请在我的工单中核对「{{ fields.title }}」和提交时间 {{ localTime(draft.attemptedAt) }}，打开详情确认描述。重复提交可能生成第二张工单。</p>
      <RouterLink :to="reviewLink">查看我的工单</RouterLink>
    </div>
    <div v-else class="composer-actions">
      <button type="button" class="primary" :disabled="draft.state === 'sending'" @click="submit">
        {{ draft.state === 'sending' ? '正在提交…' : '确认提交' }}
      </button>
    </div>
  </form>
</template>
