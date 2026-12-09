<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import PageHeader from '@/components/PageHeader.vue'
import { useAssistant, type AssistantTurn } from '@/composables/useAssistant'
import { formRoute, newDraft } from '@/composables/useTicketDrafts'
import { DEFAULT_MAX_QUESTION_LENGTH } from '@/api/assistant'
import { confirmDialog, notify } from '@/lib/feedback'

const router = useRouter()
const {
  turns, draft, conversationId, busy, expired, endError, inputIssue, waitSeconds, questionLength, lengthWarning,
  send, end, restart,
} = useAssistant()

const lastTurn = computed(() => turns.value.at(-1))
const retrying = computed(() => !!lastTurn.value?.error && draft.value === lastTurn.value.question)

function openTicket(turn: AssistantTurn) {
  void router.push(formRoute(newDraft('/assistant', turn.question)))
}

async function confirmEnd() {
  const confirmed = await confirmDialog({
    title: '结束会话',
    message: '结束后本次问答记录会清空，之后可以重新提问。确定结束吗？',
    confirmLabel: '结束会话',
    tone: 'danger',
  })
  if (!confirmed) return
  if (await end()) notify('会话已结束。', 'info')
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    void send()
  }
}
</script>

<template>
  <div class="assistant">
    <PageHeader :title="turns.length ? '在线客服' : '有什么可以帮您？'"
      description="我们先从知识库查找答案；资料不足时可以提交工单，由客服人工处理。">
      <template #actions>
        <button v-if="conversationId && !expired" type="button" class="btn btn--secondary" :disabled="!!busy"
          @click="confirmEnd">
          {{ busy === 'ending' ? '正在结束…' : '结束会话' }}
        </button>
      </template>
    </PageHeader>

    <p v-if="endError" class="notice notice--error" role="alert">{{ endError }}</p>

    <ol v-if="turns.length" class="turns" aria-label="问答记录">
      <li v-for="turn in turns" :key="turn.number" class="panel turn">
        <header class="turn__header">
          <h2>问题 {{ turn.number }}</h2>
        </header>
        <p class="turn__question">{{ turn.question }}</p>

        <div v-if="turn.reply?.result === 'ANSWERED'" class="turn__answer">
          <h3>答复</h3>
          <p class="prose">{{ turn.reply.answer }}</p>
          <div v-if="turn.reply.sources.length" class="sources">
            <h3>出处</h3>
            <ul>
              <li v-for="(source, index) in turn.reply.sources" :key="index">
                <span class="sources__name">{{ source.documentName }}</span>
                <span v-if="source.headingPath?.length"> · {{ source.headingPath.join(' / ') }}</span>
                <span v-if="source.pageNumber != null"> · 第 {{ source.pageNumber }} 页</span>
              </li>
            </ul>
          </div>
        </div>

        <p v-else-if="turn.reply?.result === 'NO_MATCH'" class="turn__message" role="status">
          {{ turn.reply.message || '现有资料无法回答这个问题，请提交工单获取人工帮助。' }}
        </p>

        <div v-else-if="turn.error" class="turn__message" role="alert">
          <p class="notice notice--error">{{ turn.error }}</p>
          <p v-if="turn.uncertain" class="muted">
            发送结果待核对：重新发送会在同一会话中再次提问；也可以结束会话后重新开始。
          </p>
        </div>

        <p v-else class="turn__message muted" role="status">正在查找答案…</p>

        <div v-if="turn.reply?.result === 'NO_MATCH' || turn.error" class="turn__actions">
          <button type="button" class="btn btn--secondary" @click="openTicket(turn)">提交工单</button>
          <button v-if="turn.error && !expired" type="button" class="btn btn--quiet" :disabled="!!busy || waitSeconds > 0"
            @click="send(turn)">
            重新发送
          </button>
        </div>
      </li>
    </ol>

    <form class="panel composer" @submit.prevent="send()">
      <label for="assistant-question">{{ conversationId && !expired ? '继续追问' : '您的问题' }}</label>
      <textarea id="assistant-question" v-model="draft" rows="4" :readonly="!!busy"
        :aria-describedby="inputIssue ? 'assistant-issue' : 'assistant-hint'" @keydown="onKeydown" />
      <p id="assistant-hint" class="composer__hint muted">
        按 Enter 发送，Shift + Enter 换行；已输入 {{ questionLength }} / {{ DEFAULT_MAX_QUESTION_LENGTH }} 字。
      </p>
      <p v-if="lengthWarning" class="notice notice--warning" role="status">{{ lengthWarning }}</p>
      <p v-if="inputIssue" id="assistant-issue" class="notice notice--error" role="alert">{{ inputIssue }}</p>
      <div class="form-actions">
        <span v-if="waitSeconds > 0" class="muted" role="status">请等待 {{ waitSeconds }} 秒后重试。</span>
        <button v-if="expired" type="button" class="btn btn--primary" @click="restart">重新开始</button>
        <button v-else type="submit" class="btn btn--primary" :disabled="!!busy || waitSeconds > 0 || !draft.trim()">
          {{ busy === 'sending' ? '发送中…' : retrying ? '重试发送' : '发送' }}
        </button>
      </div>
    </form>
  </div>
</template>
