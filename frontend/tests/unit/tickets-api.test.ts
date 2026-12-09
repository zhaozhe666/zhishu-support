import { describe, expect, it, vi } from 'vitest'
import {
  buildCreateTicketPayload, sameMessageContent, stripDraftMarker, validateMessageContent, validateTicketFields,
  type TicketFormFields,
} from '@/api/tickets'

vi.mock('@/auth', () => ({ session: { value: null }, authenticatedRequest: vi.fn(), refreshCurrentUser: vi.fn() }))

const base: TicketFormFields = {
  product: '知枢智能服务',
  category: 'FUNCTIONAL_ISSUE',
  categoryCustomName: '',
  title: '登录后页面空白',
  description: '点击登录后没有任何内容。',
  priority: 'MEDIUM',
}

describe('建单请求与校验', () => {
  it('固定分类不携带自定义名称', () => {
    expect(buildCreateTicketPayload(base)).toEqual({
      product: '知枢智能服务',
      category: 'FUNCTIONAL_ISSUE',
      title: '登录后页面空白',
      description: '点击登录后没有任何内容。',
      priority: 'MEDIUM',
    })
  })

  it('OTHER 必须携带自定义名称', () => {
    const payload = buildCreateTicketPayload({ ...base, category: 'OTHER', categoryCustomName: '发票问题' })
    expect(payload.categoryCustomName).toBe('发票问题')
  })

  it('必填项与长度限制与服务端一致', () => {
    expect(validateTicketFields(base)).toEqual({})
    expect(validateTicketFields({ ...base, product: '  ' }).product).toBeTruthy()
    expect(validateTicketFields({ ...base, category: '' }).category).toBeTruthy()
    expect(validateTicketFields({ ...base, category: 'OTHER', categoryCustomName: ' ' }).categoryCustomName).toBeTruthy()
    expect(validateTicketFields({ ...base, title: 'a'.repeat(201) }).title).toBeTruthy()
    expect(validateTicketFields({ ...base, description: ' '.repeat(3) }).description).toBeTruthy()
    expect(validateTicketFields({ ...base, description: 'x'.repeat(10001) }).description).toBeTruthy()
    expect(validateTicketFields({ ...base, product: 'a'.repeat(101) }).product).toBeTruthy()
    expect(validateTicketFields({ ...base, category: 'OTHER', categoryCustomName: 'a'.repeat(101) }).categoryCustomName)
      .toBeTruthy()
  })

  it('消息内容校验', () => {
    expect(validateMessageContent('')).toBe('请填写消息内容。')
    expect(validateMessageContent('   ')).toBe('请填写消息内容。')
    expect(validateMessageContent('x'.repeat(10001))).toBe('消息内容不能超过 10000 个字符。')
    expect(validateMessageContent('正常内容')).toBe('')
  })

  it('核对已发送消息时忽略首尾空白差异', () => {
    expect(sameMessageContent('你好', '  你好\n')).toBe(true)
    expect(sameMessageContent('你好', '你好！')).toBe(false)
  })

  it('使用建议时去掉模型输出的草稿前缀', () => {
    expect(stripDraftMarker('【回复草稿】：您好，请提供账号。')).toBe('您好，请提供账号。')
    expect(stripDraftMarker('回复草稿：您好')).toBe('您好')
    expect(stripDraftMarker('您好')).toBe('您好')
  })
})
