import { reactive, watch } from 'vue'
import { session } from '@/auth'
import type { TicketFormFields } from '@/api/tickets'

export type DraftState = 'editing' | 'sending' | 'uncertain'

export interface TicketDraft {
  key: number
  origin: '/assistant' | '/tickets'
  fields: TicketFormFields
  state: DraftState
  /** 最近一次提交时间，用于在工单列表中核对可能已经创建的工单。 */
  attemptedAt: string
}

const drafts = reactive(new Map<number, TicketDraft>())
let nextKey = 1

// 账号变化时丢弃全部草稿，避免把上一位用户的内容带给下一位。
watch(session, () => drafts.clear(), { flush: 'sync' })

export function newDraft(origin: TicketDraft['origin'], description = ''): number {
  const key = nextKey++
  drafts.set(key, {
    key,
    origin,
    state: 'editing',
    attemptedAt: '',
    fields: { product: '', category: '', categoryCustomName: '', title: '', description, priority: 'MEDIUM' },
  })
  return key
}

export function getDraft(key: number): TicketDraft | undefined {
  return drafts.get(key)
}

export function discardEditable(key: number): void {
  if (drafts.get(key)?.state === 'editing') drafts.delete(key)
}

export function uncertainDrafts(): TicketDraft[] {
  return [...drafts.values()].filter(draft => draft.state === 'uncertain')
}

export function formRoute(key: number) {
  return { path: `/tickets/new/${key}` }
}

export function clearDraft(key: number): void {
  drafts.delete(key)
}
