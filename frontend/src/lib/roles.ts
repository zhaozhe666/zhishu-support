export const ROLES = ['CUSTOMER', 'AGENT', 'ADMIN'] as const
export type Role = (typeof ROLES)[number]

export const roleLabels: Record<Role, string> = {
  CUSTOMER: '客户',
  AGENT: '客服',
  ADMIN: '管理员',
}

export function isRole(value: unknown): value is Role {
  return typeof value === 'string' && (ROLES as readonly string[]).includes(value)
}

export function hasRole(roles: readonly string[] | undefined, role: Role): boolean {
  return !!roles?.includes(role)
}

export function roleLabel(role: string): string {
  return isRole(role) ? roleLabels[role] : role
}

export function roleSummary(roles: readonly string[] | undefined): string {
  if (!roles?.length) return '未分配角色'
  // 固定按客户、客服、管理员的顺序展示，避免因返回顺序不同而显得不稳定。
  return ROLES.filter(role => roles.includes(role)).map(role => roleLabels[role]).join('、')
}
