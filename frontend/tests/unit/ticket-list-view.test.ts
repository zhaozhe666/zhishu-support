import { nextTick } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', async () => {
  const { shallowRef } = await import('vue')
  return { session: shallowRef(null), authenticatedRequest: vi.fn(), refreshCurrentUser: vi.fn() }
})

import { authenticatedRequest, session, type NavEntry } from '@/auth'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import TicketListView from '@/views/TicketListView.vue'

const request = vi.mocked(authenticatedRequest)

const customerEntry: NavEntry = { role: 'CUSTOMER', path: '/tickets', title: '我的工单', description: '查看工单' }
const adminEntry: NavEntry = { role: 'ADMIN', path: '/admin', title: '工单管理', description: '指派客服' }

const ticket = {
  id: 12, ticketNo: 'TK-12', product: '知枢智能服务', category: 'FUNCTIONAL_ISSUE', categoryCustomName: null,
  title: '登录失败', priority: 'HIGH', status: 'PENDING_ASSIGNMENT', customerId: 5, assigneeId: null,
  createdAt: '2026-12-01T10:00:00+08:00', updatedAt: '2026-12-01T10:00:00+08:00',
}

function reply(status: number, body?: unknown) {
  return new Response(body === undefined ? null : JSON.stringify(body), {
    status, headers: { 'Content-Type': 'application/json' },
  })
}

async function open(entry: NavEntry, userId: number) {
  session.value = { id: 'session-1', user: { id: userId, username: 'tester', roles: [entry.role] } } as never
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: entry.path, component: { template: '<p>列表</p>' } },
      { path: `${entry.path}/:id`, component: { template: '<p>详情</p>' } },
    ],
  })
  await router.push(entry.path)
  await router.isReady()
  const wrapper = mount(TicketListView, { props: { entry }, global: { plugins: [router] } })
  return wrapper
}

beforeEach(() => {
  request.mockReset()
})

describe('工单列表', () => {
  it('读取中、空列表与有数据三种状态', async () => {
    let resolve: (value: Response) => void = () => {}
    request.mockReturnValue(new Promise<Response>(r => { resolve = r }))
    const wrapper = await open(customerEntry, 5)
    await nextTick()
    expect(wrapper.text()).toContain('正在读取工单')

    resolve(reply(200, { items: [], page: 1, size: 20, total: 0 }))
    await vi.waitFor(() => expect(wrapper.text()).toContain('暂无工单'))

    request.mockResolvedValue(reply(200, { items: [ticket], page: 1, size: 20, total: 1 }))
    await wrapper.findAll('button').find(button => button.text() === '刷新列表')!.trigger('click')
    await vi.waitFor(() => expect(wrapper.find('.ticket-row').exists()).toBe(true))
    expect(wrapper.find('.ticket-row__no').text()).toBe('TK-12')
    expect(wrapper.find('.ticket-row__title').text()).toBe('登录失败')
    expect(wrapper.find('.ticket-row__badges').text()).toContain('待分配')
    expect(wrapper.find('.ticket-row__link').attributes('href')).toBe('/tickets/12')
    expect(wrapper.text()).toContain('共 1 张工单')
  })

  it('读取失败时显示错误并可重试', async () => {
    request.mockRejectedValue(new (await import('@/api')).ApiError(500, '服务器错误', null))
    const wrapper = await open(customerEntry, 5)
    await vi.waitFor(() => expect(wrapper.find('[role="alert"]').text()).toContain('服务暂时不可用'))
    request.mockResolvedValue(reply(200, { items: [], page: 1, size: 20, total: 0 }))
    await wrapper.findAll('button').find(button => button.text() === '重新读取')!.trigger('click')
    await vi.waitFor(() => expect(wrapper.text()).toContain('暂无工单'))
  })

  it('管理员可打开指派面板并完成指派', async () => {
    request.mockImplementation(async (path: string, options?: RequestInit) => {
      if (path === '/tickets?page=1&size=20') return reply(200, { items: [ticket], page: 1, size: 20, total: 1 })
      if (path === '/users/assignable-agents') {
        return reply(200, [{ id: 7, username: 'agent01', openTicketCount: 2 }])
      }
      if (path === '/tickets/12/assign' && options?.method === 'POST') {
        return reply(200, { ...ticket, status: 'PENDING', assigneeId: 7 })
      }
      throw new Error(`未预期的请求：${path}`)
    })
    const wrapper = await open(adminEntry, 1)
    await vi.waitFor(() => expect(wrapper.find('.ticket-row').exists()).toBe(true))
    const dialog = mount(ConfirmDialog, { attachTo: document.body })

    await wrapper.findAll('button').find(button => button.text() === '指派')!.trigger('click')
    await vi.waitFor(() => expect(wrapper.find('.assign-panel__agent').exists()).toBe(true))
    expect(wrapper.find('.assign-panel__name').text()).toBe('agent01')
    expect(wrapper.find('.assign-panel__meta').text()).toContain('未关闭 2 单')

    await wrapper.find('input[type="radio"]').setValue()
    await wrapper.find('form.assign-panel').trigger('submit.prevent')
    await nextTick()
    expect(dialog.find('#confirm-message').text()).toContain('agent01')
    await dialog.find('.btn--primary').trigger('click')

    await vi.waitFor(() => expect(wrapper.find('.ticket-row__badges').text()).toContain('待处理'))
    expect(wrapper.find('.ticket-row__meta').text()).toContain('负责人：客服 #7')
    const assignCall = request.mock.calls.find(call => call[0] === '/tickets/12/assign')
    expect(JSON.parse(String(assignCall?.[1]?.body))).toEqual({ assigneeId: 7 })
    dialog.unmount()
  })

  it('客户列表不显示指派入口', async () => {
    request.mockResolvedValue(reply(200, { items: [ticket], page: 1, size: 20, total: 1 }))
    const wrapper = await open(customerEntry, 5)
    await vi.waitFor(() => expect(wrapper.find('.ticket-row').exists()).toBe(true))
    expect(wrapper.findAll('button').some(button => button.text() === '指派')).toBe(false)
  })
})
