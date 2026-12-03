<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { TicketEntry } from '../auth'
import AgentPicker from './AgentPicker.vue'
import ReplySuggestion from './ReplySuggestion.vue'
import { drafts } from './drafts'
import { categories, localTime, priorities, statuses } from './tickets'
import { useTicketDetail } from './useTicketDetail'

const props = defineProps<{ id: string; entry: TicketEntry }>()
const route = useRoute()
const router = useRouter()
const review = computed(() => props.entry.role === 'CUSTOMER' ? drafts.get(Number(route.query.review)) : undefined)
const { detail, messages, issue, messageIssue, notice, busy, loading, posting, content, uncertain,
  canAssign, canStart, canConfirm, canReply, load, act, resumeEditing, unavailable,
  source, useSuggestion, discardSuggestion } = useTicketDetail(props.id, props.entry)
const choosingAgent = ref(false)
const senders = { CUSTOMER: '客户', AGENT: '客服', SYSTEM: '系统' }

function useExisting() {
  if (!detail.value || review.value?.state !== 'uncertain') return
  drafts.delete(review.value.key)
  void router.replace('/tickets/' + props.id)
}
</script>

<template>
  <div class="page-heading">
    <h1>工单详情</h1>
    <RouterLink :to="{ path: entry.path, query: review ? { review: review.key } : {} }">返回{{ entry.title }}</RouterLink>
  </div>
  <p v-if="loading" role="status">正在读取工单…</p>
  <p v-if="issue" class="error" role="alert">{{ issue }}</p>
  <div v-if="detail" class="detail-body">
    <article class="panel ticket-detail">
      <div class="turn-heading"><strong>{{ detail.ticketNo }}</strong><span class="status">{{ statuses[detail.status] }}</span></div>
      <h2>{{ detail.title }}</h2>
      <dl>
        <dt>创建时间</dt><dd>{{ localTime(detail.createdAt) }}</dd>
        <dt>产品</dt><dd>{{ detail.product }}</dd>
        <dt>分类</dt><dd>{{ detail.categoryCustomName || categories[detail.category] }}</dd>
        <dt>优先级</dt><dd>{{ priorities[detail.priority] }}</dd>
        <dt>负责人</dt><dd>{{ detail.assigneeId === null ? '待分配' : '客服 ID ' + detail.assigneeId }}</dd>
      </dl>
      <h3>问题描述</h3>
      <p class="answer">{{ detail.description }}</p>
    </article>
    <section v-if="review?.state === 'uncertain'" class="review-note">
      <h2>核对本次提交</h2>
      <p>{{ review.fields.title }} · {{ localTime(review.attemptedAt) }}</p>
      <p class="answer">{{ review.fields.description }}</p>
      <button class="secondary" @click="useExisting">确认是这张，使用已有工单</button>
    </section>
    <section v-if="canAssign || canStart" class="panel ticket-actions">
      <button v-if="canAssign && !choosingAgent" class="primary" :disabled="busy" @click="choosingAgent = true">指派</button>
      <AgentPicker v-if="canAssign && choosingAgent" :ticket-id="detail.id" :disabled="loading || !canAssign"
        @busy="posting = $event" @cancel="choosingAgent = false" @updated="detail = $event; posting = false"
        @unavailable="unavailable" />
      <button v-if="canStart" class="primary" :disabled="busy" @click="act('start')">开始处理</button>
    </section>
    <p v-if="notice" role="status" class="review-note">{{ notice }}</p>
    <section class="panel ticket-messages">
      <div class="list-tools">
        <h2>正式消息</h2>
        <button class="quiet" :disabled="busy" @click="load">刷新状态和消息</button>
      </div>
      <p v-if="messageIssue" class="error" role="alert">{{ messageIssue }}</p>
      <p v-else-if="!messages.length">暂无正式消息</p>
      <ol v-else>
        <li v-for="message in messages" :key="message.id">
          <small>{{ senders[message.senderType] }} · {{ localTime(message.createdAt) }}</small>
          <p class="answer">{{ message.content }}</p>
        </li>
      </ol>
    </section>
    <section v-if="canReply || canConfirm || uncertain" class="panel ticket-actions reply-editor">
      <template v-if="uncertain">
        <h2>本次发送的正文</h2>
        <p class="answer">{{ uncertain.text }}</p>
        <button v-if="canReply || canConfirm" class="secondary" :disabled="busy || !!messageIssue"
          @click="resumeEditing">已核对未发送，继续编辑</button>
      </template>
      <template v-else>
        <ReplySuggestion v-if="canReply" :ticket-id="detail.id" :disabled="busy || !canReply"
          :source-id="source?.id" @use="useSuggestion" @discard="discardSuggestion" @refresh="load" />
        <label for="ticket-content">{{ canReply ? (source ? '编辑建议回复' : '手写回复') : '补充说明' }}</label>
        <textarea id="ticket-content" v-model="content" rows="4" maxlength="10000" :disabled="busy" />
        <div class="composer-actions">
          <button :class="canReply ? 'primary' : 'secondary'" :disabled="busy || !!messageIssue || !content.trim()"
            @click="act('messages')">{{ canReply ? '发送回复' : '发送补充说明' }}</button>
          <button v-if="canConfirm" class="primary" :disabled="busy || !!messageIssue" @click="act('confirm')">确认解决</button>
        </div>
      </template>
    </section>
  </div>
  <button v-if="issue" class="secondary" :disabled="busy" @click="load">重新读取</button>
</template>
