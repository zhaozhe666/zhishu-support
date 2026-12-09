import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ApiError } from '@/api'
import { refreshCurrentUser, session } from '@/auth'
import {
  closeTicket, confirmTicket, generateSuggestion, getTicket, listSuggestions, listTicketHistory,
  listTicketMessages, recordSuggestionFeedback, reopenTicket, sameMessageContent, sendTicketMessage, startTicket,
  stripDraftMarker, validateMessageContent,
  type Suggestion, type TicketDetail, type TicketHistoryEntry, type TicketMessage,
} from '@/api/tickets'
import { describeError, isUncertainOutcome } from '@/lib/errors'
import { TIMEOUT, withDeadline } from '@/lib/http'
import type { TicketStatus } from '@/lib/labels'
import { hasRole } from '@/lib/roles'

export type TicketAction = 'start' | 'confirm' | 'close' | 'reopen' | 'messages'

export interface UncertainState {
  action: TicketAction
  /** 发送类动作的正文；用于在正式消息中核对是否已经送达。 */
  text?: string
  lastMessageId: number
  senderType?: 'AGENT' | 'CUSTOMER'
  /** 无正文的状态动作，刷新后状态与预期一致即可确认。 */
  expectedStatus?: TicketStatus
  attemptedAt: string
}

export type NoticeTone = 'success' | 'info' | 'warning' | 'error'

