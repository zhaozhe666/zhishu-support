import { call, json, query, receiptError, TIMEOUT } from '@/lib/http'
import type {
  ChangeType, SenderType, SuggestionFeedback, SuggestionResult, TicketCategory, TicketPriority, TicketStatus,
} from '@/lib/labels'

export interface TicketSummary {
  id: number
  ticketNo: string
  product: string
  category: TicketCategory
  categoryCustomName: string | null
  title: string
  priority: TicketPriority
  status: TicketStatus
  customerId: number
  assigneeId: number | null
  createdAt: string
  updatedAt: string
}

export interface TicketDetail extends TicketSummary {
  description: string
}

export interface TicketMessage {
  id: number
  senderId: number
  senderType: SenderType
  content: string
  createdAt: string
  /** 仅当前负责客服可见的内部 AI 建议 ID。 */
  suggestionId?: number | null
}

export interface TicketHistoryEntry {
  id: number
  operatorId: number | null
  operatorSource: 'USER' | 'SYSTEM'
  changeType: ChangeType
  beforeValue: string | null
  afterValue: string | null
  remark: string | null
  createdAt: string
}

export interface TicketPage {
  items: TicketSummary[]
  page: number
  size: number
  total: number
}

export interface SuggestionCitation {
  order: number
  documentId: number
  documentName: string
  chunkId: number
  chunkIndex: number
  headingPath: string[]
  pageNumber: number | null
  excerpt: string
  score: number
}

export interface Suggestion {
  id: number
  ticketId: number
  generatorId: number
  result: SuggestionResult
  content: string | null
  embeddingModel: string
  chatModel: string | null
  topK: number
  threshold: number
  createdAt: string
  feedback: SuggestionFeedback | null
  feedbackAt: string | null
  feedbackBy: number | null
  citations: SuggestionCitation[]
}

export interface SuggestionPage {
  page: number
  size: number
  total: number
  items: Suggestion[]
}

export interface FeedbackResponse {
  suggestionId: number
  ticketId: number
  feedback: SuggestionFeedback
  feedbackAt: string
  feedbackBy: number | null
}

export interface TicketFormFields {
  product: string
  category: TicketCategory | ''
  categoryCustomName: string
  title: string
  description: string
  priority: TicketPriority
}

export interface CreateTicketPayload {
  product: string
  category: TicketCategory
  categoryCustomName?: string
  title: string
  description: string
  priority: TicketPriority
}

const CONTROL_CHARACTERS = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/

/** 固定分类必须省略自定义名称，否则服务端返回 400；OTHER 必须携带。 */
export function buildCreateTicketPayload(fields: TicketFormFields): CreateTicketPayload {
  const payload: CreateTicketPayload = {
    product: fields.product,
    category: fields.category as TicketCategory,
    title: fields.title,
    description: fields.description,
    priority: fields.priority,
  }
  return fields.category === 'OTHER' ? { ...payload, categoryCustomName: fields.categoryCustomName } : payload
}

/** 与服务端校验保持一致的本地预校验；最终以服务端结果为准。 */
export function validateTicketFields(fields: TicketFormFields): Record<string, string> {
  const errors: Record<string, string> = {}
  const product = fields.product.trim()
  const title = fields.title.trim()
  const description = fields.description
  const customName = fields.categoryCustomName.trim()
  if (!product) errors.product = '请填写产品名称。'
  else if (product.length > 100) errors.product = '产品名称不能超过 100 个字符。'
  else if (CONTROL_CHARACTERS.test(product) || product.includes('\u0000')) errors.product = '产品名称包含不支持的控制字符。'
  if (!fields.category) errors.category = '请选择问题分类。'
  if (fields.category === 'OTHER') {
    if (!customName) errors.categoryCustomName = '选择“其他”时必须填写自定义分类名称。'
    else if (customName.length > 100) errors.categoryCustomName = '自定义分类名称不能超过 100 个字符。'
  }
  if (!title) errors.title = '请填写工单标题。'
  else if (title.length > 200) errors.title = '标题不能超过 200 个字符。'
  if (!description.trim()) errors.description = '请填写问题描述。'
  else if (description.length > 10000) errors.description = '问题描述不能超过 10000 个字符。'
  else if (description.includes('\u0000')) errors.description = '问题描述包含不支持的字符。'
  return errors
}

export function validateMessageContent(content: string): string {
  if (!content.trim()) return '请填写消息内容。'
  if (content.length > 10000) return '消息内容不能超过 10000 个字符。'
  if (content.includes('\u0000')) return '消息内容包含不支持的字符。'
  return ''
}

/** 核对“结果待核对”的消息是否已经出现在正式消息中；忽略首尾空白差异。 */
export function sameMessageContent(left: string, right: string): boolean {
  return left.trim() === right.trim()
}

const DRAFT_MARKER = /^\s*(?:【\s*回复草稿\s*】\s*[:：]?|回复草稿[ \t]*(?:[:：]|\r?\n))\s*/

/** 生成模型可能给草稿加上前缀；进入编辑器前去掉，避免客服误发前缀。 */
export function stripDraftMarker(content: string): string {
  return content.replace(DRAFT_MARKER, '')
}

export async function listTickets(page: number, size: number, signal?: AbortSignal): Promise<TicketPage> {
  const response = await call('/tickets' + query({ page, size }), { signal })
  const result = await json<TicketPage>(response)
  if (!Array.isArray(result.items)) throw receiptError('工单列表响应异常')
  return result
}

