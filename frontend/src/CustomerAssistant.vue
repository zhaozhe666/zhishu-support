<script setup lang="ts">
import { selectedTurn } from './assistant/selection'
import { onBeforeUnmount, watch } from 'vue'
import { useRouter } from 'vue-router'
import { discardEditable, drafts, formRoute, newDraft } from './tickets/drafts'
import { useConversation } from './assistant/useConversation'

const { turns, draft, id, busy, expired, waitSeconds, endError, send, end, selectTurn, restart } = useConversation()
const router = useRouter()
const turnDrafts = new Map<number, number>()

function openTicket(turn: (typeof turns.value)[number]) {
  selectTurn(turn)
  let key = turnDrafts.get(turn.number)
  if (key === undefined || !drafts.has(key)) {
    key = newDraft('/assistant', turn.question)
    turnDrafts.set(turn.number, key)
  }
  void router.push(formRoute(key))
}

function clearTurnDrafts() {
  turnDrafts.forEach(discardEditable)
  turnDrafts.clear()
}
watch(turns, clearTurnDrafts, { flush: 'sync' })
onBeforeUnmount(clearTurnDrafts)
</script>

<template>
  <div class="page-heading">
    <h1>{{ turns.length ? '在线客服' : '有什么可以帮您？' }}</h1>
    <button v-if="id && !expired" class="secondary" :disabled="!!busy" @click="end">
      {{ busy === 'ending' ? '正在结束…' : '结束会话' }}
    </button>
  </div>
  <p v-if="endError" role="alert" class="error">{{ endError }}</p>
  <ol v-if="turns.length" class="turns" aria-label="问答记录">
    <li v-for="turn in turns" :key="turn.number" class="panel turn">
      <header class="turn-heading">
        <h2>问题 {{ turn.number }}</h2>
        <label class="select-turn">
          <input type="radio" name="selected-turn" :checked="selectedTurn?.number === turn.number"
            :aria-label="`选择第 ${turn.number} 轮的原问题`" @change="selectTurn(turn)" />
          {{ selectedTurn?.number === turn.number ? '已选问题' : '选择此问题' }}
        </label>
      </header>
      <p class="question">{{ turn.question }}</p>
      <div v-if="turn.reply?.result === 'ANSWERED'" class="response">
        <h3>客服答复</h3>
        <p class="answer">{{ turn.reply.answer }}</p>
        <div class="sources">
          <h3>出处</h3>
          <ul>
            <li v-for="(source, i) in turn.reply.sources" :key="i">
              <strong>{{ source.documentName }}</strong>
              <span v-if="source.headingPath?.length"> · {{ source.headingPath.join(' / ') }}</span>
              <span v-if="source.pageNumber != null"> · 第 {{ source.pageNumber }} 页</span>
            </li>
          </ul>
        </div>
      </div>
      <p v-else-if="turn.reply?.result === 'NO_MATCH'" class="response" role="status">{{ turn.reply.message }}</p>
      <p v-else-if="turn.error" class="response error" role="alert">{{ turn.error }}</p>
      <p v-else class="response" role="status">正在查找答案…</p>
      <button v-if="turn.reply?.result === 'NO_MATCH' || turn.error" class="secondary handoff" @click="openTicket(turn)">提交工单</button>
    </li>
  </ol>
  <form class="panel composer" @submit.prevent="send">
    <label for="question">{{ id && !expired ? '继续追问' : '您的问题' }}</label>
    <textarea id="question" v-model="draft" rows="3" :readonly="!!busy" required></textarea>
    <div class="composer-actions">
      <span v-if="waitSeconds" class="wait">请等待 {{ waitSeconds }} 秒后重试。</span>
      <button v-if="expired" type="button" class="primary" @click="restart">重新开始</button>
      <button v-else class="primary" :disabled="!!busy || !!waitSeconds || !draft.trim()">
        {{ busy === 'sending' ? '发送中…' : turns.at(-1)?.error && draft === turns.at(-1)?.question ? '重试发送' : '发送' }}
      </button>
    </div>
  </form>
</template>
