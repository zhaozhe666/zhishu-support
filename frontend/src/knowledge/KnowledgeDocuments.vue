<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ApiError } from '../api'
import { allowedEntries, authenticatedRequest, refreshCurrentUser, session } from '../auth'

interface DocumentRow {
  id: number
  name: string
  status: string
  processingVersion: number
  customerPublishedVersion: number | null
}
interface DocumentPage { items: DocumentRow[]; page: number; size: number; total: number }

const path = '/knowledge/documents'
const router = useRouter()
const owner = session.value
const page = ref<DocumentPage>()
const chooser = ref<HTMLInputElement>()
const file = ref<File>()
const reviewing = ref<DocumentRow>()
const selectedId = ref<number>()
const locateId = ref<number>()
const busy = ref(false)
const stale = ref(false)
const notice = ref('')
const issue = ref('')
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())
function signal() {
  return AbortSignal.any([controller.signal, AbortSignal.timeout(120_000)])
}

function errorText(error: unknown) {
  return error instanceof ApiError ? error.message : '连接失败，请刷新列表核对结果。'
}

async function knowledgeRequest(url: string, options: RequestInit = {}) {
  try {
    return await authenticatedRequest(url, { ...options, signal: signal() })
  } catch (error) {
    if (error instanceof ApiError && error.status === 403 && owner && session.value === owner) {
      page.value = undefined
      reviewing.value = undefined
      selectedId.value = undefined
      locateId.value = undefined
      file.value = undefined
      if (chooser.value) chooser.value.value = ''
      notice.value = ''
      issue.value = ''
      stale.value = true
      await refreshCurrentUser()
      const current = router.currentRoute.value
      if (session.value === owner && (current.path === '/knowledge'
          || (current.meta.role && !owner.user.roles.includes(String(current.meta.role))))) {
        await router.replace(allowedEntries()[0].path)
      }
    }
    throw error
  }
}

async function readPage(number: number) {
  const response = await knowledgeRequest(path + '?page=' + number + '&size=20')
  return await response.json() as DocumentPage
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
    if (!found) throw new Error('文档未出现在当前列表')
    locateId.value = undefined
    await nextTick()
    document.getElementById('document-' + target)?.focus()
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
    issue.value = errorText(error)
  } finally { busy.value = false }
}

async function upload() {
  if (!file.value || busy.value) return
  busy.value = true
  issue.value = ''
  notice.value = ''
  reviewing.value = undefined
  locateId.value = undefined
  try {
    const data = new FormData()
    data.append('file', file.value)
    const response = await knowledgeRequest(path, { method: 'POST', body: data })
    const { id } = await response.json()
    locateId.value = id
    notice.value = '上传成功。'
    file.value = undefined
    if (chooser.value) chooser.value.value = ''
    await read(1, id)
  } catch (error) {
    if (error instanceof ApiError && error.documentId) locateId.value = error.documentId
    issue.value = errorText(error)
  } finally { busy.value = false }
}

async function visibility(doc: DocumentRow, publish: boolean) {
  if (busy.value || stale.value || (publish && (reviewing.value !== doc || doc.status !== 'READY'))) return
  busy.value = true
  issue.value = ''
  notice.value = ''
  try {
    const body = publish ? { published: true, processingVersion: doc.processingVersion } : { published: false }
    const response = await knowledgeRequest(path + '/' + doc.id + '/visibility', {
      method: 'PUT', body: JSON.stringify(body),
    })
    const updated: DocumentRow = await response.json()
    if (page.value) page.value.items = page.value.items.map(row => row.id === updated.id ? updated : row)
    selectedId.value = updated.id
    notice.value = publish ? '已发布给客户。' : '已撤回，文档仅内部可见。'
  } catch (error) {
    stale.value = true
    issue.value = error instanceof ApiError && error.status === 409
      ? '文档版本或状态已变化，请刷新列表，重新审核后发布。' : errorText(error)
  } finally {
    reviewing.value = undefined
    busy.value = false
  }
}
onMounted(() => refresh(1))
</script>

<template>
  <div class="page-heading"><h1>知识文档</h1></div>
  <form class="panel upload" @submit.prevent="upload">
    <label for="knowledge-file">选择文件（PDF、TXT 或 Markdown）</label>
    <input id="knowledge-file" ref="chooser" type="file" accept=".pdf,.txt,.md,.markdown" required
      :disabled="busy" @change="file = chooser?.files?.[0]" />
    <button class="primary" :disabled="busy || !file">上传</button>
  </form>
  <section class="panel">
    <div class="list-tools">
      <span>文档列表<span v-if="page"> · 共 {{ page.total }} 份</span></span>
      <button class="secondary" :disabled="busy" @click="refresh()">刷新列表</button>
    </div>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="issue" class="error" role="alert">{{ issue }}</p>
    <button v-if="locateId != null" class="secondary" :disabled="busy" @click="refresh(1, locateId)">查看已有记录</button>
    <p v-if="busy" role="status">正在处理请求…</p>
    <p v-if="page && !page.items.length">暂无知识文档</p>
    <div v-if="page?.items.length" class="table-wrap">
      <table aria-label="知识文档列表">
        <thead><tr><th>文件名</th><th>处理状态</th><th>处理版本</th><th>客户可见状态</th><th>操作</th></tr></thead>
        <tbody>
          <template v-for="doc in page.items" :key="doc.id">
            <tr :id="'document-' + doc.id" tabindex="-1" :class="{ selected: selectedId === doc.id }">
              <th scope="row">{{ doc.name }}</th><td>{{ doc.status }}</td><td>{{ doc.processingVersion }}</td>
              <td>{{ doc.customerPublishedVersion != null ? '已发布' : '仅内部' }}</td>
              <td>
                <button v-if="doc.customerPublishedVersion != null" class="secondary" :disabled="busy || stale" @click="visibility(doc, false)">撤回</button>
                <button v-else-if="doc.status === 'READY'" class="secondary" :disabled="busy || stale"
                  @click="reviewing = doc">发布</button>
              </td>
            </tr>
            <tr v-if="reviewing?.id === doc.id">
              <td colspan="5">请核对《{{ reviewing.name }}》处理版本 {{ reviewing.processingVersion }}。
                <button class="primary" :disabled="busy" @click="visibility(reviewing, true)">确认发布</button>
                <button class="secondary" :disabled="busy" @click="reviewing = undefined">取消</button>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
    </div>
    <div v-if="page && page.total > page.size" class="list-tools pagination">
      <button class="secondary" :disabled="busy || page.page <= 1" @click="refresh(page.page - 1)">上一页</button>
      <span>第 {{ page.page }} 页</span>
      <button class="secondary" :disabled="busy || page.page * page.size >= page.total" @click="refresh(page.page + 1)">下一页</button>
    </div>
  </section>
</template>

<style scoped>
.upload { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: 8px 16px; margin-bottom: 16px; }
.upload label { grid-column: 1 / -1; }
.table-wrap { overflow-x: auto; margin-top: 16px; }
table { width: 100%; border-collapse: collapse; font-size: 14px; }
td, th { padding: 10px 8px; border-top: 1px solid var(--line); text-align: left; }
th[scope=row] { min-width: 9em; overflow-wrap: anywhere; }
td:not(:first-child), thead th { white-space: nowrap; }
tr.selected { background: #edf5f1; }
tr:focus { outline-offset: -3px; }
</style>
