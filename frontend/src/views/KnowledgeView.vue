<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError } from '@/api'
import {
  describeFileIssue, listDocuments, reprocessDocument, setDocumentEnabled, setDocumentVisibility, uploadDocument,
  type KnowledgeDocument, type KnowledgePage,
} from '@/api/knowledge'
import { refreshCurrentUser, session } from '@/auth'
import PageHeader from '@/components/PageHeader.vue'
import Pagination from '@/components/Pagination.vue'
import StateBlock from '@/components/StateBlock.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import { describeError, isUncertainOutcome } from '@/lib/errors'
import { confirmDialog, notify } from '@/lib/feedback'
import { formatDateTime, formatFileSize } from '@/lib/format'
import { TIMEOUT, withDeadline } from '@/lib/http'
import { documentStatusLabels, documentStatusTones, fileTypeLabels } from '@/lib/labels'

const owner = session.value
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

const page = ref<KnowledgePage>()
const chooser = ref<HTMLInputElement>()
const file = ref<File>()
const fileIssue = ref('')
const reviewing = ref<KnowledgeDocument>()
const selectedId = ref<number>()
const locateId = ref<number>()
const busy = ref(false)
const stale = ref(false)
const notice = ref('')
const issue = ref('')

const fileHint = computed(() => {
  if (!file.value) return ''
  const problem = describeFileIssue(file.value)
  if (problem) return problem
  return `已选择「${file.value.name}」（${formatFileSize(file.value.size)}）。上传后会立即解析并生成向量。`
})

function signal() {
  return withDeadline(controller.signal, TIMEOUT.knowledge)
}

function clearSelection() {
  page.value = undefined
  reviewing.value = undefined
  selectedId.value = undefined
  locateId.value = undefined
  file.value = undefined
  if (chooser.value) chooser.value.value = ''
  notice.value = ''
  issue.value = ''
}

async function guarded<T>(work: () => Promise<T>): Promise<T> {
  try {
    return await work()
  } catch (error) {
    if (error instanceof ApiError && error.status === 403 && session.value === owner) {
      // 角色可能在服务端被调整：清空本页数据并复核身份，由应用壳层按新角色跳转。
      clearSelection()
      stale.value = true
      await refreshCurrentUser()
    }
    throw error
  }
}

async function readPage(number: number): Promise<KnowledgePage> {
  return await guarded(() => listDocuments(number, 20, signal()))
}

async function read(number: number, target?: number) {
  reviewing.value = undefined
  let result = await readPage(number)
  while (target != null && !result.items.some(item => item.id === target) && result.page * result.size < result.total) {
    result = await readPage(result.page + 1)
  }
  page.value = result
  stale.value = false
  selectedId.value = target
  if (target != null) {
    const found = result.items.find(item => item.id === target)
    if (!found) throw new Error('文档未出现在列表中，请刷新后重试。')
    locateId.value = undefined
    await nextTick()
    document.getElementById(`document-${target}`)?.focus()
  }
}

async function refresh(number = page.value?.page ?? 1, target?: number) {
  if (busy.value) return
  busy.value = true
  issue.value = ''
  notice.value = ''
  try {
    await read(number, target)
  } catch (error) {
    stale.value = true
    issue.value = describeError(error)
  } finally {
    busy.value = false
  }
}

function replaceRow(updated: KnowledgeDocument) {
  if (page.value) page.value.items = page.value.items.map(row => row.id === updated.id ? updated : row)
  selectedId.value = updated.id
  stale.value = false
}

async function upload() {
  if (!file.value || busy.value) return
  busy.value = true
  issue.value = ''
  notice.value = ''
  reviewing.value = undefined
  locateId.value = undefined
  try {
    const uploaded = await guarded(() => uploadDocument(file.value!, signal()))
    notify(`「${uploaded.name}」上传成功，共生成 ${uploaded.chunkCount} 个片段。`, 'success')
    file.value = undefined
    if (chooser.value) chooser.value.value = ''
    await read(1, uploaded.id)
  } catch (error) {
    if (error instanceof ApiError && error.documentId) locateId.value = error.documentId
    issue.value = describeError(error)
    stale.value = true
  } finally {
    busy.value = false
  }
}

async function publish(document: KnowledgeDocument) {
  if (busy.value || stale.value || reviewing.value !== document || document.status !== 'READY') return
  busy.value = true
  issue.value = ''
  try {
    const updated = await guarded(() => setDocumentVisibility(document.id, true, document.processingVersion, signal()))
    replaceRow(updated)
    notify(`「${updated.name}」已发布给客户。`, 'success')
  } catch (error) {
    stale.value = true
    issue.value = error instanceof ApiError && error.status === 409
      ? `${describeError(error)} 请刷新列表并重新审核后再发布。` : describeError(error)
  } finally {
    reviewing.value = undefined
    busy.value = false
  }
}

