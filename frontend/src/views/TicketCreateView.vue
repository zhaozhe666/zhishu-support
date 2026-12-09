<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ApiError } from '@/api'
import { buildCreateTicketPayload, createTicket, validateTicketFields } from '@/api/tickets'
import { session } from '@/auth'
import { clearDraft, discardEditable, getDraft } from '@/composables/useTicketDrafts'
import { describeError, fieldErrors } from '@/lib/errors'
import { notify } from '@/lib/feedback'
import { formatDateTime } from '@/lib/format'
import { TIMEOUT, withDeadline } from '@/lib/http'
import { ticketCategories, ticketCategoryLabels, ticketPriorities, ticketPriorityLabels } from '@/lib/labels'

const route = useRoute()
const router = useRouter()
const draft = getDraft(Number(route.params.key))
const errors = ref<Record<string, string>>({})
const serverError = ref('')
const controller = new AbortController()

const sending = computed(() => draft?.state === 'sending')
const uncertain = computed(() => draft?.state === 'uncertain')

onMounted(() => {
  if (!draft) void router.replace('/tickets')
})

onBeforeRouteLeave(() => !session.value || !sending.value)

onBeforeUnmount(() => {
  controller.abort()
  // 只丢弃仍在编辑的草稿；结果待核对的草稿保留到用户核对完成。
  if (draft) discardEditable(draft.key)
})

async function submit() {
  if (!draft || draft.state !== 'editing') return
  const found = validateTicketFields(draft.fields)
  errors.value = found
  serverError.value = ''
  if (Object.keys(found).length) return
  const owner = session.value
  draft.state = 'sending'
  draft.attemptedAt = new Date().toISOString()
  try {
    const created = await createTicket(buildCreateTicketPayload(draft.fields), withDeadline(controller.signal, TIMEOUT.normal))
    if (session.value !== owner) return
    clearDraft(draft.key)
    notify(`工单 ${created.ticketNo} 已提交。`, 'success')
    await router.replace(`/tickets/${created.id}`)
  } catch (error) {
    if (session.value !== owner) return
    if (error instanceof ApiError && error.status >= 400 && error.status < 500 && error.status !== 408) {
      // 校验失败保留全部输入，并尽量把错误落到对应字段。
      draft.state = 'editing'
      const serverFields = fieldErrors(error)
      errors.value = serverFields
      serverError.value = describeError(error)
    } else {
      // 结果未知：不自动重试，交给用户核对，避免生成第二张工单。
      draft.state = 'uncertain'
    }
  }
}
</script>

<template>
  <div class="ticket-create">
    <div class="page-header">
      <div class="page-header__text">
        <h1 class="page-header__title">提交工单</h1>
        <p class="page-header__description">提交后由管理员指派客服处理，正式回复会出现在工单详情中。</p>
      </div>
      <div class="page-header__actions">
        <button v-if="draft" type="button" class="btn btn--secondary" :disabled="sending"
          @click="router.push(draft.origin)">
          返回
        </button>
      </div>
    </div>

    <form v-if="draft" class="panel form" novalidate @submit.prevent="submit">
      <fieldset class="form__fieldset" :disabled="draft.state !== 'editing'">
        <legend class="visually-hidden">工单信息</legend>

        <div class="field">
          <label for="ticket-product">产品</label>
          <input id="ticket-product" v-model="draft.fields.product" maxlength="100" required
            placeholder="例如：知枢智能服务" :aria-invalid="!!errors.product" aria-describedby="product-issue" />
          <p v-if="errors.product" id="product-issue" class="field__error" role="alert">{{ errors.product }}</p>
        </div>

        <div class="field">
          <label for="ticket-category">问题分类</label>
          <select id="ticket-category" v-model="draft.fields.category" required :aria-invalid="!!errors.category"
            aria-describedby="category-issue">
            <option value="" disabled>请选择分类</option>
            <option v-for="code in ticketCategories" :key="code" :value="code">{{ ticketCategoryLabels[code] }}</option>
          </select>
          <p v-if="errors.category" id="category-issue" class="field__error" role="alert">{{ errors.category }}</p>
        </div>

        <div v-if="draft.fields.category === 'OTHER'" class="field">
          <label for="ticket-custom-name">自定义分类名称</label>
          <input id="ticket-custom-name" v-model="draft.fields.categoryCustomName" maxlength="100" required
            :aria-invalid="!!errors.categoryCustomName" aria-describedby="custom-name-issue" />
          <p v-if="errors.categoryCustomName" id="custom-name-issue" class="field__error" role="alert">
            {{ errors.categoryCustomName }}
          </p>
        </div>

        <div class="field">
          <label for="ticket-title">标题</label>
          <input id="ticket-title" v-model="draft.fields.title" maxlength="200" required
            :aria-invalid="!!errors.title" aria-describedby="title-issue" />
          <p v-if="errors.title" id="title-issue" class="field__error" role="alert">{{ errors.title }}</p>
        </div>

        <div class="field">
          <label for="ticket-description">问题描述</label>
          <textarea id="ticket-description" v-model="draft.fields.description" rows="6" maxlength="10000" required
            :aria-invalid="!!errors.description" aria-describedby="description-issue" />
          <p class="field__hint muted">请尽量写明复现步骤、报错提示和发生时间，便于客服定位。</p>
          <p v-if="errors.description" id="description-issue" class="field__error" role="alert">{{ errors.description }}</p>
        </div>

        <div class="field">
          <label for="ticket-priority">优先级</label>
          <select id="ticket-priority" v-model="draft.fields.priority" required>
            <option v-for="code in ticketPriorities" :key="code" :value="code">{{ ticketPriorityLabels[code] }}</option>
          </select>
        </div>
      </fieldset>

      <p v-if="serverError" class="notice notice--error" role="alert">{{ serverError }}</p>

      <div v-if="uncertain" class="notice notice--warning" role="status">
        <div>
          <p class="notice__title">提交结果待核对</p>
          <p>本次提交于 {{ formatDateTime(draft.attemptedAt) }}，网络或服务异常导致没有收到回执。</p>
          <p>请先到「我的工单」核对是否已经生成工单；重复提交可能生成第二张工单。</p>
        </div>
        <RouterLink class="btn btn--secondary" :to="{ path: '/tickets', query: { review: String(draft.key) } }">
          查看我的工单
        </RouterLink>
      </div>

      <div v-else class="form-actions">
        <button type="submit" class="btn btn--primary" :disabled="sending">
          {{ sending ? '正在提交…' : '确认提交' }}
        </button>
      </div>
    </form>

    <p v-else class="muted" role="status">正在返回工单列表…</p>
  </div>
</template>
