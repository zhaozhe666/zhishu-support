<script setup lang="ts">
import type { TicketHistoryEntry } from '@/api/tickets'
import { formatDateTime } from '@/lib/format'
import { changeTypeLabels, operatorSourceLabels, ticketStatusLabels, type TicketStatus } from '@/lib/labels'

defineProps<{ entries: TicketHistoryEntry[] }>()

function describeValue(entry: TicketHistoryEntry, value: string | null): string {
  if (value === null || value === '') return entry.changeType === 'ASSIGNEE' ? '未指派' : '—'
  if (entry.changeType === 'STATUS') {
    return ticketStatusLabels[value as TicketStatus] ?? value
  }
  return `用户 #${value}`
}
</script>

<template>
  <ol v-if="entries.length" class="timeline">
    <li v-for="entry in entries" :key="entry.id" class="timeline__item">
      <div class="timeline__meta">
        <span class="timeline__type">{{ changeTypeLabels[entry.changeType] ?? entry.changeType }}</span>
        <span>{{ operatorSourceLabels[entry.operatorSource] ?? entry.operatorSource }}</span>
        <span v-if="entry.operatorId !== null">操作者 #{{ entry.operatorId }}</span>
        <time :datetime="entry.createdAt">{{ formatDateTime(entry.createdAt) }}</time>
      </div>
      <p class="timeline__change">
        {{ describeValue(entry, entry.beforeValue) }}
        <span aria-hidden="true">→</span>
        {{ describeValue(entry, entry.afterValue) }}
      </p>
      <p v-if="entry.remark" class="timeline__remark">{{ entry.remark }}</p>
    </li>
  </ol>
  <p v-else class="muted">暂无变更记录。</p>
</template>
