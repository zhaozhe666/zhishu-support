import { reactive, watch } from 'vue'
import { session } from '../auth'
import type { TicketFields } from './tickets'

interface TicketDraft {
  key: number
  origin: '/assistant' | '/tickets'
  fields: TicketFields
  state: 'editing' | 'sending' | 'uncertain'
  attemptedAt: string
}

export const drafts = reactive(new Map<number, TicketDraft>())
let nextKey = 1
watch(session, () => drafts.clear(), { flush: 'sync' })

export function newDraft(origin: TicketDraft['origin'], description = '') {
  const key = nextKey++
  drafts.set(key, {
    key, origin, state: 'editing', attemptedAt: '',
    fields: { product: '', category: '', categoryCustomName: '', title: '', description, priority: 'MEDIUM' },
  })
  return key
}

export function discardEditable(key: number) {
  if (drafts.get(key)?.state === 'editing') drafts.delete(key)
}

export function formRoute(key: number) {
  return { name: 'ticket-form', params: { key } }
}
