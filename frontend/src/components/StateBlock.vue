<script setup lang="ts">
withDefaults(defineProps<{
  tone?: 'loading' | 'empty' | 'error' | 'info' | 'warning'
  title?: string
  message?: string
}>(), { tone: 'info' })
</script>

<template>
  <div class="state" :class="`state--${tone}`" :role="tone === 'error' ? 'alert' : 'status'">
    <p v-if="title" class="state__title">{{ title }}</p>
    <p v-if="message" class="state__message">{{ message }}</p>
    <slot />
  </div>
</template>
