<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
import { settleConfirm, useConfirmRequest } from '@/lib/feedback'

const request = useConfirmRequest()
const dialog = ref<HTMLElement>()
const confirmButton = ref<HTMLButtonElement>()
let previouslyFocused: HTMLElement | null = null

watch(request, async current => {
  if (current) {
    previouslyFocused = document.activeElement instanceof HTMLElement ? document.activeElement : null
    await nextTick()
    confirmButton.value?.focus()
  } else {
    previouslyFocused?.focus()
    previouslyFocused = null
  }
})

function focusable(): HTMLElement[] {
  if (!dialog.value) return []
  return [...dialog.value.querySelectorAll<HTMLElement>('button:not([disabled]), [href], input, select, textarea, [tabindex]:not([tabindex="-1"])')]
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') {
    event.preventDefault()
    settleConfirm(false)
    return
  }
  if (event.key !== 'Tab') return
  const elements = focusable()
  if (!elements.length) return
  const first = elements[0]
  const last = elements[elements.length - 1]
  if (event.shiftKey && document.activeElement === first) {
    event.preventDefault()
    last.focus()
  } else if (!event.shiftKey && document.activeElement === last) {
    event.preventDefault()
    first.focus()
  }
}
</script>

<template>
  <div v-if="request" class="modal" @keydown="onKeydown">
    <div class="modal__backdrop" @click="settleConfirm(false)" />
    <div ref="dialog" class="modal__panel" role="dialog" aria-modal="true" aria-labelledby="confirm-title"
      aria-describedby="confirm-message">
      <h2 id="confirm-title" class="modal__title">{{ request.title }}</h2>
      <p id="confirm-message" class="modal__message">{{ request.message }}</p>
      <div class="modal__actions">
        <button type="button" class="btn btn--secondary" @click="settleConfirm(false)">
          {{ request.cancelLabel ?? '取消' }}
        </button>
        <button ref="confirmButton" type="button" class="btn"
          :class="request.tone === 'danger' ? 'btn--danger' : 'btn--primary'" @click="settleConfirm(true)">
          {{ request.confirmLabel ?? '确认' }}
        </button>
      </div>
    </div>
  </div>
</template>
