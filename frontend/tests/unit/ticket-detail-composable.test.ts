import { defineComponent } from 'vue'
import { mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', async () => {
  const { shallowRef } = await import('vue')
  return {
    session: shallowRef(null),
    authenticatedRequest: vi.fn(),
    refreshCurrentUser: vi.fn(async () => {}),
  }
})

import { authenticatedRequest, refreshCurrentUser, session } from '@/auth'
import type { Suggestion } from '@/api/tickets'
import { useTicketDetail } from '@/composables/useTicketDetail'
import { checked } from './helpers'

const request = vi.mocked(authenticatedRequest)

function reply(status: number, body?: unknown, headers: Record<string, string> = {}) {
  return new Response(body === undefined ? null : JSON.stringify(body), {
    status, headers: { 'Content-Type': 'application/json', ...headers },
  })
}

const detail = {
  id: 12, ticketNo: 'TK-12', product: '知枢智能服务', category: 'FUNCTIONAL_ISSUE', categoryCustomName: null,
  title: '登录失败', description: '输入密码后提示错误', priority: 'MEDIUM', status: 'PENDING', customerId: 5,
  assigneeId: 7, createdAt: '2026-12-01T10:00:00+08:00', updatedAt: '2026-12-01T10:00:00+08:00',
}

const suggestion: Suggestion = {
  id: 3, ticketId: 12, generatorId: 7, result: 'GENERATED', content: '【回复草稿】：您好，请提供报错截图。',
  embeddingModel: 'text-embedding-3-small', chatModel: 'gpt-4o-mini', topK: 5, threshold: 0.7,
  createdAt: '2026-12-01T11:00:00+08:00', feedback: null, feedbackAt: null, feedbackBy: null,
  citations: [{
    order: 1, documentId: 2, documentName: '账号手册.pdf', chunkId: 9, chunkIndex: 0, headingPath: ['登录'],
    pageNumber: 3, excerpt: '连续输错密码会锁定 15 分钟。', score: 0.82,
  }],
}

interface Backend {
  detail: Record<string, unknown>
  messages: unknown[]
  history: unknown[]
  suggestions: unknown[]
  onPost?: (path: string) => Response | undefined
}

function serve(backend: Backend) {
  request.mockImplementation(async (path: string, options?: RequestInit) => {
    if (options?.method === 'POST' && backend.onPost) {
      const custom = backend.onPost(path)
      if (custom) return await checked(custom)
    }
    if (path === '/tickets/12') return await checked(reply(200, backend.detail))
    if (path === '/tickets/12/messages') return await checked(reply(200, backend.messages))
    if (path === '/tickets/12/history') return await checked(reply(200, backend.history))
    if (path.startsWith('/tickets/12/ai-suggestions?')) {
      return await checked(reply(200, { page: 1, size: 20, total: backend.suggestions.length, items: backend.suggestions }))
    }
    throw new Error(`未预期的请求：${path}`)
  })
}

function setup(roles: string[], userId: number) {
  session.value = { id: 'session-1', user: { id: userId, username: 'tester', roles } } as never
  const holder: { api?: ReturnType<typeof useTicketDetail> } = {}
  const wrapper = mount(defineComponent({
    setup() {
      holder.api = useTicketDetail('12')
      return () => null
    },
  }))
  return { wrapper, api: holder.api! }
}

beforeEach(() => {
  request.mockReset()
  vi.mocked(refreshCurrentUser).mockClear()
})

