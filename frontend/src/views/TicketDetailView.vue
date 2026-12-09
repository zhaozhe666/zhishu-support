<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AssignAgentPanel from '@/components/AssignAgentPanel.vue'
import HistoryTimeline from '@/components/HistoryTimeline.vue'
import MessageThread from '@/components/MessageThread.vue'
import PageHeader from '@/components/PageHeader.vue'
import StateBlock from '@/components/StateBlock.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import SuggestionPanel from '@/components/SuggestionPanel.vue'
import TicketStatusFlow from '@/components/TicketStatusFlow.vue'
import { session, type NavEntry } from '@/auth'
import { clearDraft, getDraft } from '@/composables/useTicketDrafts'
import { useTicketDetail, type TicketAction } from '@/composables/useTicketDetail'
import { confirmDialog, notify } from '@/lib/feedback'
import { formatDateTime } from '@/lib/format'
import { ticketCategoryLabels, ticketPriorityLabels, ticketPriorityTones, ticketStatusLabels, ticketStatusTones } from '@/lib/labels'

const props = defineProps<{ id: string; entry: NavEntry }>()
const route = useRoute()
const router = useRouter()
const ownerId = session.value!.user.id
const choosingAgent = ref(false)

const {
  detail, messages, history, suggestions, suggestionTotal, issue, messageIssue, historyIssue, suggestionIssue,
  suggestionHint, notice, noticeTone, loading, posting, generating, content, contentIssue, source, preview, uncertain,
  busy, assigned, canAssign, canStart, canReply, canSupplement, canConfirm, canReopen, canClose, usedSuggestionIds,
  load, act, resumeEditing, generate, useSuggestion, unlinkSuggestion, discardSuggestion, applyAssigned,
  setAssigning, unavailable,
} = useTicketDetail(props.id)

const reviewDraft = computed(() => props.entry.role === 'CUSTOMER' ? getDraft(Number(route.query.review)) : undefined)
const showReview = computed(() => reviewDraft.value?.state === 'uncertain')
const showEditor = computed(() => canReply.value || canSupplement.value || canReopen.value)
const editorLabel = computed(() => canReply.value ? (source.value ? '编辑建议回复' : '手写回复')
  : canReopen.value ? '重新打开说明' : '补充说明')
const categoryLabel = computed(() => {
  if (!detail.value) return ''
  const base = ticketCategoryLabels[detail.value.category] ?? detail.value.category
  return detail.value.categoryCustomName ? `${base}（${detail.value.categoryCustomName}）` : base
})

async function confirmAction(action: TicketAction, title: string, message: string, confirmLabel: string) {
  if (busy.value || uncertain.value) return
  const confirmed = await confirmDialog({ title, message, confirmLabel, tone: action === 'close' ? 'danger' : 'primary' })
  if (confirmed) await act(action)
}

async function submitMessage() {
  if (canReopen.value && !canReply.value && !canSupplement.value) {
    await confirmAction('reopen', '重新打开工单', '重新打开后工单回到处理中，说明会保存为客户消息。', '重新打开')
    return
  }
  await act('messages')
}

async function confirmDiscard() {
  if (!source.value || busy.value) return
  const confirmed = await confirmDialog({
    title: '放弃这条建议',
    message: `将建议 #${source.value.id} 记录为“已放弃”，并把编辑器恢复为原文。`,
    confirmLabel: '放弃建议',
    tone: 'danger',
  })
  if (confirmed) await discardSuggestion()
}

function useExistingTicket() {
  const draft = reviewDraft.value
  if (!draft) return
  clearDraft(draft.key)
  notify('已确认使用这张工单，草稿已清理。', 'success')
  void router.replace({ path: `${props.entry.path}/${props.id}` })
}

onMounted(() => void load())
</script>

