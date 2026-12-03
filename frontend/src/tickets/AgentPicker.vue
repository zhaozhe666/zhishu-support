<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError } from '../api'
import { authenticatedRequest } from '../auth'
import { assignTicket, getTickets, readError, type TicketDetail } from './tickets'

interface Agent { id: number; username: string; openTicketCount: number }
const props = defineProps<{ ticketId: number; disabled: boolean }>()
const emit = defineEmits<{
  cancel: []
  busy: [value: boolean]
  updated: [ticket: TicketDetail]
  unavailable: []
}>()
const agents = ref<Agent[]>([])
const selected = ref<number>()
const loading = ref(false)
const posting = ref(false)
const needsCheck = ref(false)
const loadError = ref('')
const notice = ref('')
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())
function signal() {
  return AbortSignal.any([controller.signal, AbortSignal.timeout(30_000)])
}

async function loadAgents() {
  selected.value = undefined
  agents.value = []
  loadError.value = ''
  loading.value = true
  try {
    agents.value = await (await authenticatedRequest('/users/assignable-agents', { signal: signal() })).json()
  } catch (error) {
    loadError.value = readError(error)
  } finally {
    loading.value = false
  }
}

async function checkTicket() {
  loading.value = true
  try {
    const ticket = await getTickets<TicketDetail>('/' + props.ticketId, signal())
    if (controller.signal.aborted) return
    needsCheck.value = false
    emit('busy', false)
    emit('updated', ticket)
    if (ticket.status === 'PENDING_ASSIGNMENT') {
      notice.value = '已核对，工单仍待分配，请重新选择客服。'
      await loadAgents()
    }
  } catch (error) {
    if (controller.signal.aborted) return
    if (error instanceof ApiError && error.status === 404) {
      needsCheck.value = false
      emit('busy', false)
      emit('unavailable')
    } else notice.value = '暂时无法核对工单归属，请重试。'
  } finally {
    loading.value = false
  }
}

async function submit() {
  if (!selected.value || props.disabled || loading.value || posting.value || needsCheck.value) return
  posting.value = true
  emit('busy', true)
  notice.value = ''
  try {
    const ticket = await assignTicket(props.ticketId, selected.value)
    if (!controller.signal.aborted) emit('updated', ticket)
  } catch (error) {
    if (controller.signal.aborted) return
    if (error instanceof ApiError && error.status === 400) {
      notice.value = error.message + '。请重新选择客服。'
      await loadAgents()
    } else if (error instanceof ApiError && error.status === 404) {
      emit('unavailable')
    } else if (error instanceof ApiError && error.status === 403) {
      notice.value = error.message
      selected.value = undefined
    } else {
      selected.value = undefined
      needsCheck.value = true
      notice.value = '正在核对工单的最新归属…'
      await checkTicket()
    }
  } finally {
    posting.value = false
    emit('busy', needsCheck.value)
  }
}
onMounted(loadAgents)
</script>

<template>
  <form class="agent-picker" @submit.prevent="submit">
    <p v-if="notice" role="status">{{ notice }}</p>
    <template v-if="needsCheck">
      <button type="button" class="secondary" :disabled="disabled || loading" @click="checkTicket">重新核对工单</button>
    </template>
    <template v-else>
      <p v-if="loading" role="status">正在读取客服名单…</p>
      <div v-else-if="loadError" role="alert">
        {{ loadError }} <button type="button" class="secondary" @click="loadAgents">重试</button>
      </div>
      <p v-else-if="!agents.length">暂无可指派客服</p>
      <fieldset v-else :disabled="disabled || posting">
        <legend>可指派客服</legend>
        <div class="agent-list">
          <label v-for="agent in agents" :key="agent.id">
            <input v-model="selected" type="radio" :name="'assignee-' + ticketId" :value="agent.id" />
            <span>{{ agent.username }}（ID {{ agent.id }}） · 未关闭 {{ agent.openTicketCount }} 单</span>
          </label>
        </div>
      </fieldset>
    </template>
    <div class="composer-actions">
      <button class="primary" :disabled="disabled || posting || loading || needsCheck || !selected">确认指派</button>
      <button type="button" class="secondary" :disabled="disabled || posting || needsCheck" @click="emit('cancel')">取消</button>
    </div>
  </form>
</template>

<style scoped>
.agent-picker { display: grid; gap: 12px; margin-top: 12px; }
.agent-picker p { margin: 0; }
fieldset { min-width: 0; margin: 0; padding: 0; border: 0; }
legend { font-weight: 600; margin-bottom: 8px; }
.agent-list { max-height: 11rem; overflow-y: auto; overscroll-behavior: contain; border: 1px solid var(--line); border-radius: 8px; }
.agent-list label { display: flex; align-items: center; gap: 8px; padding: 10px 12px; cursor: pointer; font-weight: normal; }
.agent-list label:focus-within { outline: 2px solid var(--accent); outline-offset: -2px; }
.agent-list input { width: auto; flex: none; margin: 0; accent-color: var(--accent); }
</style>
