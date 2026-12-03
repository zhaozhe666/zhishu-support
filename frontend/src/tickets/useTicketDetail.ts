import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { ApiError } from '../api'
import { authenticatedRequest, session, type TicketEntry } from '../auth'
import { getTickets, readError, type GeneratedSuggestion, type TicketDetail, type TicketMessage } from './tickets'

type Action = 'start' | 'messages' | 'confirm'

export function useTicketDetail(id: string, entry: TicketEntry) {
  const detail = ref<TicketDetail>()
  const messages = ref<TicketMessage[]>([])
  const issue = ref('')
  const messageIssue = ref('')
  const notice = ref('')
  const loading = ref(false)
  const posting = ref(false)
  const content = ref('')
  const source = ref<{ id: number; previousText: string }>()
  const uncertain = ref<{ lastId: number; sender: 'AGENT' | 'CUSTOMER'; text: string }>()
  const controller = new AbortController()
  const owner = session.value!
  function hasRole(role: TicketEntry['role']) {
    return session.value === owner && entry.role === role && owner.user.roles.includes(role)
  }
  const assigned = computed(() => hasRole('AGENT') && detail.value?.assigneeId === owner.user.id)
  const creator = computed(() => hasRole('CUSTOMER') && detail.value?.customerId === owner.user.id)
  const canAssign = computed(() => hasRole('ADMIN') && detail.value?.status === 'PENDING_ASSIGNMENT'
    && detail.value.assigneeId === null)
  const canStart = computed(() => assigned.value && detail.value?.status === 'PENDING')
  const canConfirm = computed(() => creator.value && detail.value?.status === 'WAITING_CUSTOMER')
  const canReply = computed(() => assigned.value && detail.value?.status === 'IN_PROGRESS')
  const busy = computed(() => loading.value || posting.value)

  function useSuggestion(draft: GeneratedSuggestion) {
    if (busy.value || !canReply.value || draft.ticketId !== detail.value?.id) return
    source.value = { id: draft.id, previousText: source.value?.previousText ?? content.value }
    content.value = draft.content.replace(/^\s*(?:【\s*回复草稿\s*】\s*[:：]?|回复草稿[ \t]*(?:[:：]|\r?\n))\s*/, '')
  }

  function discardSuggestion() {
    if (!source.value) return
    content.value = source.value.previousText
    source.value = undefined
  }

  watch(detail, current => {
    if (current && !canReply.value && source.value) {
      source.value = undefined
      content.value = ''
    }
  })

  onBeforeUnmount(() => controller.abort())
  onBeforeRouteLeave(() => !session.value || !posting.value)

  function unavailable() {
    detail.value = undefined
    source.value = undefined
    messages.value = []
    content.value = ''
    uncertain.value = undefined
    notice.value = ''
    messageIssue.value = ''
    issue.value = '工单不存在或当前账号不可见。'
  }

  async function load() {
    if (loading.value) return
    loading.value = true
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(30_000)])
    try {
      const [ticket, thread] = await Promise.allSettled([
        getTickets<TicketDetail>('/' + id, signal), getTickets<TicketMessage[]>('/' + id + '/messages', signal),
      ])
      if ([ticket, thread].some(r => r.status === 'rejected' && r.reason instanceof ApiError && r.reason.status === 404)) {
        unavailable()
        return
      }
      detail.value = ticket.status === 'fulfilled' ? ticket.value : undefined
      issue.value = ticket.status === 'rejected' ? readError(ticket.reason) : ''
      messages.value = thread.status === 'fulfilled' ? thread.value : []
      messageIssue.value = thread.status === 'rejected' ? readError(thread.reason) : ''
      const pending = uncertain.value
      if (detail.value && pending && messages.value.some(m => m.id > pending.lastId && m.senderId === owner.user.id
        && m.senderType === pending.sender && m.content === pending.text)) {
        source.value = undefined
        content.value = ''
        uncertain.value = undefined
        notice.value = '已在正式消息中找到本次正文，请核对下方消息与工单状态。'
      }
    } finally {
      loading.value = false
    }
  }

  async function act(action: Action) {
    if (busy.value || !detail.value || uncertain.value) return
    const allowed = { start: canStart.value, confirm: canConfirm.value,
      messages: (canReply.value || canConfirm.value) && !messageIssue.value && !!content.value.trim() }
    if (!allowed[action]) return
    posting.value = true
    notice.value = ''
    try {
      const response = await authenticatedRequest('/tickets/' + id + '/' + action, {
        method: 'POST', body: action === 'messages' ? JSON.stringify({
          content: content.value, suggestionId: canReply.value ? source.value?.id : undefined,
        }) : undefined,
        signal: AbortSignal.timeout(30_000),
      })
      const receipt = await response.json()
      if (action === 'messages') {
        if (response.status !== 201 || !receipt.id || receipt.senderId !== owner.user.id || receipt.content !== content.value) {
          throw new Error('消息回执异常')
        }
        source.value = undefined
        content.value = ''
      } else if (response.status !== 200 || String(receipt.id) !== id) {
        throw new Error('工单回执异常')
      }
    } catch (error) {
      if (session.value !== owner) return
      if (error instanceof ApiError && error.status === 404) {
        unavailable()
        return
      }
      if (error instanceof ApiError && error.status === 409) {
        notice.value = '工单状态已变更，请核对最新状态。'
      } else if (error instanceof ApiError && error.status < 500 && error.status !== 408) {
        notice.value = error.message
        return
      } else if (action === 'messages') {
        uncertain.value = { lastId: messages.value.at(-1)?.id ?? 0,
          sender: canReply.value ? 'AGENT' : 'CUSTOMER', text: content.value }
        notice.value = '发送结果待核对，请检查正式消息和工单状态。'
      } else {
        notice.value = '操作结果待核对，请查看最新工单状态。'
      }
    } finally {
      posting.value = false
    }
    await load()
  }

  function resumeEditing() {
    if (!detail.value || busy.value || issue.value || messageIssue.value) return
    uncertain.value = undefined
    notice.value = ''
  }
  onMounted(load)
  return { detail, messages, issue, messageIssue, notice, busy, loading, posting, content, uncertain,
    canAssign, canStart, canConfirm, canReply, load, act, resumeEditing, unavailable,
    source, useSuggestion, discardSuggestion }
}
