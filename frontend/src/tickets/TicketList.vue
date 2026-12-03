<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { TicketEntry } from '../auth'
import AgentPicker from './AgentPicker.vue'
import { drafts, formRoute, newDraft } from './drafts'
import { getTickets, localTime, readError, statuses, type TicketPage, type TicketSummary } from './tickets'

const route = useRoute()
const router = useRouter()
const props = defineProps<{ entry: TicketEntry }>()
const pending = computed(() => props.entry.role === 'CUSTOMER'
  ? [...drafts.values()].filter(draft => draft.state === 'uncertain') : [])
const focusKey = computed(() => Number(route.query.review) || pending.value[0]?.key)
const page = ref<TicketPage>()
const loading = ref(false)
const issue = ref('')
const currentPage = ref(1)
const editingId = ref<number>()
const assigning = ref(false)
const busy = computed(() => assigning.value || loading.value)
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

async function load(number = props.entry.role === 'ADMIN' ? currentPage.value : 1) {
  if (loading.value) return
  loading.value = true
  issue.value = ''
  try {
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(30_000)])
    const updated = await getTickets<TicketPage>(`?page=${number}&size=20`, signal)
    page.value = updated
    currentPage.value = updated.page
    if (!updated.items.some(ticket => ticket.id === editingId.value && canAssign(ticket))) editingId.value = undefined
  } catch (error) {
    page.value = undefined
    issue.value = readError(error)
  } finally {
    loading.value = false
  }
}

function canAssign(ticket: TicketSummary) {
  return props.entry.role === 'ADMIN' && ticket.status === 'PENDING_ASSIGNMENT' && ticket.assigneeId === null
}

function applyAssignment(ticket: TicketSummary, updated: TicketSummary) {
  ticket.assigneeId = updated.assigneeId
  ticket.status = updated.status
  if (!canAssign(ticket)) editingId.value = undefined
  assigning.value = false
}

function resume(key: number) {
  const draft = drafts.get(key)
  if (!page.value || loading.value || issue.value || draft?.state !== 'uncertain') return
  draft.state = 'editing'
  void router.push(formRoute(key))
}
onMounted(() => load())
</script>

<template>
  <div class="page-heading">
    <h1>{{ entry.title }}</h1>
    <button v-if="entry.role === 'CUSTOMER'" class="primary" @click="router.push(formRoute(newDraft('/tickets')))">新建工单</button>
  </div>
  <section v-for="draft in pending" :key="draft.key" class="review-note">
    <h2>提交结果待核对</h2>
    <p>「{{ draft.fields.title }}」 · {{ localTime(draft.attemptedAt) }}</p>
    <p>打开相近时间的工单核对描述。暂未找到时可以刷新列表。</p>
    <button class="secondary" :disabled="!page || loading || !!issue" @click="resume(draft.key)">已核对未找到，返回表单</button>
  </section>
  <section class="panel">
    <div class="list-tools">
      <span v-if="page">共 {{ page.total }} 张工单</span>
      <button class="secondary" :disabled="busy" @click="load()">刷新列表</button>
    </div>
    <p v-if="issue" role="alert" class="error">{{ issue }}</p>
    <p v-else-if="loading" role="status">正在读取工单…</p>
    <p v-else-if="page && !page.items.length">暂无工单</p>
    <ul v-if="page?.items.length" class="ticket-list">
      <li v-for="ticket in page.items" :key="ticket.id">
        <div class="ticket-row">
          <RouterLink :to="{ path: entry.path + '/' + ticket.id, query: focusKey && entry.role === 'CUSTOMER' ? { review: focusKey } : {} }">
            <strong>{{ ticket.title }}</strong>
            <span class="status">{{ statuses[ticket.status] }}</span>
            <small>
              {{ ticket.ticketNo }} · {{ localTime(ticket.createdAt) }}
              <template v-if="entry.role === 'ADMIN' && ticket.assigneeId != null"> · 负责人：客服 ID {{ ticket.assigneeId }}</template>
            </small>
          </RouterLink>
          <button v-if="canAssign(ticket) && editingId !== ticket.id" type="button" class="secondary"
            :disabled="busy" @click="editingId = ticket.id">指派</button>
        </div>
        <AgentPicker v-if="canAssign(ticket) && editingId === ticket.id" :ticket-id="ticket.id" :disabled="loading"
          @busy="assigning = $event" @cancel="editingId = undefined" @updated="applyAssignment(ticket, $event)"
          @unavailable="load()" />
      </li>
    </ul>
    <div v-if="page && page.total > page.size" class="list-tools pagination">
      <button class="secondary" :disabled="busy || page.page === 1" @click="load(page.page - 1)">上一页</button>
      <span>第 {{ page.page }} 页</span>
      <button class="secondary" :disabled="busy || page.page * page.size >= page.total" @click="load(page.page + 1)">下一页</button>
    </div>
  </section>
</template>

<style scoped>
.ticket-row { display: flex; align-items: center; gap: 16px; }
.ticket-row a { min-width: 0; flex: 1; }
</style>
