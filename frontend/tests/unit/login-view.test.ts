import { createMemoryHistory, createRouter } from 'vue-router'
import { mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', async () => {
  const { shallowRef } = await import('vue')
  return {
    session: shallowRef(null),
    loginNotice: shallowRef(''),
    logoutState: shallowRef('idle'),
    defaultPath: () => '/tickets',
    login: vi.fn(async () => {}),
  }
})

import { login, session } from '@/auth'
import LoginView from '@/views/LoginView.vue'

const loginMock = vi.mocked(login)

function mountLogin() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: LoginView },
      { path: '/tickets', component: { template: '<p>工单列表</p>' } },
      { path: '/agent', component: { template: '<p>待办</p>' } },
    ],
  })
  return router
}

async function open() {
  const router = mountLogin()
  await router.push('/login')
  await router.isReady()
  const wrapper = mount(LoginView, { global: { plugins: [router] } })
  return { router, wrapper }
}

beforeEach(() => {
  loginMock.mockReset()
  session.value = null
})

describe('登录页', () => {
  it('空表单给出字段级提示且不请求后端', async () => {
    const { wrapper } = await open()
    await wrapper.find('form').trigger('submit.prevent')
    expect(wrapper.find('#username-issue').text()).toContain('请填写用户名')
    expect(wrapper.find('#password-issue').text()).toContain('请填写密码')
    expect(loginMock).not.toHaveBeenCalled()
  })

  it('密码超过 72 个 UTF-8 字节时阻止提交', async () => {
    const { wrapper } = await open()
    await wrapper.find('#username').setValue('customer01')
    await wrapper.find('#password').setValue('密'.repeat(25))
    await wrapper.find('form').trigger('submit.prevent')
    expect(wrapper.find('#password-issue').text()).toContain('72')
    expect(loginMock).not.toHaveBeenCalled()
  })

  it('登录成功后进入角色默认入口', async () => {
    loginMock.mockImplementation(async () => {
      session.value = { id: 'session-1', user: { id: 5, username: 'customer01', roles: ['CUSTOMER'] } } as never
    })
    const { router, wrapper } = await open()
    await wrapper.find('#username').setValue('  customer01  ')
    await wrapper.find('#password').setValue('Passw0rd!')
    await wrapper.find('form').trigger('submit.prevent')
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe('/tickets'))
    expect(loginMock).toHaveBeenCalledWith('customer01', 'Passw0rd!', expect.any(AbortSignal))
    expect((wrapper.find('#password').element as HTMLInputElement).value).toBe('')
  })

  it('凭证错误时展示服务端提示并清空密码', async () => {
    const { ApiError } = await import('@/api')
    loginMock.mockRejectedValue(new ApiError(401, '用户名或密码错误', null))
    const { wrapper } = await open()
    await wrapper.find('#username').setValue('customer01')
    await wrapper.find('#password').setValue('wrong')
    await wrapper.find('form').trigger('submit.prevent')
    await vi.waitFor(() => expect(wrapper.find('[role="alert"]').text()).toContain('用户名或密码错误'))
    expect((wrapper.find('#username').element as HTMLInputElement).value).toBe('customer01')
    expect((wrapper.find('#password').element as HTMLInputElement).value).toBe('')
  })
})
