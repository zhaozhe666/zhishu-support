<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError } from '@/api'
import { assignTicket, getTicket, type TicketDetail } from '@/api/tickets'
import { listAssignableAgents, type AssignableAgent } from '@/api/users'
import { confirmDialog } from '@/lib/feedback'
import { describeError, isUncertainOutcome } from '@/lib/errors'
import { TIMEOUT, withDeadline } from '@/lib/http'

const props = defineProps<{ ticketId: number; disabled?: boolean }>()
const emit = defineEmits<{
  cancel: []
  busy: [value: boolean]
  updated: [ticket: TicketDetail]
  unavailable: []
}>()

const controller = new AbortController()
const agents = ref<AssignableAgent[]>([])
const selected = ref<number>()
const loading = ref(false)
const posting = ref(false)
const needsCheck = ref(false)
const loadError = ref('')
const notice = ref('')

onBeforeUnmount(() => controller.abort())

function signal() {
  return withDeadline(controller.signal, TIMEOUT.normal)
}

async function loadAgents() {
  selected.value = undefined
  agents.value = []
  loadError.value = ''
  loading.value = true
  try {
    agents.value = await listAssignableAgents(signal())
  } catch (error) {
    if (controller.signal.aborted) return
    loadError.value = describeError(error)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}

async function checkTicket() {
  loading.value = true
  try {
    const ticket = await getTicket(props.ticketId, signal())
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
    } else {
      notice.value = '暂时无法核对工单归属，请重试。'
    }
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}

async function submit() {
  const assigneeId = selected.value
  if (!assigneeId || props.disabled || loading.value || posting.value || needsCheck.value) return
  const agent = agents.value.find(item => item.id === assigneeId)
  const confirmed = await confirmDialog({
    title: '确认指派',
    message: `将工单指派给「${agent?.username ?? `客服 #${assigneeId}`}」？指派后工单进入待处理状态。`,
    confirmLabel: '确认指派',
  })
  if (!confirmed || controller.signal.aborted) return
  posting.value = true
  emit('busy', true)
  notice.value = ''
  try {
    const ticket = await assignTicket(props.ticketId, assigneeId, signal())
    if (!controller.signal.aborted) emit('updated', ticket)
  } catch (error) {
    if (controller.signal.aborted) return
    if (error instanceof ApiError && error.status === 400) {
      notice.value = `${describeError(error)} 请重新选择客服。`
      await loadAgents()
    } else if (error instanceof ApiError && error.status === 404) {
      emit('unavailable')
    } else if (error instanceof ApiError && error.status === 403) {
      notice.value = describeError(error)
      selected.value = undefined
    } else if (error instanceof ApiError && error.status === 409) {
      notice.value = `${describeError(error)} 正在核对最新归属…`
      selected.value = undefined
      needsCheck.value = true
      await checkTicket()
    } else if (isUncertainOutcome(error)) {
      selected.value = undefined
      needsCheck.value = true
      notice.value = '指派结果待核对：正在读取工单的最新归属…'
      await checkTicket()
    } else {
      notice.value = describeError(error)
    }
  } finally {
    if (!controller.signal.aborted) posting.value = false
    emit('busy', needsCheck.value)
  }
}

onMounted(loadAgents)
</script>

<template>
  <form class="assign-panel" @submit.prevent="submit">
    <p v-if="notice" class="notice notice--warning" role="status">{{ notice }}</p>
    <template v-if="needsCheck">
      <button type="button" class="btn btn--secondary" :disabled="disabled || loading" @click="checkTicket">
        重新核对工单
      </button>
    </template>
    <template v-else>
      <p v-if="loading" class="muted" role="status">正在读取客服名单…</p>
      <div v-else-if="loadError" class="notice notice--error" role="alert">
        <span>{{ loadError }}</span>
        <button type="button" class="btn btn--secondary" @click="loadAgents">重试</button>
      </div>
      <p v-else-if="!agents.length" class="muted">暂无可指派的启用客服。</p>
      <fieldset v-else class="assign-panel__list" :disabled="disabled || posting">
        <legend class="assign-panel__legend">可指派客服（按未关闭工单数升序）</legend>
        <label v-for="agent in agents" :key="agent.id" class="assign-panel__agent">
          <input v-model="selected" type="radio" :name="`assignee-${ticketId}`" :value="agent.id" />
          <span class="assign-panel__name">{{ agent.username }}</span>
          <span class="assign-panel__meta">ID {{ agent.id }} · 未关闭 {{ agent.openTicketCount }} 单</span>
        </label>
      </fieldset>
    </template>
    <div class="form-actions">
      <button type="submit" class="btn btn--primary"
        :disabled="disabled || posting || loading || needsCheck || !selected">
        {{ posting ? '正在指派…' : '确认指派' }}
      </button>
      <button type="button" class="btn btn--secondary" :disabled="disabled || posting || needsCheck"
        @click="emit('cancel')">
        取消
      </button>
    </div>
  </form>
</template>