async function withdraw(document: KnowledgeDocument) {
  if (busy.value || stale.value) return
  const confirmed = await confirmDialog({
    title: '撤回客户可见知识',
    message: `撤回后「${document.name}」仅内部可见，客户问答不再引用它。`,
    confirmLabel: '撤回',
    tone: 'danger',
  })
  if (!confirmed) return
  busy.value = true
  issue.value = ''
  try {
    const updated = await guarded(() => setDocumentVisibility(document.id, false, undefined, signal()))
    replaceRow(updated)
    notify(`「${updated.name}」已撤回。`, 'success')
  } catch (error) {
    stale.value = true
    issue.value = describeError(error)
  } finally {
    busy.value = false
  }
}

async function toggleEnabled(document: KnowledgeDocument, enabled: boolean) {
  if (busy.value || stale.value) return
  const confirmed = await confirmDialog({
    title: enabled ? '启用知识文档' : '停用知识文档',
    message: enabled
      ? `启用后「${document.name}」会重新参与内部检索。`
      : `停用后「${document.name}」不再参与检索；如果它已发布给客户，也会同时撤回。`,
    confirmLabel: enabled ? '启用' : '停用',
    tone: enabled ? 'primary' : 'danger',
  })
  if (!confirmed) return
  busy.value = true
  issue.value = ''
  try {
    const updated = await guarded(() => setDocumentEnabled(document.id, enabled, signal()))
    replaceRow(updated)
    notify(enabled ? `「${updated.name}」已启用。` : `「${updated.name}」已停用。`, 'success')
  } catch (error) {
    stale.value = true
    issue.value = describeError(error)
  } finally {
    busy.value = false
  }
}

async function reprocess(document: KnowledgeDocument) {
  if (busy.value || stale.value) return
  const confirmed = await confirmDialog({
    title: '重新处理知识文档',
    message: `将复用原文件重新解析「${document.name}」并生成新的处理版本；已发布给客户的版本会被撤回，需要重新审核发布。`,
    confirmLabel: '重新处理',
  })
  if (!confirmed) return
  busy.value = true
  issue.value = ''
  try {
    const uploaded = await guarded(() => reprocessDocument(document.id, signal()))
    notify(`「${uploaded.name}」已重新处理，共 ${uploaded.chunkCount} 个片段。`, 'success')
    await read(page.value?.page ?? 1, document.id)
  } catch (error) {
    stale.value = true
    issue.value = isUncertainOutcome(error)
      ? `${describeError(error)} 结果待核对，请刷新列表确认处理状态。` : describeError(error)
  } finally {
    busy.value = false
  }
}

function onFileChange() {
  const chosen = chooser.value?.files?.[0]
  file.value = chosen
  fileIssue.value = chosen ? describeFileIssue(chosen) : ''
}

onMounted(() => void refresh(1))
</script>

