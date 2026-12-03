import { onBeforeUnmount, ref } from 'vue'
import { ApiError, request } from '../api'
import { authenticatedRequest, session } from '../auth'
import { selectedTurn } from './selection'

interface Answer {
  conversationId: string
  result: 'ANSWERED' | 'NO_MATCH'
  answer: string
  sources: { documentName: string; headingPath: string[]; pageNumber: number | null }[]
  message: string | null
}

interface Turn {
  number: number
  question: string
  reply?: Answer
  error?: string
}

const conversations = '/customer-assistant/conversations'

export function useConversation() {
  const owner = session.value!
  const id = ref('')
  const turns = ref<Turn[]>([])
  const draft = ref('')
  const busy = ref<'sending' | 'ending' | null>(null)
  const expired = ref(false)
  const endError = ref('')
  const waitSeconds = ref(0)
  let timer: ReturnType<typeof setInterval> | undefined

  function waitForQuota(header: string | null) {
    if (!header) return
    const until = /^\d+$/.test(header) ? Date.now() + Number(header) * 1000 : Date.parse(header)
    if (!Number.isFinite(until)) return
    clearInterval(timer)
    function tick() {
      waitSeconds.value = Math.max(0, Math.ceil((until - Date.now()) / 1000))
      if (!waitSeconds.value) clearInterval(timer)
    }
    timer = setInterval(tick, 500)
    tick()
  }

  function explain(error: unknown) {
    if (!(error instanceof ApiError)) return '请求失败，请检查连接后重试。'
    switch (error.status) {
      case 400: return error.message
      case 403: return '当前账号无权使用在线客服。'
      case 404:
        expired.value = true
        return '会话已失效，请重新开始。'
      case 409: return '当前请求仍在处理，请稍后重试。'
      case 429:
        waitForQuota(error.retryAfter)
        return '提问次数已达上限，请稍后重试。'
      case 502: return '请求失败（502），模型网关响应异常，请重试。'
      case 503: return '请求失败（503），服务暂时不可用，请稍后重试。'
      case 504: return '请求失败（504），等待服务响应超时，请重试。'
      default: return `请求失败（${error.status}），请稍后重试。`
    }
  }

  function selectTurn(turn: Turn) {
    selectedTurn.value = { number: turn.number, question: turn.question }
  }

  async function send() {
    const question = draft.value
    if (!question.trim() || busy.value || expired.value || waitSeconds.value) return
    busy.value = 'sending'
    endError.value = ''
    const previous = turns.value.at(-1)
    if (!previous?.error || previous.question !== question) {
      turns.value.push({ number: turns.value.length + 1, question })
    }
    const turn = turns.value[turns.value.length - 1]
    turn.error = undefined
    if (!selectedTurn.value) selectTurn(turn)
    try {
      const payload = id.value ? { question, conversationId: id.value } : { question }
      const response = await authenticatedRequest(conversations + '/messages', {
        method: 'POST', body: JSON.stringify(payload),
      })
      const reply: Answer = await response.json()
      if (!reply.conversationId || !['ANSWERED', 'NO_MATCH'].includes(reply.result)) {
        throw new ApiError(502, '响应格式异常', null)
      }
      if (owner !== session.value) return
      id.value = reply.conversationId
      turn.reply = reply
      draft.value = ''
    } catch (error) {
      if (owner === session.value) turn.error = explain(error)
    } finally {
      busy.value = null
    }
  }

  function reset(keepDraft: boolean) {
    if (!keepDraft) draft.value = ''
    turns.value = []
    id.value = ''
    expired.value = false
    endError.value = ''
    selectedTurn.value = null
  }

  async function end() {
    if (!id.value || busy.value || expired.value) return
    busy.value = 'ending'
    endError.value = ''
    try {
      const response = await authenticatedRequest(conversations + '/' + encodeURIComponent(id.value), { method: 'DELETE' })
      if (response.status !== 204) throw new Error('结束会话未确认')
      if (owner === session.value) reset(false)
    } catch (error) {
      if (owner === session.value) endError.value = explain(error)
    } finally {
      busy.value = null
    }
  }

  onBeforeUnmount(() => {
    clearInterval(timer)
    // 退出时本地状态立即销毁。对已取得 ID 的会话，同时通知服务端释放。
    if (id.value && !expired.value && !session.value) {
      void request(conversations + '/' + encodeURIComponent(id.value), {
        method: 'DELETE', keepalive: true,
      }, owner.token).catch(() => {})
    }
  })

  return { turns, draft, id, busy, expired, waitSeconds, endError, send, end, selectTurn, restart: () => reset(true) }
}