export function useTicketDetail(id: string) {
  const owner = session.value!
  const controller = new AbortController()
  const detail = ref<TicketDetail>()
  const messages = ref<TicketMessage[]>([])
  const history = ref<TicketHistoryEntry[]>([])
  const suggestions = ref<Suggestion[]>([])
  const suggestionTotal = ref(0)
  const issue = ref('')
  const messageIssue = ref('')
  const historyIssue = ref('')
  const suggestionIssue = ref('')
  const suggestionHint = ref('')
  const notice = ref('')
  const noticeTone = ref<NoticeTone>('info')
  const loading = ref(false)
  const posting = ref<TicketAction | null>(null)
  const assigning = ref(false)
  const generating = ref(false)
  const content = ref('')
  const source = ref<{ id: number; previousText: string }>()
  const preview = ref<Suggestion>()
  const uncertain = ref<UncertainState>()

  const roles = () => (session.value === owner ? owner.user.roles : [])
  const isAdmin = computed(() => hasRole(roles(), 'ADMIN'))
  const isAgent = computed(() => hasRole(roles(), 'AGENT'))
  const isCustomer = computed(() => hasRole(roles(), 'CUSTOMER'))
  const assigned = computed(() => isAgent.value && detail.value?.assigneeId === owner.user.id)
  const creator = computed(() => isCustomer.value && detail.value?.customerId === owner.user.id)
  const status = computed(() => detail.value?.status)
  const canAssign = computed(() => isAdmin.value && status.value === 'PENDING_ASSIGNMENT' && detail.value?.assigneeId === null)
  const canStart = computed(() => assigned.value && status.value === 'PENDING')
  const canReply = computed(() => assigned.value && status.value === 'IN_PROGRESS')
  const canSupplement = computed(() => creator.value && status.value === 'WAITING_CUSTOMER')
  const canConfirm = computed(() => creator.value && status.value === 'WAITING_CUSTOMER')
  const canReopen = computed(() => creator.value && status.value === 'RESOLVED')
  const canClose = computed(() => (assigned.value || isAdmin.value) && status.value === 'RESOLVED')
  const busy = computed(() => loading.value || posting.value !== null || generating.value || assigning.value)
  const usedSuggestionIds = computed(() => new Set(messages.value
    .map(message => message.suggestionId).filter((value): value is number => typeof value === 'number')))
  const contentIssue = computed(() => content.value ? validateMessageContent(content.value) : '')

  watch(detail, current => {
    if (current && !canReply.value && source.value) {
      source.value = undefined
    }
  })

  onBeforeUnmount(() => controller.abort())

  function setNotice(message: string, tone: NoticeTone = 'info') {
    notice.value = message
    noticeTone.value = tone
  }

  function unavailable() {
    detail.value = undefined
    messages.value = []
    history.value = []
    suggestions.value = []
    suggestionTotal.value = 0
    source.value = undefined
    preview.value = undefined
    content.value = ''
    uncertain.value = undefined
    messageIssue.value = ''
    historyIssue.value = ''
    suggestionIssue.value = ''
    suggestionHint.value = ''
    notice.value = ''
    issue.value = '工单不存在或当前账号不可见。'
  }

  function resolveUncertain() {
    const pending = uncertain.value
    if (!pending || !detail.value) return
    const confirmed = pending.text
      ? messages.value.some(message => message.id > pending.lastMessageId && message.senderId === owner.user.id
        && message.senderType === pending.senderType && sameMessageContent(message.content, pending.text!))
      : pending.expectedStatus !== undefined && detail.value.status === pending.expectedStatus
    if (!confirmed) return
    uncertain.value = undefined
    if (pending.text) {
      content.value = ''
      source.value = undefined
      setNotice('已在正式消息中找到本次内容，发送成功。', 'success')
    } else {
      setNotice('已核对工单状态，操作已生效。', 'success')
    }
  }

  async function loadSuggestions() {
    if (!assigned.value) {
      suggestions.value = []
      suggestionTotal.value = 0
      return
    }
    try {
      const page = await listSuggestions(id, 1, 20, withDeadline(controller.signal, TIMEOUT.normal))
      if (controller.signal.aborted) return
      suggestions.value = page.items
      suggestionTotal.value = page.total
      suggestionIssue.value = ''
    } catch (error) {
      if (controller.signal.aborted) return
      suggestionIssue.value = describeError(error)
    }
  }

  async function load() {
    if (loading.value) return
    loading.value = true
    const signal = withDeadline(controller.signal, TIMEOUT.normal)
    try {
      const [ticket, thread, timeline] = await Promise.allSettled([
        getTicket(id, signal), listTicketMessages(id, signal), listTicketHistory(id, signal),
      ])
      if (controller.signal.aborted || session.value !== owner) return
      const notFound = [ticket, thread].some(result => result.status === 'rejected'
        && result.reason instanceof ApiError && result.reason.status === 404)
      if (notFound) {
        unavailable()
        return
      }
      detail.value = ticket.status === 'fulfilled' ? ticket.value : undefined
      issue.value = ticket.status === 'rejected' ? describeError(ticket.reason) : ''
      messages.value = thread.status === 'fulfilled' ? thread.value : []
      messageIssue.value = thread.status === 'rejected' ? describeError(thread.reason) : ''
      history.value = timeline.status === 'fulfilled' ? timeline.value : []
      historyIssue.value = timeline.status === 'rejected' ? describeError(timeline.reason) : ''
      resolveUncertain()
      await loadSuggestions()
    } finally {
      if (!controller.signal.aborted) loading.value = false
    }
  }

  function allowed(action: TicketAction): boolean {
    if (!detail.value || uncertain.value || busy.value) return false
    switch (action) {
      case 'start': return canStart.value
      case 'confirm': return canConfirm.value
      case 'close': return canClose.value
      case 'reopen': return canReopen.value
      case 'messages': return (canReply.value || canSupplement.value) && !messageIssue.value && !contentIssue.value
      default: return false
    }
  }

  async function act(action: TicketAction) {
    if (!allowed(action)) return
    const text = content.value
    const reply = action === 'messages' && canReply.value
    const suggestionId = reply ? source.value?.id : undefined
    const senderType = reply ? 'AGENT' : 'CUSTOMER'
    const lastMessageId = messages.value.at(-1)?.id ?? 0
    const expectedStatus: TicketStatus | undefined = action === 'start' ? 'IN_PROGRESS'
      : action === 'confirm' ? 'RESOLVED'
        : action === 'close' ? 'CLOSED'
          : action === 'reopen' ? 'IN_PROGRESS'
            : reply ? 'WAITING_CUSTOMER' : 'IN_PROGRESS'
    posting.value = action
    setNotice('')
    try {
      const signal = withDeadline(controller.signal, TIMEOUT.normal)
      if (action === 'start') await startTicket(id, signal)
      else if (action === 'confirm') await confirmTicket(id, signal)
      else if (action === 'close') await closeTicket(id, signal)
      else if (action === 'reopen') await reopenTicket(id, text, signal)
      else {
        const receipt = await sendTicketMessage(id, text, suggestionId, signal)
        if (receipt.senderId !== owner.user.id) throw new Error('消息回执异常')
      }
      if (controller.signal.aborted || session.value !== owner) return
      if (action === 'messages' || action === 'reopen') {
        content.value = ''
        source.value = undefined
      }
      setNotice(action === 'start' ? '已开始处理这张工单。'
        : action === 'confirm' ? '已确认解决。'
          : action === 'close' ? '工单已关闭。'
            : action === 'reopen' ? '工单已重新打开，说明已保存为客户消息。'
              : reply ? '回复已发送，等待客户确认。' : '补充说明已发送，工单回到处理中。', 'success')
    } catch (error) {
      if (controller.signal.aborted || session.value !== owner) return
      if (error instanceof ApiError && error.status === 404) {
        unavailable()
        return
      }
      if (error instanceof ApiError && error.status === 403) {
        setNotice(describeError(error), 'error')
        await refreshCurrentUser()
      } else if (error instanceof ApiError && error.status === 409) {
        setNotice(`${describeError(error)} 已刷新为最新状态。`, 'warning')
      } else if (error instanceof ApiError && error.status < 500 && error.status !== 408) {
        setNotice(describeError(error), 'error')
        return
      } else if (isUncertainOutcome(error)) {
        uncertain.value = {
          action, text: action === 'messages' || action === 'reopen' ? text : undefined,
          lastMessageId, senderType: action === 'messages' || action === 'reopen' ? senderType : undefined,
          expectedStatus, attemptedAt: new Date().toISOString(),
        }
        setNotice('操作结果待核对：请刷新状态和消息确认是否已生效。', 'warning')
      } else {
        setNotice(describeError(error), 'error')
        return
      }
    } finally {
      if (!controller.signal.aborted) posting.value = null
    }
    await load()
  }

  function resumeEditing() {
    if (!detail.value || busy.value || issue.value || messageIssue.value) return
    uncertain.value = undefined
    setNotice('')
  }

  async function generate() {
    if (generating.value || !canReply.value) return
    generating.value = true
    suggestionHint.value = ''
    suggestionIssue.value = ''
    preview.value = undefined
    try {
      const suggestion = await generateSuggestion(id, withDeadline(controller.signal, TIMEOUT.suggestion))
      if (controller.signal.aborted || session.value !== owner) return
      preview.value = suggestion
      suggestionHint.value = suggestion.result === 'NO_MATCH'
        ? '未找到与这张工单匹配的资料，可继续手写回复。' : ''
      await loadSuggestions()
    } catch (error) {
      if (controller.signal.aborted || session.value !== owner) return
      if (error instanceof ApiError && [403, 404, 409].includes(error.status)) {
        suggestionIssue.value = describeError(error)
        await load()
      } else {
        suggestionIssue.value = '建议服务暂不可用，可继续手写回复，或稍后重新生成。'
      }
    } finally {
      if (!controller.signal.aborted) generating.value = false
    }
  }

  function useSuggestion(suggestion: Suggestion) {
    if (busy.value || !canReply.value || suggestion.ticketId !== detail.value?.id) return
    if (suggestion.result !== 'GENERATED' || !suggestion.content) return
    if (suggestion.feedback) {
      suggestionIssue.value = '该建议已有反馈记录，不能再用于正式回复。'
      return
    }
    if (usedSuggestionIds.value.has(suggestion.id)) {
      suggestionIssue.value = '该建议已用于正式回复。'
      return
    }
    suggestionIssue.value = ''
    source.value = { id: suggestion.id, previousText: source.value?.previousText ?? content.value }
    content.value = stripDraftMarker(suggestion.content)
    preview.value = suggestion
  }

  function unlinkSuggestion() {
    source.value = undefined
  }

  async function discardSuggestion() {
    const linked = source.value
    if (!linked || busy.value) return
    generating.value = true
    suggestionIssue.value = ''
    try {
      await recordSuggestionFeedback(linked.id, 'DISCARDED', withDeadline(controller.signal, TIMEOUT.normal))
      if (controller.signal.aborted || session.value !== owner) return
      content.value = linked.previousText
      source.value = undefined
      if (preview.value?.id === linked.id) preview.value = undefined
      setNotice('已放弃该建议，编辑器已恢复为原文。', 'info')
      await loadSuggestions()
    } catch (error) {
      if (controller.signal.aborted || session.value !== owner) return
      if (error instanceof ApiError && error.status === 409) {
        suggestionIssue.value = `${describeError(error)} 请刷新建议历史后确认。`
        await loadSuggestions()
      } else if (isUncertainOutcome(error)) {
        suggestionIssue.value = '反馈结果待核对：请刷新建议历史确认是否已记录。'
        await loadSuggestions()
      } else {
        suggestionIssue.value = describeError(error)
      }
    } finally {
      if (!controller.signal.aborted) generating.value = false
    }
  }

  function applyAssigned(ticket: TicketDetail) {
    detail.value = ticket
    setNotice('已指派客服，工单进入待处理。', 'success')
    void load()
  }

  function setAssigning(value: boolean) {
    assigning.value = value
  }

  return {
    detail, messages, history, suggestions, suggestionTotal, issue, messageIssue, historyIssue,
    suggestionIssue, suggestionHint, notice, noticeTone, loading, posting, generating, content, contentIssue,
    source, preview, uncertain, busy,
    assigned, canAssign, canStart, canReply, canSupplement, canConfirm,
    canReopen, canClose, usedSuggestionIds,
    load, act, resumeEditing, unavailable, generate, useSuggestion, unlinkSuggestion, discardSuggestion,
    applyAssigned, setAssigning, setNotice,
  }
}
