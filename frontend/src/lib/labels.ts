export type Tone = 'neutral' | 'info' | 'warn' | 'success' | 'danger' | 'muted'

export const ticketStatuses = [
  'PENDING_ASSIGNMENT', 'PENDING', 'IN_PROGRESS', 'WAITING_CUSTOMER', 'RESOLVED', 'CLOSED',
] as const
export type TicketStatus = (typeof ticketStatuses)[number]

export const ticketStatusLabels: Record<TicketStatus, string> = {
  PENDING_ASSIGNMENT: '待分配',
  PENDING: '待处理',
  IN_PROGRESS: '处理中',
  WAITING_CUSTOMER: '待客户确认',
  RESOLVED: '已解决',
  CLOSED: '已关闭',
}

export const ticketStatusTones: Record<TicketStatus, Tone> = {
  PENDING_ASSIGNMENT: 'warn',
  PENDING: 'info',
  IN_PROGRESS: 'info',
  WAITING_CUSTOMER: 'warn',
  RESOLVED: 'success',
  CLOSED: 'muted',
}

export const ticketCategories = [
  'ACCOUNT_LOGIN', 'ACCESS_PERMISSION', 'FUNCTIONAL_ISSUE', 'USAGE_QUESTION', 'SUGGESTION_FEEDBACK', 'OTHER',
] as const
export type TicketCategory = (typeof ticketCategories)[number]

export const ticketCategoryLabels: Record<TicketCategory, string> = {
  ACCOUNT_LOGIN: '账号与登录',
  ACCESS_PERMISSION: '权限与访问',
  FUNCTIONAL_ISSUE: '功能故障',
  USAGE_QUESTION: '使用咨询',
  SUGGESTION_FEEDBACK: '建议与反馈',
  OTHER: '其他',
}

export const ticketPriorities = ['LOW', 'MEDIUM', 'HIGH', 'URGENT'] as const
export type TicketPriority = (typeof ticketPriorities)[number]

export const ticketPriorityLabels: Record<TicketPriority, string> = {
  LOW: '低',
  MEDIUM: '中',
  HIGH: '高',
  URGENT: '紧急',
}

export const ticketPriorityTones: Record<TicketPriority, Tone> = {
  LOW: 'muted',
  MEDIUM: 'neutral',
  HIGH: 'warn',
  URGENT: 'danger',
}

export const senderTypeLabels = { CUSTOMER: '客户', AGENT: '客服', SYSTEM: '系统' } as const
export type SenderType = keyof typeof senderTypeLabels

export const changeTypeLabels = { STATUS: '状态', ASSIGNEE: '负责人' } as const
export type ChangeType = keyof typeof changeTypeLabels

export const operatorSourceLabels = { USER: '人工操作', SYSTEM: '系统操作' } as const

export const suggestionResultLabels = { GENERATED: '已生成草稿', NO_MATCH: '未匹配资料' } as const
export type SuggestionResult = keyof typeof suggestionResultLabels

export const suggestionFeedbackLabels = { ADOPTED: '已采纳', MODIFIED: '已修改后采纳', DISCARDED: '已放弃' } as const
export type SuggestionFeedback = keyof typeof suggestionFeedbackLabels

export const suggestionFeedbackTones: Record<SuggestionFeedback, Tone> = {
  ADOPTED: 'success',
  MODIFIED: 'info',
  DISCARDED: 'muted',
}

export const documentStatuses = ['PROCESSING', 'READY', 'FAILED', 'DISABLED'] as const
export type DocumentStatus = (typeof documentStatuses)[number]

export const documentStatusLabels: Record<DocumentStatus, string> = {
  PROCESSING: '处理中',
  READY: '处理完成',
  FAILED: '处理失败',
  DISABLED: '已停用',
}

export const documentStatusTones: Record<DocumentStatus, Tone> = {
  PROCESSING: 'info',
  READY: 'success',
  FAILED: 'danger',
  DISABLED: 'muted',
}

export const fileTypeLabels: Record<string, string> = { PDF: 'PDF', TXT: 'TXT', MARKDOWN: 'Markdown' }

export const userStatusLabels: Record<string, string> = { ENABLED: '启用', DISABLED: '已停用' }

export const auditActions = [
  'LOGIN', 'UPLOAD_DOCUMENT', 'ASSIGN_TICKET', 'REPLY_TICKET', 'CHANGE_TICKET_STATUS',
  'GENERATE_AI_SUGGESTION', 'FEEDBACK_AI_SUGGESTION', 'CREATE_TICKET', 'ADD_CUSTOMER_MESSAGE',
  'CREATE_USER', 'CHANGE_USER_ROLES', 'CHANGE_USER_STATUS', 'CHANGE_DOCUMENT_STATUS',
  'CHANGE_DOCUMENT_VISIBILITY', 'REFRESH_SESSION', 'LOGOUT_SESSION',
] as const
export type AuditAction = (typeof auditActions)[number]

export const auditActionLabels: Record<AuditAction, string> = {
  LOGIN: '登录',
  UPLOAD_DOCUMENT: '上传知识文档',
  ASSIGN_TICKET: '指派工单',
  REPLY_TICKET: '客服正式回复',
  CHANGE_TICKET_STATUS: '工单状态变更',
  GENERATE_AI_SUGGESTION: '生成 AI 建议',
  FEEDBACK_AI_SUGGESTION: 'AI 建议反馈',
  CREATE_TICKET: '创建工单',
  ADD_CUSTOMER_MESSAGE: '客户补充或重开',
  CREATE_USER: '创建账号',
  CHANGE_USER_ROLES: '修改角色',
  CHANGE_USER_STATUS: '启用或停用账号',
  CHANGE_DOCUMENT_STATUS: '启用或停用文档',
  CHANGE_DOCUMENT_VISIBILITY: '发布或撤回知识',
  REFRESH_SESSION: '刷新登录会话',
  LOGOUT_SESSION: '退出登录会话',
}

export const auditTargetTypes = ['USER', 'DOCUMENT', 'TICKET', 'SUGGESTION'] as const
export type AuditTargetType = (typeof auditTargetTypes)[number]

export const auditTargetTypeLabels: Record<AuditTargetType, string> = {
  USER: '用户',
  DOCUMENT: '知识文档',
  TICKET: '工单',
  SUGGESTION: 'AI 建议',
}

export const auditOutcomeLabels: Record<string, string> = { SUCCESS: '成功', FAILURE: '失败' }

export function labelOf<T extends string>(map: Record<T, string>, value: string | null | undefined, fallback = '未知'): string {
  if (value == null) return fallback
  return (map as Record<string, string>)[value] ?? value
}
