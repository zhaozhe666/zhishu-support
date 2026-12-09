<script setup lang="ts">
import { dismissToast, useToasts } from '@/lib/feedback'

const toasts = useToasts()
</script>

<template>
  <div class="toasts" aria-live="polite">
    <div v-for="toast in toasts" :key="toast.id" class="toast" :class="`toast--${toast.tone}`" role="status">
      <span class="toast__message">{{ toast.message }}</span>
      <button type="button" class="toast__close" aria-label="关闭提示" @click="dismissToast(toast.id)">×</button>
    </div>
  </div>
</template>