export async function getTicket(id: number | string, signal?: AbortSignal): Promise<TicketDetail> {
  const response = await call(`/tickets/${id}`, { signal })
  return await json<TicketDetail>(response)
}

export async function listTicketMessages(id: number | string, signal?: AbortSignal): Promise<TicketMessage[]> {
  const response = await call(`/tickets/${id}/messages`, { signal })
  const result = await json<TicketMessage[]>(response)
  if (!Array.isArray(result)) throw receiptError('工单消息响应异常')
  return result
}

export async function listTicketHistory(id: number | string, signal?: AbortSignal): Promise<TicketHistoryEntry[]> {
  const response = await call(`/tickets/${id}/history`, { signal })
  const result = await json<TicketHistoryEntry[]>(response)
  if (!Array.isArray(result)) throw receiptError('工单历史响应异常')
  return result
}

export async function createTicket(payload: CreateTicketPayload, signal?: AbortSignal): Promise<TicketDetail> {
  const response = await call('/tickets', { method: 'POST', body: JSON.stringify(payload), signal })
  const created = await json<TicketDetail>(response)
  if (response.status !== 201 || !Number.isSafeInteger(created?.id) || created.id <= 0) {
    throw receiptError('未取得有效的建单回执')
  }
  return created
}

export async function assignTicket(id: number | string, assigneeId: number, signal?: AbortSignal): Promise<TicketDetail> {
  const response = await call(`/tickets/${id}/assign`, {
    method: 'POST', body: JSON.stringify({ assigneeId }), signal,
  })
  const ticket = await json<TicketDetail>(response)
  if (response.status !== 200 || String(ticket?.id) !== String(id) || ticket.status !== 'PENDING'
    || ticket.assigneeId !== assigneeId) {
    throw receiptError('指派回执异常')
  }
  return ticket
}

async function expectTicket(response: Response, id: number | string): Promise<TicketDetail> {
  const ticket = await json<TicketDetail>(response)
  if (response.status !== 200 || String(ticket?.id) !== String(id)) throw receiptError('工单回执异常')
  return ticket
}

export async function startTicket(id: number | string, signal?: AbortSignal): Promise<TicketDetail> {
  return expectTicket(await call(`/tickets/${id}/start`, { method: 'POST', signal }), id)
}

export async function confirmTicket(id: number | string, signal?: AbortSignal): Promise<TicketDetail> {
  return expectTicket(await call(`/tickets/${id}/confirm`, { method: 'POST', signal }), id)
}

export async function closeTicket(id: number | string, signal?: AbortSignal): Promise<TicketDetail> {
  return expectTicket(await call(`/tickets/${id}/close`, { method: 'POST', signal }), id)
}

export async function reopenTicket(id: number | string, content: string, signal?: AbortSignal): Promise<TicketDetail> {
  const response = await call(`/tickets/${id}/reopen`, {
    method: 'POST', body: JSON.stringify({ content }), signal,
  })
  return expectTicket(response, id)
}

export async function sendTicketMessage(id: number | string, content: string, suggestionId: number | undefined,
  signal?: AbortSignal): Promise<TicketMessage> {
  const body: { content: string; suggestionId?: number } = { content }
  if (suggestionId !== undefined) body.suggestionId = suggestionId
  const response = await call(`/tickets/${id}/messages`, { method: 'POST', body: JSON.stringify(body), signal })
  const message = await json<TicketMessage>(response)
  if (response.status !== 201 || !Number.isSafeInteger(message?.id) || message.id <= 0) {
    throw receiptError('消息回执异常')
  }
  return message
}

export async function generateSuggestion(ticketId: number | string, signal?: AbortSignal): Promise<Suggestion> {
  const response = await call(`/tickets/${ticketId}/ai-suggestions`, { method: 'POST', signal }, TIMEOUT.suggestion)
  const suggestion = await json<Suggestion>(response)
  if (response.status !== 201 || String(suggestion?.ticketId) !== String(ticketId)
    || !['GENERATED', 'NO_MATCH'].includes(suggestion.result)) {
    throw receiptError('建议回执异常')
  }
  if (suggestion.result === 'GENERATED' && (!Number.isSafeInteger(suggestion.id) || suggestion.id < 1
    || !suggestion.content?.trim() || !Array.isArray(suggestion.citations) || !suggestion.citations.length)) {
    throw receiptError('建议回执异常')
  }
  return suggestion
}

export async function listSuggestions(ticketId: number | string, page: number, size: number,
  signal?: AbortSignal): Promise<SuggestionPage> {
  const response = await call(`/tickets/${ticketId}/ai-suggestions` + query({ page, size }), { signal })
  const result = await json<SuggestionPage>(response)
  if (!Array.isArray(result.items)) throw receiptError('建议历史响应异常')
  return result
}

export async function recordSuggestionFeedback(suggestionId: number, feedback: SuggestionFeedback,
  signal?: AbortSignal): Promise<FeedbackResponse> {
  const response = await call(`/ai-suggestions/${suggestionId}/feedback`, {
    method: 'POST', body: JSON.stringify({ feedback }), signal,
  })
  const result = await json<FeedbackResponse>(response)
  if (response.status !== 200 || result?.feedback !== feedback) throw receiptError('建议反馈回执异常')
  return result
}
