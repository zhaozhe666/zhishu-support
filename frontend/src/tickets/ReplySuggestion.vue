<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { ApiError } from '../api'
import { generateSuggestion, type GeneratedSuggestion } from './tickets'

const props = defineProps<{ ticketId: number; disabled: boolean; sourceId?: number }>()
const emit = defineEmits<{
  use: [draft: GeneratedSuggestion]
  discard: []
  refresh: []
}>()
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())
const generating = ref(false)
const preview = ref<GeneratedSuggestion>()
const hint = ref('')

async function generate() {
  if (props.disabled || generating.value) return
  generating.value = true
  hint.value = ''
  preview.value = undefined
  try {
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(60_000)])
    const draft = await generateSuggestion(props.ticketId, signal)
    if (controller.signal.aborted) return
    if (draft.result === 'GENERATED') preview.value = draft
    else hint.value = '未找到与这张工单匹配的资料，可继续手写回复。'
  } catch (error) {
    if (controller.signal.aborted) return
    if (error instanceof ApiError && [403, 404, 409].includes(error.status)) {
      hint.value = error.message
      emit('refresh')
    } else {
      hint.value = '建议服务暂不可用，可继续手写回复，或稍后重新生成。'
    }
  } finally {
    generating.value = false
  }
}
</script>

<template>
  <div class="reply-suggestion">
    <button type="button" class="secondary" :disabled="disabled || generating" @click="generate">
      {{ generating ? '正在生成建议…' : '生成建议' }}
    </button>
    <p v-if="hint" role="status">{{ hint }}</p>
    <template v-if="preview">
      <h3>建议草稿</h3>
      <p class="answer">{{ preview.content }}</p>
      <div class="sources">
        <h3>内部出处</h3>
        <ol>
          <li v-for="citation in preview.citations" :key="citation.order">
            <strong>{{ citation.documentName }}</strong>
            <span v-if="citation.headingPath.length"> · {{ citation.headingPath.join(' / ') }}</span>
            <span v-if="citation.pageNumber != null"> · 第 {{ citation.pageNumber }} 页</span>
            <p class="answer">{{ citation.excerpt }}</p>
          </li>
        </ol>
      </div>
      <button v-if="sourceId !== preview.id" type="button" class="secondary" :disabled="disabled" @click="emit('use', preview)">使用建议</button>
    </template>
    <button v-if="sourceId != null" type="button" class="secondary" :disabled="disabled" @click="emit('discard')">放弃建议，恢复手写</button>
  </div>
</template>

<style scoped>
.reply-suggestion { display: grid; gap: 10px; }
.reply-suggestion button { justify-self: start; }
.reply-suggestion h3, .reply-suggestion p, .sources { margin: 0; }
.reply-suggestion h3 { font-size: 15px; }
.sources ol { margin: 8px 0 0; padding-inline-start: 20px; }
.sources li + li { margin-top: 8px; }
</style>