describe('工单详情动作矩阵', () => {
  it('负责客服在待处理状态只能开始处理', async () => {
    serve({ detail: { ...detail }, messages: [], history: [], suggestions: [] })
    const { api } = setup(['AGENT'], 7)
    await api.load()
    expect(api.detail.value?.ticketNo).toBe('TK-12')
    expect(api.canStart.value).toBe(true)
    expect(api.canReply.value).toBe(false)
    expect(api.canClose.value).toBe(false)
    expect(api.canAssign.value).toBe(false)
  })

  it('开始处理后进入可回复状态，并可生成建议', async () => {
    const backend: Backend = { detail: { ...detail }, messages: [], history: [], suggestions: [] }
    backend.onPost = path => path === '/tickets/12/start' ? reply(200, { ...detail, status: 'IN_PROGRESS' }) : undefined
    serve(backend)
    const { api } = setup(['AGENT'], 7)
    await api.load()
    await api.act('start')
    backend.detail = { ...detail, status: 'IN_PROGRESS' }
    await api.load()
    expect(api.canStart.value).toBe(false)
    expect(api.canReply.value).toBe(true)
    expect(api.notice.value).toContain('已开始处理')
  })

  it('客户在待客户确认状态可确认解决与补充说明', async () => {
    serve({ detail: { ...detail, status: 'WAITING_CUSTOMER' }, messages: [], history: [], suggestions: [] })
    const { api } = setup(['CUSTOMER'], 5)
    await api.load()
    expect(api.canConfirm.value).toBe(true)
    expect(api.canSupplement.value).toBe(true)
    expect(api.canReply.value).toBe(false)
    expect(api.canReopen.value).toBe(false)
  })

  it('客户在已解决状态只能重新打开', async () => {
    serve({ detail: { ...detail, status: 'RESOLVED' }, messages: [], history: [], suggestions: [] })
    const { api } = setup(['CUSTOMER'], 5)
    await api.load()
    expect(api.canReopen.value).toBe(true)
    expect(api.canConfirm.value).toBe(false)
  })

  it('管理员可对未指派工单指派客服', async () => {
    serve({ detail: { ...detail, status: 'PENDING_ASSIGNMENT', assigneeId: null }, messages: [], history: [], suggestions: [] })
    const { api } = setup(['ADMIN'], 1)
    await api.load()
    expect(api.canAssign.value).toBe(true)
    expect(api.canStart.value).toBe(false)
  })

  it('工单不可见时清空全部数据', async () => {
    request.mockImplementation(async path => path === '/tickets/12'
      ? await checked(reply(404, { detail: '工单不存在' })) : await checked(reply(200, [])))
    const { api } = setup(['CUSTOMER'], 5)
    await api.load()
    expect(api.issue.value).toContain('工单不存在或当前账号不可见')
    expect(api.detail.value).toBeUndefined()
    expect(api.messages.value).toEqual([])
  })
})

describe('发送与结果待核对', () => {
  it('发送成功时清空编辑器并给出反馈', async () => {
    const backend: Backend = {
      detail: { ...detail, status: 'IN_PROGRESS' }, messages: [], history: [], suggestions: [],
      onPost: path => path === '/tickets/12/messages'
        ? reply(201, { id: 31, senderId: 7, senderType: 'AGENT', content: '您好', createdAt: '2026-12-01T12:00:00+08:00' })
        : undefined,
    }
    serve(backend)
    const { api } = setup(['AGENT'], 7)
    await api.load()
    api.content.value = '您好'
    await api.act('messages')
    expect(api.content.value).toBe('')
    expect(api.notice.value).toContain('回复已发送')
    const post = request.mock.calls.find(call => call[0] === '/tickets/12/messages' && call[1]?.method === 'POST')
    expect(JSON.parse(String(post?.[1]?.body))).toEqual({ content: '您好' })
  })

  it('服务端失败时保留正文并标记待核对，刷新后可核对为已发送', async () => {
    const backend: Backend = {
      detail: { ...detail, status: 'IN_PROGRESS' }, messages: [], history: [], suggestions: [],
      onPost: path => path === '/tickets/12/messages' ? reply(500, { detail: '服务器错误' }) : undefined,
    }
    serve(backend)
    const { api } = setup(['AGENT'], 7)
    await api.load()
    api.content.value = '您好'
    await api.act('messages')
    expect(api.content.value).toBe('您好')
    expect(api.uncertain.value?.text).toBe('您好')
    expect(api.notice.value).toContain('待核对')

    backend.messages = [{
      id: 31, senderId: 7, senderType: 'AGENT', content: '您好', createdAt: '2026-12-01T12:00:00+08:00',
    }]
    await api.load()
    expect(api.uncertain.value).toBeUndefined()
    expect(api.content.value).toBe('')
    expect(api.notice.value).toContain('发送成功')
  })

  it('未找到对应消息时保持待核对，不自动重发', async () => {
    const backend: Backend = {
      detail: { ...detail, status: 'IN_PROGRESS' }, messages: [], history: [], suggestions: [],
      onPost: path => path === '/tickets/12/messages' ? reply(503, { detail: '服务不可用' }) : undefined,
    }
    serve(backend)
    const { api } = setup(['AGENT'], 7)
    await api.load()
    api.content.value = '您好'
    await api.act('messages')
    const postCalls = request.mock.calls.filter(call => call[1]?.method === 'POST').length
    await api.load()
    expect(api.uncertain.value).toBeDefined()
    expect(request.mock.calls.filter(call => call[1]?.method === 'POST').length).toBe(postCalls)
  })

  it('409 冲突提示服务端说明并刷新为最新状态', async () => {
    const backend: Backend = {
      detail: { ...detail, status: 'IN_PROGRESS' }, messages: [], history: [], suggestions: [],
      onPost: path => path === '/tickets/12/messages'
        ? reply(409, { detail: '当前工单状态不允许发送回复' }) : undefined,
    }
    serve(backend)
    const { api } = setup(['AGENT'], 7)
    await api.load()
    api.content.value = '您好'
    await api.act('messages')
    expect(api.notice.value).toContain('当前工单状态不允许发送回复')
    expect(api.content.value).toBe('您好')
    expect(api.uncertain.value).toBeUndefined()
  })

  it('403 时复核当前用户角色', async () => {
    const backend: Backend = {
      detail: { ...detail, status: 'IN_PROGRESS' }, messages: [], history: [], suggestions: [],
      onPost: path => path === '/tickets/12/messages' ? reply(403, { detail: '无权限访问' }) : undefined,
    }
    serve(backend)
    const { api } = setup(['AGENT'], 7)
    await api.load()
    api.content.value = '您好'
    await api.act('messages')
    expect(vi.mocked(refreshCurrentUser)).toHaveBeenCalled()
  })
})

