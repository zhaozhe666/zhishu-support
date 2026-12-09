<script setup lang="ts">
import type { TicketMessage } from '@/api/tickets'
import { formatDateTime } from '@/lib/format'
import { senderTypeLabels } from '@/lib/labels'

defineProps<{ messages: TicketMessage[]; currentUserId: number; showSuggestionId?: boolean }>()
</script>

<template>
  <ol v-if="messages.length" class="thread">
    <li v-for="message in messages" :key="message.id" class="thread__item"
      :class="{ 'is-mine': message.senderId === currentUserId }">
      <div class="thread__meta">
        <span class="thread__sender">{{ senderTypeLabels[message.senderType] ?? message.senderType }}</span>
        <span v-if="message.senderId === currentUserId" class="thread__me">（我）</span>
        <time :datetime="message.createdAt">{{ formatDateTime(message.createdAt) }}</time>
        <span v-if="showSuggestionId && message.suggestionId" class="badge badge--muted">
          关联建议 #{{ message.suggestionId }}
        </span>
      </div>
      <p class="thread__content">{{ message.content }}</p>
    </li>
  </ol>
  <p v-else class="muted">暂无正式消息。</p>
</template>
