import { defineComponent } from 'vue'
import { mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', async () => {
  const { shallowRef } = await import('vue')
  return { session: shallowRef(null), authenticatedRequest: vi.fn(), refreshCurrentUser: vi.fn() }
})

import { authenticatedRequest, session } from '@/auth'
import { useAssistant } from '@/composables/useAssistant'
import { checked, respond } from './helpers'

const request = vi.mocked(authenticatedRequest)

function setup() {
  session.value = { id: 'session-1', user: { id: 5, username: 'customer', roles: ['CUSTOMER'] } } as never
  const holder: { api?: ReturnType<typeof useAssistant> } = {}
  const wrapper = mount(defineComponent({
    setup() {
      holder.api = useAssistant()
      return () => null
    },
  }))
  return { wrapper, api: holder.api! }
}

function serveOnce(status: number, body?: unknown, headers: Record<string, string> = {}) {
  request.mockImplementation(async () => await checked(respond(status, body, headers)))
}

function bodyOf(path: string) {
  const call = request.mock.calls.filter(item => item[0] === path).at(-1)
  return JSON.parse(String(call?.[1]?.body ?? '{}'))
}

beforeEach(() => {
  request.mockReset()
})

describe('在线问答会话', () => {
  it('首次提问不携带会话 ID，答复后建立会话并清空输入', async () => {
    serveOnce(200, {
      result: 'ANSWERED', answer: '请在个人中心重置密码。',
      sources: [{ documentName: '账号手册.pdf', headingPath: ['重置密码'], pageNumber: 2 }],
      message: null, conversationId: 'conv-1',
    })
    const { api } = setup()
    api.draft.value = '如何重置密码？'
    await api.send()
    expect(bodyOf('/customer-assistant/conversations/messages')).toEqual({ question: '如何重置密码？' })
    expect(api.turns.value).toHaveLength(1)
    expect(api.turns.value[0].reply?.result).toBe('ANSWERED')
    expect(api.turns.value[0].reply?.sources).toHaveLength(1)
    expect(api.conversationId.value).toBe('conv-1')
    expect(api.draft.value).toBe('')
  })

  it('追问会携带会话 ID', async () => {
    serveOnce(200, { result: 'ANSWERED', answer: '可以。', sources: [], message: null, conversationId: 'conv-1' })
    const { api } = setup()
    api.draft.value = '第一个问题'
    await api.send()
    api.draft.value = '追问'
    await api.send()
    expect(bodyOf('/customer-assistant/conversations/messages').conversationId).toBe('conv-1')
    expect(api.turns.value).toHaveLength(2)
  })

  it('无匹配时保留轮次供用户转工单', async () => {
    serveOnce(200, {
      result: 'NO_MATCH', answer: '', sources: [], message: '现有资料无法回答该问题', conversationId: 'conv-1',
    })
    const { api } = setup()
    api.draft.value = '发票怎么开？'
    await api.send()
    expect(api.turns.value[0].reply?.result).toBe('NO_MATCH')
    expect(api.turns.value[0].reply?.message).toContain('无法回答')
    expect(api.turns.value[0].error).toBeUndefined()
  })

  it('限流时进入等待并阻止继续发送', async () => {
    serveOnce(429, { detail: '提问过于频繁' }, { 'Retry-After': '5' })
    const { wrapper, api } = setup()
    api.draft.value = '问题'
    await api.send()
    expect(api.waitSeconds.value).toBeGreaterThan(0)
    expect(api.turns.value[0].error).toContain('上限')
    const calls = request.mock.calls.length
    await api.send()
    expect(request.mock.calls.length).toBe(calls)
    wrapper.unmount()
  })

  it('会话失效时保留输入并要求重新开始', async () => {
    serveOnce(404, { detail: '会话不存在或已过期' })
    const { api } = setup()
    api.draft.value = '问题'
    await api.send()
    expect(api.expired.value).toBe(true)
    expect(api.draft.value).toBe('问题')
    const calls = request.mock.calls.length
    await api.send()
    expect(request.mock.calls.length).toBe(calls)
    api.restart()
    expect(api.expired.value).toBe(false)
    expect(api.turns.value).toHaveLength(0)
    expect(api.draft.value).toBe('问题')
  })

  it('服务异常时标记结果待核对，且只有用户明确操作才重发', async () => {
    serveOnce(500, { detail: '服务器错误' })
    const { api } = setup()
    api.draft.value = '问题'
    await api.send()
    expect(api.turns.value[0].uncertain).toBe(true)
    expect(api.turns.value[0].error).toContain('服务暂时不可用')
    const calls = request.mock.calls.length
    await api.send(api.turns.value[0])
    expect(request.mock.calls.length).toBe(calls + 1)
    expect(api.turns.value).toHaveLength(1)
  })

  it('结束会话成功后清空问答记录，失败时保留并提示', async () => {
    serveOnce(200, { result: 'ANSWERED', answer: '答复', sources: [], message: null, conversationId: 'conv-1' })
    const { api } = setup()
    api.draft.value = '问题'
    await api.send()
    serveOnce(500, { detail: '服务器错误' })
    expect(await api.end()).toBe(false)
    expect(api.endError.value).toContain('服务暂时不可用')
    expect(api.turns.value).toHaveLength(1)

    serveOnce(204)
    expect(await api.end()).toBe(true)
    expect(api.turns.value).toHaveLength(0)
    expect(api.conversationId.value).toBe('')
  })
})
