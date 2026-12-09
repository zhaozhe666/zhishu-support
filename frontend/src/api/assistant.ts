import { call, json, receiptError } from '@/lib/http'

export interface AssistantSource {
  documentName: string
  headingPath: string[]
  pageNumber: number | null
}

export interface AssistantReply {
  result: 'ANSWERED' | 'NO_MATCH'
  answer: string
  sources: AssistantSource[]
  message: string | null
  conversationId: string
}

/** 服务端默认上限，按 UTF-16 代码单元计；仅用于提示，最终以服务端校验为准。 */
export const DEFAULT_MAX_QUESTION_LENGTH = 1000

export function describeQuestionIssue(question: string): string {
  if (!question.trim()) return '请输入您的问题。'
  if (question.length > DEFAULT_MAX_QUESTION_LENGTH) {
    return `问题已超过默认上限 ${DEFAULT_MAX_QUESTION_LENGTH} 字，服务端可能拒绝，请精简后再发送。`
  }
  // 服务端拒绝孤立代理项与除换行、制表符外的控制字符。
  if (/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/.test(question) || /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/.test(question)) {
    return '问题包含不支持的字符，请删除后重试。'
  }
  return ''
}

export async function sendAssistantMessage(question: string, conversationId: string | null,
  signal?: AbortSignal): Promise<AssistantReply> {
  const body: { question: string; conversationId?: string } = { question }
  if (conversationId) body.conversationId = conversationId
  const response = await call('/customer-assistant/conversations/messages', {
    method: 'POST', body: JSON.stringify(body), signal,
  })
  const reply = await json<AssistantReply>(response)
  if (!reply?.conversationId || !['ANSWERED', 'NO_MATCH'].includes(reply.result)) {
    throw receiptError('问答响应格式异常')
  }
  return reply
}

export async function endConversation(conversationId: string, signal?: AbortSignal): Promise<void> {
  const response = await call(`/customer-assistant/conversations/${encodeURIComponent(conversationId)}`, {
    method: 'DELETE', signal,
  })
  if (response.status !== 204) throw receiptError('结束会话未确认')
}
