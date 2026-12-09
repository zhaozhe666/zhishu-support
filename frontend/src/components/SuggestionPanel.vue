<script setup lang="ts">
import type { Suggestion, SuggestionCitation } from '@/api/tickets'
import { formatDateTime, formatScore } from '@/lib/format'
import {
  suggestionFeedbackLabels, suggestionFeedbackTones, suggestionResultLabels, type SuggestionFeedback,
} from '@/lib/labels'

const props = defineProps<{
  suggestions: Suggestion[]
  total: number
  preview?: Suggestion
  sourceId?: number
  hint?: string
  issue?: string
  generating?: boolean
  disabled?: boolean
  canGenerate: boolean
  usedIds: Set<number>
}>()

const emit = defineEmits<{
  generate: []
  use: [suggestion: Suggestion]
  unlink: []
  discard: []
  refresh: []
}>()

function feedbackTone(feedback: SuggestionFeedback | null) {
  return feedback ? suggestionFeedbackTones[feedback] : 'neutral'
}

function canUse(suggestion: Suggestion): boolean {
  return suggestion.result === 'GENERATED' && !!suggestion.content && !suggestion.feedback
    && !props.usedIds.has(suggestion.id) && suggestion.id !== props.sourceId
}

function citationLabel(citation: SuggestionCitation): string {
  const parts = [citation.documentName]
  if (citation.headingPath?.length) parts.push(citation.headingPath.join(' / '))
  if (citation.pageNumber != null) parts.push(`第 ${citation.pageNumber} 页`)
  return parts.join(' · ')
}
</script>

<template>
  <section class="suggestions" aria-labelledby="suggestion-heading">
    <div class="suggestions__header">
      <h3 id="suggestion-heading">AI 回复建议</h3>
      <button type="button" class="btn btn--secondary" :disabled="disabled || generating || !canGenerate"
        @click="emit('generate')">
        {{ generating ? '正在生成建议…' : '生成建议' }}
      </button>
    </div>
    <p v-if="!canGenerate" class="muted">开始处理后可为这张工单生成回复建议。</p>
    <p v-if="hint" class="notice notice--info" role="status">{{ hint }}</p>
    <p v-if="issue" class="notice notice--error" role="alert">
      <span>{{ issue }}</span>
      <button type="button" class="btn btn--quiet" :disabled="disabled" @click="emit('refresh')">刷新建议历史</button>
    </p>

    <div v-if="sourceId" class="notice notice--info">
      <span>编辑器已关联建议 #{{ sourceId }}，发送回复时会一并记录采纳情况。</span>
      <span class="suggestions__actions">
        <button type="button" class="btn btn--quiet" :disabled="disabled" @click="emit('unlink')">取消关联</button>
        <button type="button" class="btn btn--secondary" :disabled="disabled || generating" @click="emit('discard')">
          放弃建议并恢复原文
        </button>
      </span>
    </div>

    <article v-if="preview && preview.result === 'GENERATED'" class="suggestions__preview">
      <h4>建议草稿 #{{ preview.id }}</h4>
      <p class="suggestions__content">{{ preview.content }}</p>
      <h4>内部出处</h4>
      <ol class="citations">
        <li v-for="citation in preview.citations" :key="citation.order">
          <p class="citations__label">
            {{ citationLabel(citation) }}
            <span class="citations__score">相似度 {{ formatScore(citation.score) }}</span>
          </p>
          <p class="citations__excerpt">{{ citation.excerpt }}</p>
        </li>
      </ol>
      <button v-if="canUse(preview)" type="button" class="btn btn--primary" :disabled="disabled"
        @click="emit('use', preview)">
        使用建议
      </button>
    </article>

    <details class="suggestions__history">
      <summary>建议历史（{{ total }} 条）</summary>
      <p v-if="!suggestions.length" class="muted">还没有生成过建议。</p>
      <ol v-else class="suggestions__list">
        <li v-for="suggestion in suggestions" :key="suggestion.id" class="suggestions__item">
          <div class="suggestions__meta">
            <span>#{{ suggestion.id }}</span>
            <time :datetime="suggestion.createdAt">{{ formatDateTime(suggestion.createdAt) }}</time>
            <span class="badge" :class="`badge--${suggestion.result === 'GENERATED' ? 'success' : 'muted'}`">
              {{ suggestionResultLabels[suggestion.result] }}
            </span>
            <span v-if="suggestion.feedback" class="badge" :class="`badge--${feedbackTone(suggestion.feedback)}`">
              {{ suggestionFeedbackLabels[suggestion.feedback] }}
            </span>
            <span v-if="usedIds.has(suggestion.id)" class="badge badge--muted">已用于正式回复</span>
          </div>
          <p v-if="suggestion.content" class="suggestions__content">{{ suggestion.content }}</p>
          <p v-else class="muted">未匹配到可用资料。</p>
          <details v-if="suggestion.citations.length" class="suggestions__citations">
            <summary>查看出处（{{ suggestion.citations.length }} 条）</summary>
            <ol class="citations">
              <li v-for="citation in suggestion.citations" :key="citation.order">
                <p class="citations__label">
                  {{ citationLabel(citation) }}
                  <span class="citations__score">相似度 {{ formatScore(citation.score) }}</span>
                </p>
                <p class="citations__excerpt">{{ citation.excerpt }}</p>
              </li>
            </ol>
          </details>
          <button v-if="canUse(suggestion)" type="button" class="btn btn--secondary" :disabled="disabled"
            @click="emit('use', suggestion)">
            使用这条建议
          </button>
        </li>
      </ol>
    </details>
  </section>
</template>
