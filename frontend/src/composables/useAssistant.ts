import { computed, onBeforeUnmount, ref } from 'vue'
import { ApiError } from '@/api'
import { session } from '@/auth'
import {
  DEFAULT_MAX_QUESTION_LENGTH, describeQuestionIssue, endConversation, sendAssistantMessage,
  type AssistantReply,
} from '@/api/assistant'
import { describeError, isUncertainOutcome, retryAfterSeconds } from '@/lib/errors'

export interface AssistantTurn {
  number: number
  question: string
  reply?: AssistantReply
  error?: string
  /** 发送结果可能已在服务端生效，需要用户明确选择是否重发。 */
  uncertain?: boolean
}

export function useAssistant() {
  const owner = session.value!
  const turns = ref<AssistantTurn[]>([])
  const draft = ref('')
  const conversationId = ref('')
  const busy = ref<'sending' | 'ending' | null>(null)
  const expired = ref(false)
  const endError = ref('')
  const inputIssue = ref('')
  const waitSeconds = ref(0)
  let timer: ReturnType<typeof setInterval> | undefined

  const questionLength = computed(() => draft.value.length)
  const lengthWarning = computed(() => questionLength.value > DEFAULT_MAX_QUESTION_LENGTH
    ? `已输入 ${questionLength.value} 字，超过默认上限 ${DEFAULT_MAX_QUESTION_LENGTH} 字，服务端可能拒绝。` : '')

  function startCountdown(seconds: number) {
    clearInterval(timer)
    const until = Date.now() + seconds * 1000
    const tick = () => {
      waitSeconds.value = Math.max(0, Math.ceil((until - Date.now()) / 1000))
      if (!waitSeconds.value) clearInterval(timer)
    }
    timer = setInterval(tick, 500)
    tick()
  }

  function explain(error: unknown): { message: string; uncertain: boolean } {
    if (error instanceof ApiError) {
      if (error.status === 404) {
        expired.value = true
        return { message: '会话已失效，请重新开始；您输入的内容已保留。', uncertain: false }
      }
      if (error.status === 429) {
        const seconds = retryAfterSeconds(error)
        if (seconds) startCountdown(seconds)
        return { message: '提问次数已达上限，请稍后重试。', uncertain: false }
      }
      if (error.status === 409) return { message: '上一条消息仍在处理，请稍后重试。', uncertain: false }
      if (error.status === 400) return { message: describeError(error), uncertain: false }
      if (error.status === 403) return { message: '当前账号无权使用在线客服。', uncertain: false }
    }
    return { message: describeError(error), uncertain: isUncertainOutcome(error) }
  }

  async function send(turn?: AssistantTurn) {
    if (busy.value || waitSeconds.value > 0) return
    const question = turn ? turn.question : draft.value
    const issue = describeQuestionIssue(question)
    inputIssue.value = issue
    if (issue || expired.value) return
    busy.value = 'sending'
    endError.value = ''
    const previous = turns.value.at(-1)
    const reuse = turn ?? (previous?.error && previous.question === question ? previous : undefined)
    const target: AssistantTurn = reuse ?? { number: turns.value.length + 1, question }
    if (!reuse) turns.value.push(target)
    target.error = undefined
    target.uncertain = false
    target.reply = undefined
    try {
      const reply = await sendAssistantMessage(question, conversationId.value || null)
      if (owner !== session.value) return
      conversationId.value = reply.conversationId
      target.reply = reply
      if (!reuse) draft.value = ''
      else if (draft.value === question) draft.value = ''
    } catch (error) {
      if (owner !== session.value) return
      const { message, uncertain } = explain(error)
      target.error = message
      target.uncertain = uncertain
    } finally {
      if (owner === session.value) busy.value = null
    }
  }

  function reset(keepDraft: boolean) {
    if (!keepDraft) draft.value = ''
    turns.value = []
    conversationId.value = ''
    expired.value = false
    endError.value = ''
    inputIssue.value = ''
    waitSeconds.value = 0
    clearInterval(timer)
  }

  async function end() {
    if (!conversationId.value || busy.value || expired.value) return false
    busy.value = 'ending'
    endError.value = ''
    try {
      await endConversation(conversationId.value)
      if (owner !== session.value) return false
      reset(false)
      return true
    } catch (error) {
      if (owner === session.value) endError.value = describeError(error)
      return false
    } finally {
      if (owner === session.value) busy.value = null
    }
  }

  onBeforeUnmount(() => clearInterval(timer))

  return {
    turns, draft, conversationId, busy, expired, endError, inputIssue, waitSeconds, questionLength, lengthWarning,
    send, end, restart: () => reset(true),
  }
}
