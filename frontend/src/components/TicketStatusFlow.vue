<script setup lang="ts">
import { computed } from 'vue'
import { ticketStatuses, ticketStatusLabels, type TicketStatus } from '@/lib/labels'

const props = defineProps<{ status: TicketStatus }>()
const currentIndex = computed(() => ticketStatuses.indexOf(props.status))
</script>

<template>
  <ol class="flow" aria-label="工单状态进度">
    <li v-for="(code, index) in ticketStatuses" :key="code" class="flow__step"
      :class="{ 'is-done': index < currentIndex, 'is-current': index === currentIndex }"
      :aria-current="index === currentIndex ? 'step' : undefined">
      <span class="flow__dot" aria-hidden="true" />
      <span class="flow__label">{{ ticketStatusLabels[code] }}</span>
    </li>
  </ol>
</template>
