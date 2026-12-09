import { describe, expect, it, vi } from 'vitest'
import { describeQuestionIssue } from '@/api/assistant'
import { describeFileIssue } from '@/api/knowledge'
import { orderRoles, validateNewUser, validateRoles } from '@/api/users'

vi.mock('@/auth', () => ({ session: { value: null }, authenticatedRequest: vi.fn(), refreshCurrentUser: vi.fn() }))

describe('账号与角色校验', () => {
  it('用户名与密码长度限制与服务端一致', () => {
    expect(validateNewUser('agent01', 'Passw0rd!')).toEqual({})
    expect(validateNewUser('', 'x').username).toBeTruthy()
    expect(validateNewUser('a'.repeat(51), 'x').username).toBeTruthy()
    expect(validateNewUser('agent01', '').password).toBeTruthy()
    expect(validateNewUser('agent01', '密'.repeat(25)).password).toBeTruthy()
  })

  it('角色必须非空且来自后端定义', () => {
    expect(validateRoles([])).toBe('请至少选择一个角色。')
    expect(validateRoles(['ROOT'])).toContain('不支持的角色')
    expect(validateRoles(['ADMIN', 'AGENT'])).toBe('')
    expect(orderRoles(['ADMIN', 'CUSTOMER'])).toEqual(['CUSTOMER', 'ADMIN'])
  })
})

describe('知识文档文件提示', () => {
  it('只接受 PDF、TXT 与 Markdown', () => {
    expect(describeFileIssue(new File(['x'], 'a.pdf'))).toBe('')
    expect(describeFileIssue(new File(['x'], 'a.TXT'))).toBe('')
    expect(describeFileIssue(new File(['x'], 'a.markdown'))).toBe('')
    expect(describeFileIssue(new File(['x'], 'a.docx'))).toContain('仅支持')
    expect(describeFileIssue(new File([], 'a.txt'))).toBe('文件内容为空。')
  })
})

describe('在线问答输入校验', () => {
  it('空白与超长问题给出提示', () => {
    expect(describeQuestionIssue('   ')).toBe('请输入您的问题。')
    expect(describeQuestionIssue('x'.repeat(1001))).toContain('超过默认上限')
    expect(describeQuestionIssue('如何重置密码？')).toBe('')
  })

  it('拒绝控制字符与孤立代理项', () => {
    expect(describeQuestionIssue('问题\u0007')).toContain('不支持的字符')
    expect(describeQuestionIssue('问题\uD800')).toContain('不支持的字符')
    expect(describeQuestionIssue('第一行\n第二行')).toBe('')
  })
})