<template>
  <div class="knowledge">
    <PageHeader title="知识文档" description="上传文档、核对处理版本后发布给客户；撤回或停用后客户问答不再引用。">
      <template #actions>
        <button type="button" class="btn btn--secondary" :disabled="busy" @click="refresh()">刷新列表</button>
      </template>
    </PageHeader>

    <form class="panel upload" @submit.prevent="upload">
      <div class="field">
        <label for="knowledge-file">选择文件（PDF、TXT 或 Markdown，UTF-8 纯文本）</label>
        <input id="knowledge-file" ref="chooser" type="file" accept=".pdf,.txt,.md,.markdown" :disabled="busy"
          :aria-describedby="fileHint ? 'knowledge-file-hint' : undefined" @change="onFileChange" />
        <p v-if="fileHint" id="knowledge-file-hint" class="field__hint"
          :class="fileIssue ? 'field__error' : 'muted'" :role="fileIssue ? 'alert' : undefined">{{ fileHint }}</p>
      </div>
      <div class="form-actions">
        <button type="submit" class="btn btn--primary" :disabled="busy || !file || !!fileIssue">
          {{ busy ? '正在处理…' : '上传并处理' }}
        </button>
      </div>
    </form>

    <section class="panel">
      <div class="list-tools">
        <h3>文档列表</h3>
        <span v-if="page" class="muted">共 {{ page.total }} 份</span>
      </div>

      <p v-if="notice" class="notice notice--success" role="status">{{ notice }}</p>
      <p v-if="issue" class="notice notice--error" role="alert">
        <span>{{ issue }}</span>
        <button type="button" class="btn btn--secondary" :disabled="busy" @click="refresh()">刷新列表</button>
      </p>
      <button v-if="locateId != null" type="button" class="btn btn--secondary" :disabled="busy"
        @click="refresh(1, locateId)">
        查看已有记录（文档 #{{ locateId }}）
      </button>

      <StateBlock v-if="busy && !page" tone="loading" message="正在读取知识文档…" />
      <StateBlock v-else-if="!page && issue" tone="error" message="知识文档列表读取失败。" />
      <StateBlock v-else-if="page && !page.items.length" tone="empty" title="暂无知识文档"
        message="上传第一份文档后，客户问答才能引用其中的内容。" />

      <div v-if="page?.items.length" class="table-wrap">
        <table class="data-table">
          <caption class="visually-hidden">知识文档列表</caption>
          <thead>
            <tr>
              <th scope="col">文件名</th>
              <th scope="col">类型</th>
              <th scope="col">大小</th>
              <th scope="col">处理状态</th>
              <th scope="col">处理版本</th>
              <th scope="col">客户可见</th>
              <th scope="col">更新时间</th>
              <th scope="col">操作</th>
            </tr>
          </thead>
          <tbody>
            <template v-for="doc in page.items" :key="doc.id">
              <tr :id="`document-${doc.id}`" tabindex="-1" :class="{ 'is-selected': selectedId === doc.id }">
                <th scope="row" data-label="文件名">
                  <span class="cell-strong">{{ doc.name }}</span>
                  <span class="cell-sub muted">ID {{ doc.id }} · 上传者 #{{ doc.uploaderId }}</span>
                </th>
                <td data-label="类型">{{ fileTypeLabels[doc.fileType] ?? doc.fileType }}</td>
                <td data-label="大小">{{ formatFileSize(doc.fileSize) }}</td>
                <td data-label="处理状态">
                  <StatusBadge :label="documentStatusLabels[doc.status] ?? doc.status"
                    :tone="documentStatusTones[doc.status] ?? 'neutral'" />
                  <p v-if="doc.errorMessage" class="cell-sub cell-error">{{ doc.errorMessage }}</p>
                </td>
                <td data-label="处理版本">{{ doc.processingVersion }}</td>
                <td data-label="客户可见">
                  <StatusBadge v-if="doc.customerPublishedVersion !== null" label="已发布" tone="success" />
                  <StatusBadge v-else label="仅内部" tone="muted" />
                  <p v-if="doc.customerPublishedVersion !== null" class="cell-sub muted">
                    发布版本 {{ doc.customerPublishedVersion }}
                  </p>
                </td>
                <td data-label="更新时间">{{ formatDateTime(doc.updatedAt) }}</td>
                <td data-label="操作">
                  <div class="row-actions">
                    <button v-if="doc.customerPublishedVersion !== null" type="button" class="btn btn--secondary"
                      :disabled="busy || stale" @click="withdraw(doc)">
                      撤回
                    </button>
                    <button v-else-if="doc.status === 'READY'" type="button" class="btn btn--secondary"
                      :disabled="busy || stale" @click="reviewing = doc">
                      审核发布
                    </button>
                    <button v-if="doc.status === 'DISABLED'" type="button" class="btn btn--quiet"
                      :disabled="busy || stale" @click="toggleEnabled(doc, true)">
                      启用
                    </button>
                    <button v-else type="button" class="btn btn--quiet" :disabled="busy || stale"
                      @click="toggleEnabled(doc, false)">
                      停用
                    </button>
                    <button type="button" class="btn btn--quiet" :disabled="busy || stale || doc.status === 'PROCESSING'"
                      @click="reprocess(doc)">
                      重新处理
                    </button>
                  </div>
                </td>
              </tr>
              <tr v-if="reviewing?.id === doc.id" class="review-row">
                <td colspan="8">
                  <div class="review-row__body">
                    <p>
                      请核对《{{ reviewing.name }}》当前处理版本
                      <strong>{{ reviewing.processingVersion }}</strong>
                      后再发布。发布后客户问答会引用该版本。
                    </p>
                    <div class="form-actions">
                      <button type="button" class="btn btn--primary" :disabled="busy" @click="publish(reviewing)">
                        确认发布版本 {{ reviewing.processingVersion }}
                      </button>
                      <button type="button" class="btn btn--secondary" :disabled="busy" @click="reviewing = undefined">
                        取消
                      </button>
                    </div>
                  </div>
                </td>
              </tr>
            </template>
          </tbody>
        </table>
      </div>

      <Pagination v-if="page" :page="page.page" :size="page.size" :total="page.total" :disabled="busy"
        @change="refresh" />
    </section>
  </div>
</template>
