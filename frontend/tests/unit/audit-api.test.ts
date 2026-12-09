import { describe, expect, it, vi } from 'vitest'
import { buildAuditQuery, type AuditQueryInput } from '@/api/audit'

vi.mock('@/auth', () => ({ session: { value: null }, authenticatedRequest: vi.fn(), refreshCurrentUser: vi.fn() }))

const base: AuditQueryInput = {
  actorId: '', action: '', targetType: '', targetId: '', timeFrom: '', timeTo: '', page: 1, size: 20,
}

describe('审计查询串构造', () => {
  it('空条件只提交分页', () => {
    const built = buildAuditQuery(base)
    expect(built.errors).toEqual({})
    expect(built.search).toBe('?page=1&size=20')
  })

  it('多条件按 AND 组合并省略空值', () => {
    const built = buildAuditQuery({ ...base, actorId: ' 3 ', action: 'LOGIN', targetType: 'USER', targetId: '9' })
    expect(built.errors).toEqual({})
    expect(built.search).toBe('?actorId=3&action=LOGIN&targetType=USER&targetId=9&page=1&size=20')
  })

  it('时间转换为带偏移的 ISO 8601', () => {
    const built = buildAuditQuery({ ...base, timeFrom: '2026-12-01T00:00', timeTo: '2026-12-02T12:30' })
    expect(built.errors).toEqual({})
    const params = new URLSearchParams(built.search)
    expect(params.get('timeFrom')).toMatch(/^2026-12-01T00:00:00[+-]\d{2}:\d{2}$/)
    expect(params.get('timeTo')).toMatch(/^2026-12-02T12:30:00[+-]\d{2}:\d{2}$/)
  })

  it('拒绝非正整数 ID、未知代码与倒置时间范围', () => {
    expect(buildAuditQuery({ ...base, actorId: '0' }).errors.actorId).toBeTruthy()
    expect(buildAuditQuery({ ...base, actorId: 'abc' }).errors.actorId).toBeTruthy()
    expect(buildAuditQuery({ ...base, targetId: '-1' }).errors.targetId).toBeTruthy()
    expect(buildAuditQuery({ ...base, action: 'NOT_A_ACTION' }).errors.action).toBeTruthy()
    expect(buildAuditQuery({ ...base, targetType: 'NOT_A_TYPE' }).errors.targetType).toBeTruthy()
    const reversed = buildAuditQuery({ ...base, timeFrom: '2026-12-02T00:00', timeTo: '2026-12-01T00:00' })
    expect(reversed.errors.timeTo).toBe('开始时间不能晚于结束时间。')
    expect(reversed.search).toBe('')
  })

  it('分页边界与服务端一致', () => {
    expect(buildAuditQuery({ ...base, page: 0 }).errors.page).toBeTruthy()
    expect(buildAuditQuery({ ...base, size: 0 }).errors.size).toBeTruthy()
    expect(buildAuditQuery({ ...base, size: 101 }).errors.size).toBeTruthy()
    expect(buildAuditQuery({ ...base, size: 100 }).errors).toEqual({})
  })
})
