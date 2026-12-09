import { call, json, query, receiptError } from '@/lib/http'
import { localInputToIso } from '@/lib/format'
import { auditActions, auditTargetTypes } from '@/lib/labels'

export interface AuditLogItem {
  id: number
  actorId: number | null
  action: string
  targetType: string | null
  targetId: number | null
  outcome: string
  detail: unknown
  createdAt: string
}

export interface AuditLogPage {
  items: AuditLogItem[]
  page: number
  size: number
  total: number
}

export interface AuditQueryInput {
  actorId: string
  action: string
  targetType: string
  targetId: string
  /** <input type="datetime-local"> 的值，提交前转换为带时区偏移的 ISO 8601 时间。 */
  timeFrom: string
  timeTo: string
  page: number
  size: number
}

export const AUDIT_PAGE_SIZES = [20, 50, 100]

function positiveId(raw: string, label: string): { value?: number; error?: string } {
  if (!raw.trim()) return {}
  if (!/^\d+$/.test(raw.trim()) || Number(raw.trim()) < 1) return { error: `${label}必须为正整数。` }
  return { value: Number(raw.trim()) }
}

/** 与服务端 AND 组合规则一致的本地校验；通过时返回可直接使用的查询串。 */
export function buildAuditQuery(input: AuditQueryInput): { search: string; errors: Record<string, string> } {
  const errors: Record<string, string> = {}
  const actor = positiveId(input.actorId, '操作者 ID ')
  const target = positiveId(input.targetId, '目标 ID ')
  if (actor.error) errors.actorId = actor.error
  if (target.error) errors.targetId = target.error
  if (input.action && !(auditActions as readonly string[]).includes(input.action)) errors.action = '审计动作代码不存在。'
  if (input.targetType && !(auditTargetTypes as readonly string[]).includes(input.targetType)) {
    errors.targetType = '目标类型代码不存在。'
  }
  const timeFrom = input.timeFrom ? localInputToIso(input.timeFrom) : undefined
  const timeTo = input.timeTo ? localInputToIso(input.timeTo) : undefined
  if (input.timeFrom && !timeFrom) errors.timeFrom = '开始时间格式无效。'
  if (input.timeTo && !timeTo) errors.timeTo = '结束时间格式无效。'
  if (timeFrom && timeTo && new Date(timeFrom).getTime() > new Date(timeTo).getTime()) {
    errors.timeTo = '开始时间不能晚于结束时间。'
  }
  if (!Number.isInteger(input.page) || input.page < 1) errors.page = '页码必须大于或等于 1。'
  if (!Number.isInteger(input.size) || input.size < 1 || input.size > 100) errors.size = '每页条数必须为 1～100。'
  if (Object.keys(errors).length) return { search: '', errors }
  return {
    search: query({
      actorId: actor.value, action: input.action || undefined, targetType: input.targetType || undefined,
      targetId: target.value, timeFrom, timeTo, page: input.page, size: input.size,
    }),
    errors,
  }
}

export async function queryAuditLogs(search: string, signal?: AbortSignal): Promise<AuditLogPage> {
  const response = await call('/audit-logs' + search, { signal })
  const result = await json<AuditLogPage>(response)
  if (!Array.isArray(result.items)) throw receiptError('审计日志响应异常')
  return result
}
