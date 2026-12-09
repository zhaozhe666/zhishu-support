<script setup lang="ts">
import type { Tone } from '@/lib/labels'

defineProps<{ label: string; tone?: Tone }>()
</script>

<template>
  <span class="badge" :class="`badge--${tone ?? 'neutral'}`">{{ label }}</span>
</template>
