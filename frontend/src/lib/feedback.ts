import { ref, shallowRef } from 'vue'

export type ToastTone = 'success' | 'info' | 'warning' | 'error'

export interface Toast {
  id: number
  tone: ToastTone
  message: string
}

export interface ConfirmRequest {
  title: string
  message: string
  confirmLabel?: string
  cancelLabel?: string
  tone?: 'primary' | 'danger'
}

const toasts = ref<Toast[]>([])
let nextToastId = 1

export function useToasts() {
  return toasts
}

export function notify(message: string, tone: ToastTone = 'success', duration = 6000): void {
  const id = nextToastId++
  toasts.value = [...toasts.value, { id, tone, message }]
  if (duration > 0) setTimeout(() => dismissToast(id), duration)
}

export function dismissToast(id: number): void {
  toasts.value = toasts.value.filter(toast => toast.id !== id)
}

const pending = shallowRef<ConfirmRequest | null>(null)
let resolver: ((confirmed: boolean) => void) | null = null

export function useConfirmRequest() {
  return pending
}

/** 二次确认；返回 true 表示用户明确确认。取消或按 Esc 等同于未确认。 */
export function confirmDialog(request: ConfirmRequest): Promise<boolean> {
  if (resolver) resolver(false)
  pending.value = request
  return new Promise<boolean>(resolve => { resolver = resolve })
}

export function settleConfirm(confirmed: boolean): void {
  const current = resolver
  resolver = null
  pending.value = null
  current?.(confirmed)
}
