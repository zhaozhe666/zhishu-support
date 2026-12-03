import { ApiError } from '../api'
import { authenticatedRequest } from '../auth'

export const categories = {
  ACCOUNT_LOGIN: '账号与登录', ACCESS_PERMISSION: '权限与访问', FUNCTIONAL_ISSUE: '功能故障',
  USAGE_QUESTION: '使用咨询', SUGGESTION_FEEDBACK: '建议与反馈', OTHER: '其他',
}
export const priorities = { LOW: '低', MEDIUM: '中', HIGH: '高', URGENT: '紧急' }
export const statuses = {
  PENDING_ASSIGNMENT: '待分配', PENDING: '待处理', IN_PROGRESS: '处理中',
  WAITING_CUSTOMER: '待客户确认', RESOLVED: '已解决', CLOSED: '已关闭',
}

export interface TicketFields {
  product: string
  category: keyof typeof categories | ''
  categoryCustomName: string
  title: string
  description: string
  priority: keyof typeof priorities
}
export interface TicketSummary {
  id: number
  assigneeId: number | null
  ticketNo: string
  title: string
  createdAt: string
  status: keyof typeof statuses
}
export interface TicketDetail extends TicketSummary {
  customerId: number
  description: string
  category: keyof typeof categories
  categoryCustomName: string | null
  product: string
  priority: keyof typeof priorities
}
export interface TicketMessage {
  id: number
  senderId: number
  senderType: 'CUSTOMER' | 'AGENT' | 'SYSTEM'
  content: string
  createdAt: string
}
export interface TicketPage { items: TicketSummary[]; total: number; page: number; size: number }

interface SuggestionCitation {
  order: number
  documentName: string
  headingPath: string[]
  pageNumber: number | null
  excerpt: string
}

export interface GeneratedSuggestion {
  result: 'GENERATED'
  id: number
  ticketId: number
  content: string
  citations: SuggestionCitation[]
}

export async function generateSuggestion(ticketId: number, signal: AbortSignal) {
  const response = await authenticatedRequest('/tickets/' + ticketId + '/ai-suggestions', { method: 'POST', signal })
  const draft: GeneratedSuggestion | { result: 'NO_MATCH'; ticketId: number } = await response.json()
  if (response.status !== 201 || draft.ticketId !== ticketId) throw new Error('建议回执异常')
  if (draft.result === 'NO_MATCH') return draft
  if (draft.result !== 'GENERATED' || !Number.isSafeInteger(draft.id) || draft.id < 1 ||
      !draft.content?.trim() || !draft.citations?.length) throw new Error('建议回执异常')
  return draft
}

export async function assignTicket(id: number, assigneeId: number): Promise<TicketDetail> {
  const response = await authenticatedRequest('/tickets/' + id + '/assign', {
    method: 'POST', body: JSON.stringify({ assigneeId }), signal: AbortSignal.timeout(30_000),
  })
  const ticket: TicketDetail = await response.json()
  if (response.status !== 200 || String(ticket.id) !== String(id) || ticket.status !== 'PENDING' || ticket.assigneeId !== assigneeId) {
    throw new Error('指派回执异常')
  }
  return ticket
}

export async function getTickets<T>(path: string, signal: AbortSignal): Promise<T> {
  return (await authenticatedRequest('/tickets' + path, { signal })).json()
}

export function readError(error: unknown) {
  return error instanceof ApiError ? error.message : '请求失败，请检查网络后刷新。'
}

const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium', hour12: false })
export function localTime(value: string) {
  return dateFormat.format(new Date(value))
}
