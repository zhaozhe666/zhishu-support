import { call, json, receiptError } from '@/lib/http'
import { utf8ByteLength } from '@/lib/format'
import { ROLES, type Role } from '@/lib/roles'

export interface AssignableAgent {
  id: number
  username: string
  openTicketCount: number
}

export interface UserAccount {
  id: number
  username: string
  status: string
  roles: string[]
}

export const USER_STATUSES = ['ENABLED', 'DISABLED'] as const
export type UserStatus = (typeof USER_STATUSES)[number]

export function validateNewUser(username: string, password: string): Record<string, string> {
  const errors: Record<string, string> = {}
  const name = username.trim()
  if (!name) errors.username = '请填写用户名。'
  else if (name.length > 50) errors.username = '用户名不能超过 50 个字符。'
  if (!password) errors.password = '请填写密码。'
  else if (utf8ByteLength(password) > 72) errors.password = '密码不能超过 72 个 UTF-8 字节。'
  return errors
}

export function validateRoles(roles: readonly string[]): string {
  if (!roles.length) return '请至少选择一个角色。'
  const unknown = roles.filter(role => !(ROLES as readonly string[]).includes(role))
  return unknown.length ? `不支持的角色：${unknown.join('、')}` : ''
}

export function orderRoles(roles: readonly string[]): Role[] {
  return ROLES.filter(role => roles.includes(role))
}

export async function listAssignableAgents(signal?: AbortSignal): Promise<AssignableAgent[]> {
  const response = await call('/users/assignable-agents', { signal })
  const agents = await json<AssignableAgent[]>(response)
  if (!Array.isArray(agents)) throw receiptError('客服名单响应异常')
  return agents
}

export async function createUser(username: string, password: string, signal?: AbortSignal): Promise<UserAccount> {
  const response = await call('/users', { method: 'POST', body: JSON.stringify({ username, password }), signal })
  const user = await json<UserAccount>(response)
  if (response.status !== 201 || !Number.isSafeInteger(user?.id) || user.id <= 0) throw receiptError('创建账号回执异常')
  return user
}

export async function setUserRoles(id: number, roles: readonly string[], signal?: AbortSignal): Promise<UserAccount> {
  const response = await call(`/users/${id}/roles`, { method: 'PUT', body: JSON.stringify({ roles }), signal })
  const user = await json<UserAccount>(response)
  if (response.status !== 200 || String(user?.id) !== String(id)) throw receiptError('角色变更回执异常')
  return user
}

export async function setUserStatus(id: number, status: UserStatus, signal?: AbortSignal): Promise<UserAccount> {
  const response = await call(`/users/${id}/status`, { method: 'PUT', body: JSON.stringify({ status }), signal })
  const user = await json<UserAccount>(response)
  if (response.status !== 200 || String(user?.id) !== String(id)) throw receiptError('账号状态变更回执异常')
  return user
}
