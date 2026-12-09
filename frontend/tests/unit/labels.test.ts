import { describe, expect, it } from 'vitest'
import {
  auditActionLabels, auditActions, auditTargetTypeLabels, auditTargetTypes, documentStatusLabels,
  documentStatusTones, labelOf, ticketCategoryLabels, ticketCategories, ticketPriorityLabels,
  ticketPriorityTones, ticketStatusLabels, ticketStatusTones, ticketStatuses,
} from '@/lib/labels'
import { ROLES, hasRole, roleLabel, roleSummary } from '@/lib/roles'

describe('标签与枚举', () => {
  it('后端枚举值都有中文文案', () => {
    for (const code of ticketStatuses) expect(ticketStatusLabels[code]).toBeTruthy()
    for (const code of ticketCategories) expect(ticketCategoryLabels[code]).toBeTruthy()
    for (const code of auditActions) expect(auditActionLabels[code]).toBeTruthy()
    for (const code of auditTargetTypes) expect(auditTargetTypeLabels[code]).toBeTruthy()
    for (const code of Object.keys(documentStatusLabels)) {
      expect(documentStatusTones[code as keyof typeof documentStatusTones]).toBeTruthy()
    }
    for (const code of Object.keys(ticketPriorityLabels)) {
      expect(ticketPriorityTones[code as keyof typeof ticketPriorityTones]).toBeTruthy()
    }
    for (const code of Object.keys(ticketStatusLabels)) {
      expect(ticketStatusTones[code as keyof typeof ticketStatusTones]).toBeTruthy()
    }
  })

  it('未知代码原样返回，避免显示 undefined', () => {
    expect(labelOf(ticketStatusLabels as Record<string, string>, 'UNKNOWN', '未知')).toBe('UNKNOWN')
    expect(labelOf(ticketStatusLabels as Record<string, string>, null)).toBe('未知')
  })

  it('角色判断只认后端定义的三个角色', () => {
    expect(ROLES).toEqual(['CUSTOMER', 'AGENT', 'ADMIN'])
    expect(hasRole(['AGENT'], 'AGENT')).toBe(true)
    expect(hasRole(['CUSTOMER'], 'ADMIN')).toBe(false)
    expect(hasRole(undefined, 'ADMIN')).toBe(false)
    expect(roleLabel('ADMIN')).toBe('管理员')
    expect(roleLabel('ROOT')).toBe('ROOT')
    expect(roleSummary(['AGENT', 'CUSTOMER'])).toBe('客户、客服')
    expect(roleSummary([])).toBe('未分配角色')
  })
})
