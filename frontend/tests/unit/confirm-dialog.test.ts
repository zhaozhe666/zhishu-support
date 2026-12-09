import { nextTick } from 'vue'
import { mount } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import { confirmDialog, useConfirmRequest } from '@/lib/feedback'

describe('二次确认弹窗', () => {
  it('确认按钮返回 true，取消返回 false', async () => {
    const wrapper = mount(ConfirmDialog, { attachTo: document.body })
    const confirmed = confirmDialog({ title: '关闭工单', message: '关闭后不可重新打开。', confirmLabel: '关闭工单', tone: 'danger' })
    await nextTick()
    const dialog = wrapper.find('[role="dialog"]')
    expect(dialog.exists()).toBe(true)
    expect(dialog.attributes('aria-modal')).toBe('true')
    expect(wrapper.find('.btn--danger').exists()).toBe(true)
    await vi.waitFor(() => expect(document.activeElement).toBe(wrapper.find('.btn--danger').element))
    await wrapper.find('.btn--danger').trigger('click')
    await expect(confirmed).resolves.toBe(true)
    expect(useConfirmRequest().value).toBeNull()
    wrapper.unmount()
  })

  it('Esc 与遮罩点击等同取消', async () => {
    const wrapper = mount(ConfirmDialog, { attachTo: document.body })
    const first = confirmDialog({ title: '结束会话', message: '记录会清空。' })
    await nextTick()
    await wrapper.find('.modal').trigger('keydown', { key: 'Escape' })
    await expect(first).resolves.toBe(false)

    const second = confirmDialog({ title: '结束会话', message: '记录会清空。' })
    await nextTick()
    await wrapper.find('.modal__backdrop').trigger('click')
    await expect(second).resolves.toBe(false)
    wrapper.unmount()
  })

  it('连续发起确认时，旧的等待被取消', async () => {
    const wrapper = mount(ConfirmDialog, { attachTo: document.body })
    const first = confirmDialog({ title: 'A', message: 'a' })
    const second = confirmDialog({ title: 'B', message: 'b' })
    await nextTick()
    expect(wrapper.find('#confirm-title').text()).toBe('B')
    await expect(first).resolves.toBe(false)
    await wrapper.find('.btn--secondary').trigger('click')
    await expect(second).resolves.toBe(false)
    wrapper.unmount()
  })
})
