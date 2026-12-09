<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import AssignAgentPanel from '@/components/AssignAgentPanel.vue'
import PageHeader from '@/components/PageHeader.vue'
import Pagination from '@/components/Pagination.vue'
import StateBlock from '@/components/StateBlock.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import { listTickets, type TicketDetail, type TicketPage, type TicketSummary } from '@/api/tickets'
import { session, type NavEntry } from '@/auth'
import { formRoute, newDraft, uncertainDrafts } from '@/composables/useTicketDrafts'
import { describeError } from '@/lib/errors'
import { notify } from '@/lib/feedback'
import { formatDateTime } from '@/lib/format'
import { TIMEOUT, withDeadline } from '@/lib/http'
import {
  ticketCategoryLabels, ticketPriorityLabels, ticketPriorityTones, ticketStatusLabels, ticketStatusTones,
} from '@/lib/labels'

const props = defineProps<{ entry: NavEntry }>()
const router = useRouter()
const owner = session.value
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

const page = ref<TicketPage>()
const loading = ref(false)
const issue = ref('')
const assigning = ref(false)
const editingId = ref<number>()
const pendingDrafts = computed(() => props.entry.role === 'CUSTOMER' ? uncertainDrafts() : [])
const busy = computed(() => loading.value || assigning.value)

function canAssign(ticket: TicketSummary): boolean {
  return props.entry.role === 'ADMIN' && ticket.status === 'PENDING_ASSIGNMENT' && ticket.assigneeId === null
}

async function load(number = page.value?.page ?? 1) {
  if (loading.value) return
  loading.value = true
  issue.value = ''
  try {
    const updated = await listTickets(number, 20, withDeadline(controller.signal, TIMEOUT.normal))
    if (controller.signal.aborted || session.value !== owner) return
    page.value = updated
    if (!updated.items.some(ticket => ticket.id === editingId.value && canAssign(ticket))) editingId.value = undefined
  } catch (error) {
    if (controller.signal.aborted || session.value !== owner) return
    page.value = undefined
    issue.value = describeError(error)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}

function applyAssignment(ticket: TicketSummary, updated: TicketDetail) {
  ticket.assigneeId = updated.assigneeId
  ticket.status = updated.status
  ticket.updatedAt = updated.updatedAt
  editingId.value = undefined
  assigning.value = false
  notify(`已指派给客服 #${updated.assigneeId}，工单进入待处理。`, 'success')
}

function reviewQuery() {
  const draft = pendingDrafts.value[0]
  return props.entry.role === 'CUSTOMER' && draft ? { review: String(draft.key) } : {}
}

function createTicket() {
  void router.push(formRoute(newDraft('/tickets')))
}

function resumeDraft(key: number) {
  void router.push(formRoute(key))
}

watch(() => props.entry.path, () => {
  page.value = undefined
  editingId.value = undefined
  void load(1)
})

onMounted(() => void load(1))
</script>

<template>
  <div class="tickets">
    <PageHeader :title="entry.title" :description="entry.description">
      <template #actions>
        <button v-if="entry.role === 'CUSTOMER'" type="button" class="btn btn--primary" @click="createTicket">
          新建工单
        </button>
        <button type="button" class="btn btn--secondary" :disabled="busy" @click="load()">刷新列表</button>
      </template>
    </PageHeader>

    <section v-for="draft in pendingDrafts" :key="draft.key" class="notice notice--warning" role="status">
      <div>
        <p class="notice__title">提交结果待核对</p>
        <p>「{{ draft.fields.title || '未填写标题' }}」 · 提交于 {{ formatDateTime(draft.attemptedAt) }}</p>
        <p>请在下方列表中打开相近时间的工单核对描述；重复提交可能生成第二张工单。</p>
      </div>
      <button type="button" class="btn btn--secondary" :disabled="!page || loading || !!issue"
        @click="resumeDraft(draft.key)">
        已核对未找到，返回表单
      </button>
    </section>

    <section class="panel">
      <div class="list-tools">
        <span v-if="page" class="muted">共 {{ page.total }} 张工单</span>
        <span v-else class="muted">工单列表</span>
      </div>

      <StateBlock v-if="issue" tone="error" message="工单列表读取失败。">
        <p>{{ issue }}</p>
        <button type="button" class="btn btn--secondary" :disabled="loading" @click="load()">重新读取</button>
      </StateBlock>
      <StateBlock v-else-if="loading && !page" tone="loading" message="正在读取工单…" />
      <StateBlock v-else-if="page && !page.items.length" tone="empty" title="暂无工单"
        :message="entry.role === 'CUSTOMER' ? '提交工单后可以在这里查看处理进度和客服的正式回复。' : '当前没有需要处理的工单。'" />
      <p v-else-if="loading" class="muted" role="status">正在刷新…</p>

      <ul v-if="page?.items.length" class="ticket-list">
        <li v-for="ticket in page.items" :key="ticket.id" class="ticket-row">
          <RouterLink class="ticket-row__link" :to="{ path: `${entry.path}/${ticket.id}`, query: reviewQuery() }">
            <span class="ticket-row__no">{{ ticket.ticketNo }}</span>
            <span class="ticket-row__title">{{ ticket.title }}</span>
            <span class="ticket-row__badges">
              <StatusBadge :label="ticketStatusLabels[ticket.status]" :tone="ticketStatusTones[ticket.status]" />
              <StatusBadge :label="`优先级：${ticketPriorityLabels[ticket.priority]}`"
                :tone="ticketPriorityTones[ticket.priority]" />
            </span>
            <span class="ticket-row__meta">
              {{ ticketCategoryLabels[ticket.category] ?? ticket.category }}
              <template v-if="ticket.categoryCustomName">（{{ ticket.categoryCustomName }}）</template>
              · 创建于 {{ formatDateTime(ticket.createdAt) }}
              <template v-if="entry.role !== 'CUSTOMER'">
                · {{ ticket.assigneeId === null ? '待分配' : `负责人：客服 #${ticket.assigneeId}` }}
              </template>
            </span>
          </RouterLink>
          <button v-if="canAssign(ticket) && editingId !== ticket.id" type="button" class="btn btn--secondary"
            :disabled="busy" @click="editingId = ticket.id">
            指派
          </button>
          <AssignAgentPanel v-if="canAssign(ticket) && editingId === ticket.id" :ticket-id="ticket.id"
            :disabled="loading" @busy="assigning = $event" @cancel="editingId = undefined"
            @updated="applyAssignment(ticket, $event)" @unavailable="load()" />
        </li>
      </ul>

      <Pagination v-if="page" :page="page.page" :size="page.size" :total="page.total" :disabled="busy"
        @change="load" />
    </section>
  </div>
</template>