describe('AI 回复建议', () => {
  it('生成建议后可使用，并在放弃时记录反馈并恢复原文', async () => {
    const backend: Backend = {
      detail: { ...detail, status: 'IN_PROGRESS' }, messages: [], history: [], suggestions: [suggestion],
      onPost: path => {
        if (path === '/tickets/12/ai-suggestions') return reply(201, suggestion)
        if (path === '/ai-suggestions/3/feedback') {
          return reply(200, {
            suggestionId: 3, ticketId: 12, feedback: 'DISCARDED', feedbackAt: '2026-12-01T12:00:00+08:00', feedbackBy: 7,
          })
        }
        return undefined
      },
    }
    serve(backend)
    const { api } = setup(['AGENT'], 7)
    await api.load()
    await api.generate()
    expect(api.preview.value?.id).toBe(3)
    expect(api.suggestions.value).toHaveLength(1)

    api.useSuggestion(api.preview.value!)
    expect(api.content.value).toBe('您好，请提供报错截图。')
    expect(api.source.value?.id).toBe(3)

    await api.discardSuggestion()
    expect(api.content.value).toBe('')
    expect(api.source.value).toBeUndefined()
    const feedbackCall = request.mock.calls.find(call => call[0] === '/ai-suggestions/3/feedback')
    expect(JSON.parse(String(feedbackCall?.[1]?.body))).toEqual({ feedback: 'DISCARDED' })
  })

  it('已有反馈或已用于回复的建议不能再使用', async () => {
    serve({
      detail: { ...detail, status: 'IN_PROGRESS' },
      messages: [{ id: 31, senderId: 7, senderType: 'AGENT', content: '您好', createdAt: '2026-12-01T12:00:00+08:00', suggestionId: 3 }],
      history: [],
      suggestions: [{ ...suggestion, feedback: 'ADOPTED' }],
    })
    const { api } = setup(['AGENT'], 7)
    await api.load()
    api.useSuggestion({ ...suggestion, feedback: 'ADOPTED' } as never)
    expect(api.source.value).toBeUndefined()
    expect(api.suggestionIssue.value).toContain('已有反馈')
    api.useSuggestion(suggestion)
    expect(api.suggestionIssue.value).toContain('已用于正式回复')
    expect(api.usedSuggestionIds.value.has(3)).toBe(true)
  })

  it('未匹配资料时给出提示而不是错误', async () => {
    const noMatch = { ...suggestion, id: 4, result: 'NO_MATCH', content: null, citations: [] }
    const backend: Backend = {
      detail: { ...detail, status: 'IN_PROGRESS' }, messages: [], history: [], suggestions: [noMatch],
      onPost: path => path === '/tickets/12/ai-suggestions' ? reply(201, noMatch) : undefined,
    }
    serve(backend)
    const { api } = setup(['AGENT'], 7)
    await api.load()
    await api.generate()
    expect(api.suggestionHint.value).toContain('未找到')
    expect(api.suggestionIssue.value).toBe('')
  })
})