<template>
  <div class="ticket-detail">
    <PageHeader :title="detail ? detail.title : '工单详情'" :description="detail ? detail.ticketNo : undefined">
      <template #actions>
        <RouterLink class="btn btn--secondary" :to="entry.path">返回{{ entry.title }}</RouterLink>
        <button type="button" class="btn btn--secondary" :disabled="busy" @click="load()">刷新状态和消息</button>
      </template>
    </PageHeader>

    <StateBlock v-if="loading && !detail" tone="loading" message="正在读取工单…" />
    <StateBlock v-else-if="issue" tone="error" title="无法显示这张工单" :message="issue">
      <button type="button" class="btn btn--secondary" :disabled="loading" @click="load()">重新读取</button>
    </StateBlock>

    <template v-else-if="detail">
      <section class="panel ticket-summary">
        <div class="ticket-summary__head">
          <span class="ticket-summary__no">{{ detail.ticketNo }}</span>
          <StatusBadge :label="ticketStatusLabels[detail.status]" :tone="ticketStatusTones[detail.status]" />
          <StatusBadge :label="`优先级：${ticketPriorityLabels[detail.priority]}`"
            :tone="ticketPriorityTones[detail.priority]" />
        </div>
        <TicketStatusFlow :status="detail.status" />
        <dl class="meta-grid">
          <div><dt>产品</dt><dd>{{ detail.product }}</dd></div>
          <div><dt>分类</dt><dd>{{ categoryLabel }}</dd></div>
          <div><dt>创建时间</dt><dd>{{ formatDateTime(detail.createdAt) }}</dd></div>
          <div><dt>最近更新</dt><dd>{{ formatDateTime(detail.updatedAt) }}</dd></div>
          <div><dt>创建者</dt><dd>客户 #{{ detail.customerId }}</dd></div>
          <div><dt>负责人</dt><dd>{{ detail.assigneeId === null ? '待分配' : `客服 #${detail.assigneeId}` }}</dd></div>
        </dl>
        <h3>问题描述</h3>
        <p class="prose">{{ detail.description }}</p>
      </section>

      <section v-if="showReview && reviewDraft" class="notice notice--warning" role="status">
        <div>
          <p class="notice__title">核对本次提交</p>
          <p>草稿「{{ reviewDraft.fields.title || '未填写标题' }}」 · 提交于 {{ formatDateTime(reviewDraft.attemptedAt) }}</p>
          <p class="prose">{{ reviewDraft.fields.description }}</p>
        </div>
        <button type="button" class="btn btn--secondary" @click="useExistingTicket">确认是这张工单</button>
      </section>

      <div class="detail-grid">
        <div class="detail-grid__main">
          <section class="panel">
            <div class="list-tools">
              <h3>正式消息</h3>
              <span class="muted">共 {{ messages.length }} 条</span>
            </div>
            <StateBlock v-if="messageIssue" tone="error" :message="messageIssue" />
            <MessageThread v-else :messages="messages" :current-user-id="ownerId" :show-suggestion-id="assigned" />
          </section>

          <section class="panel">
            <h3>变更历史</h3>
            <StateBlock v-if="historyIssue" tone="error" :message="historyIssue" />
            <HistoryTimeline v-else :entries="history" />
          </section>
        </div>

        <aside class="detail-grid__side">
          <p v-if="notice" class="notice" :class="`notice--${noticeTone}`" role="status">{{ notice }}</p>

          <section v-if="canAssign || canStart || canConfirm || canClose" class="panel actions">
            <h3>可执行操作</h3>
            <div class="actions__buttons">
              <button v-if="canAssign && !choosingAgent" type="button" class="btn btn--primary" :disabled="busy"
                @click="choosingAgent = true">
                指派客服
              </button>
              <button v-if="canStart" type="button" class="btn btn--primary" :disabled="busy" @click="act('start')">
                {{ posting === 'start' ? '正在开始处理…' : '开始处理' }}
              </button>
              <button v-if="canConfirm" type="button" class="btn btn--primary" :disabled="busy"
                @click="confirmAction('confirm', '确认解决', '确认后工单变为已解决；如问题再次出现，您仍可以重新打开。', '确认解决')">
                {{ posting === 'confirm' ? '正在确认…' : '确认解决' }}
              </button>
              <button v-if="canClose" type="button" class="btn btn--danger" :disabled="busy"
                @click="confirmAction('close', '关闭工单', '关闭是终态，客户将无法再重新打开这张工单。', '关闭工单')">
                {{ posting === 'close' ? '正在关闭…' : '关闭工单' }}
              </button>
            </div>
            <AssignAgentPanel v-if="canAssign && choosingAgent" :ticket-id="detail.id" :disabled="busy"
              @busy="setAssigning" @cancel="choosingAgent = false"
              @updated="applyAssigned($event); choosingAgent = false" @unavailable="unavailable" />
          </section>

          <section v-if="assigned" class="panel">
            <SuggestionPanel :suggestions="suggestions" :total="suggestionTotal" :preview="preview"
              :source-id="source?.id" :hint="suggestionHint" :issue="suggestionIssue" :generating="generating"
              :disabled="busy" :can-generate="canReply" :used-ids="usedSuggestionIds" @generate="generate"
              @use="useSuggestion" @unlink="unlinkSuggestion" @discard="confirmDiscard" @refresh="load()" />
          </section>

          <section v-if="uncertain" class="panel">
            <h3>本次操作结果待核对</h3>
            <p class="muted">提交于 {{ formatDateTime(uncertain.attemptedAt) }}。系统不会自动重发，请先刷新核对。</p>
            <p v-if="uncertain.text" class="prose">{{ uncertain.text }}</p>
            <div class="form-actions">
              <button type="button" class="btn btn--primary" :disabled="busy" @click="load()">刷新并核对</button>
              <button v-if="showEditor" type="button" class="btn btn--secondary" :disabled="busy || !!messageIssue"
                @click="resumeEditing">
                已核对未发送，继续编辑
              </button>
            </div>
          </section>

          <section v-else-if="showEditor" class="panel">
            <h3>{{ canReply ? '正式回复' : canReopen ? '重新打开工单' : '补充说明' }}</h3>
            <div class="field">
              <label for="ticket-content">{{ editorLabel }}</label>
              <textarea id="ticket-content" v-model="content" rows="6" maxlength="10000" :disabled="busy"
                :aria-invalid="!!contentIssue" aria-describedby="ticket-content-issue" />
              <p v-if="contentIssue" id="ticket-content-issue" class="field__error" role="alert">{{ contentIssue }}</p>
              <p v-else-if="source" class="field__hint muted">
                正文已关联建议 #{{ source.id }}；发送时按正文是否与建议一致记录采纳或修改。
              </p>
            </div>
            <div class="form-actions">
              <button v-if="canReply" type="button" class="btn btn--primary"
                :disabled="busy || !!messageIssue || !!contentIssue || !content.trim()" @click="submitMessage">
                {{ posting === 'messages' ? '正在发送…' : '发送回复' }}
              </button>
              <button v-else-if="canSupplement" type="button" class="btn btn--secondary"
                :disabled="busy || !!messageIssue || !!contentIssue || !content.trim()" @click="submitMessage">
                {{ posting === 'messages' ? '正在发送…' : '发送补充说明' }}
              </button>
              <button v-else-if="canReopen" type="button" class="btn btn--primary"
                :disabled="busy || !!messageIssue || !!contentIssue || !content.trim()" @click="submitMessage">
                {{ posting === 'reopen' ? '正在提交…' : '重新打开工单' }}
              </button>
            </div>
          </section>
        </aside>
      </div>
    </template>
  </div>
</template>
